package com.velox.files.util

import android.content.Context
import android.os.Build
import android.os.Environment
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import com.velox.files.nativecore.VeloxNative
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class VaultItem(
    val id: String,
    val vaultFileName: String,
    val originalName: String,
    val originalSize: Long,
    val addedAtMs: Long,
    val category: Int
)

/**
 * Local encrypted Velox Vault manager backed by Rust's O(1)-memory streaming AES-256-CBC +
 * HMAC-SHA256 + PBKDF2-HMAC-SHA256 (`VLXV1`).
 *
 * Security design:
 * - Encrypted `.vlxv` blobs live exclusively in private app storage (`filesDir/velox_vault`).
 * - Master passphrase is NEVER passed in `Intent` extras; it lives only in volatile memory
 *   while unlocked, and optionally wrapped with a hardware-backed Android Keystore AES-256-GCM
 *   key bound to `setUserAuthenticationRequired(true)` + `BiometricPrompt.CryptoObject`.
 * - Decrypted previews (and any `cacheDir/shared` copies spawned from vault previews) are wiped
 *   immediately when locking the vault.
 */
object VeloxVaultManager {

    private const val PREF_NAME = "velox_vault_meta"
    private const val KEY_SALT = "master_salt_b64"
    private const val KEY_VERIFIER = "master_verifier_b64"
    private const val KEY_BIO_ENABLED = "bio_unlock_enabled"
    private const val KEY_BIO_CT = "bio_wrapped_ct"
    private const val KEY_BIO_IV = "bio_wrapped_iv"
    private const val KEYSTORE_ALIAS = "velox_vault_bio_key_v2"
    private const val INDEX_FILE = ".vault_index.json"
    private const val VAULT_PREVIEW_PREFIX = "vlxv_prv_"

    private val lock = Any()

    @Volatile
    private var unlockedPassword: String? = null

    @Volatile
    private var backgroundedAtMs: Long = 0L

    fun vaultDir(context: Context): File = File(context.filesDir, "velox_vault").apply { mkdirs() }

    fun previewDir(context: Context): File = File(context.cacheDir, "velox_vault_preview").apply { mkdirs() }

    fun isInitialized(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return !prefs.getString(KEY_VERIFIER, null).isNullOrEmpty()
    }

    fun isUnlocked(): Boolean = unlockedPassword != null

    /** Checks configurable auto-lock timeout before reporting unlocked state. */
    fun isUnlocked(context: Context): Boolean {
        checkAutoLock(context)
        return unlockedPassword != null
    }

    /** Marks the timestamp when the user leaves/backgrounds the Vault UI. */
    fun onVaultBackgrounded() {
        if (unlockedPassword != null && backgroundedAtMs == 0L) {
            backgroundedAtMs = android.os.SystemClock.elapsedRealtime()
        }
    }

    /** Clears background timer on foreground entry after verifying timeout has not elapsed. */
    fun checkAutoLock(context: Context): Boolean {
        val pw = unlockedPassword ?: return false
        val bgAt = backgroundedAtMs
        if (bgAt <= 0L) return true
        val timeoutSec = VeloxPrefs.vaultAutoLockSeconds(context)
        if (timeoutSec < 0) {
            backgroundedAtMs = 0L
            return true
        }
        val elapsedMs = android.os.SystemClock.elapsedRealtime() - bgAt
        if (timeoutSec == 0 || elapsedMs >= timeoutSec * 1000L) {
            lockVault(context)
            return false
        }
        backgroundedAtMs = 0L
        return pw.isNotEmpty()
    }

    fun lockVault(context: Context) {
        unlockedPassword = null
        backgroundedAtMs = 0L
        wipePreviews(context)
    }

    fun wipePreviews(context: Context) {
        val dir = File(context.cacheDir, "velox_vault_preview")
        if (dir.exists()) {
            dir.listFiles()?.forEach { runCatching { it.delete() } }
        }
        // Also wipe any Vault-originated files staged into FileProvider cacheDir/shared/
        val sharedDir = File(context.cacheDir, "shared")
        if (sharedDir.exists()) {
            sharedDir.listFiles()?.forEach { f ->
                if (f.name.contains(VAULT_PREVIEW_PREFIX)) {
                    runCatching { f.delete() }
                }
            }
        }
    }

    fun setupMasterPassword(context: Context, password: String): Boolean {
        if (password.length < 4) return false
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val verifier = computeVerifier(password, salt)
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
            .putString(KEY_VERIFIER, Base64.encodeToString(verifier, Base64.NO_WRAP))
            .apply()
        unlockedPassword = password
        backgroundedAtMs = 0L
        return true
    }

    fun unlockWithPassword(context: Context, password: String): Boolean {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val saltB64 = prefs.getString(KEY_SALT, null) ?: return false
        val verB64 = prefs.getString(KEY_VERIFIER, null) ?: return false
        val salt = Base64.decode(saltB64, Base64.NO_WRAP)
        val expected = Base64.decode(verB64, Base64.NO_WRAP)
        val actual = computeVerifier(password, salt)
        if (!MessageDigest.isEqual(expected, actual)) return false
        unlockedPassword = password
        backgroundedAtMs = 0L
        return true
    }

    fun isBiometricEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_BIO_ENABLED, false) &&
            !prefs.getString(KEY_BIO_CT, null).isNullOrEmpty() &&
            !prefs.getString(KEY_BIO_IV, null).isNullOrEmpty()
    }

    /** Creates an ENCRYPT-mode Cipher backed by a biometric-bound Android Keystore key for `CryptoObject`. */
    fun createBiometricEncryptCipher(): Cipher? {
        return try {
            val key = getOrCreateKeystoreKey(recreate = false)
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, key)
            }
        } catch (_: KeyPermanentlyInvalidatedException) {
            runCatching {
                val key = getOrCreateKeystoreKey(recreate = true)
                Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
            }.getOrNull()
        } catch (_: Throwable) {
            null
        }
    }

    /** Creates a DECRYPT-mode Cipher backed by the biometric-bound Keystore key for `CryptoObject`. */
    fun createBiometricDecryptCipher(context: Context): Cipher? {
        return try {
            val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val ivB64 = prefs.getString(KEY_BIO_IV, null) ?: return null
            val key = getOrCreateKeystoreKey(recreate = false)
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP)))
            }
        } catch (_: KeyPermanentlyInvalidatedException) {
            disableBiometric(context)
            null
        } catch (_: Throwable) {
            null
        }
    }

    /** Completes biometric enrollment using the authenticated `CryptoObject` cipher from `BiometricPrompt`. */
    fun finishBiometricEnrollment(context: Context, authenticatedCipher: Cipher): Boolean {
        val pw = unlockedPassword ?: return false
        return try {
            val ct = authenticatedCipher.doFinal(pw.toByteArray(Charsets.UTF_8))
            val iv = authenticatedCipher.iv
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_BIO_ENABLED, true)
                .putString(KEY_BIO_CT, Base64.encodeToString(ct, Base64.NO_WRAP))
                .putString(KEY_BIO_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
                .apply()
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun disableBiometric(context: Context) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_BIO_ENABLED, false)
            .remove(KEY_BIO_CT)
            .remove(KEY_BIO_IV)
            .apply()
    }

    /** Completes biometric unlock using the authenticated `CryptoObject` cipher from `BiometricPrompt`. */
    fun unlockWithAuthenticatedCipher(context: Context, authenticatedCipher: Cipher): Boolean {
        return try {
            val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val ctB64 = prefs.getString(KEY_BIO_CT, null) ?: return false
            val pwBytes = authenticatedCipher.doFinal(Base64.decode(ctB64, Base64.NO_WRAP))
            val pw = String(pwBytes, Charsets.UTF_8)
            unlockWithPassword(context, pw)
        } catch (_: Throwable) {
            false
        }
    }

    private fun getOrCreateKeystoreKey(recreate: Boolean): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (recreate && ks.containsAlias(KEYSTORE_ALIAS)) {
            ks.deleteEntry(KEYSTORE_ALIAS)
        }
        if (!recreate) {
            (ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey)?.let { return it }
        }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val builder = KeyGenParameterSpec.Builder(
            KEYSTORE_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        } else {
            @Suppress("DEPRECATION")
            builder.setUserAuthenticationValidityDurationSeconds(-1)
        }
        gen.init(builder.build())
        return gen.generateKey()
    }

    /** Reuses a single `MessageDigest` instance (`reset()`) — zero per-iteration JCA provider lookup overhead. */
    private fun computeVerifier(password: String, salt: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(salt)
        md.update(password.toByteArray(Charsets.UTF_8))
        var acc = md.digest()
        repeat(15_000) {
            md.reset()
            md.update(acc)
            md.update(salt)
            acc = md.digest()
        }
        return acc
    }

    fun listItems(context: Context): List<VaultItem> = synchronized(lock) {
        val f = File(vaultDir(context), INDEX_FILE)
        if (!f.isFile) return emptyList()
        return try {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            val out = ArrayList<VaultItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val vName = o.optString("vaultFileName", "")
                if (vName.isEmpty() || !File(vaultDir(context), vName).isFile) continue
                out.add(
                    VaultItem(
                        id = o.optString("id", UUID.randomUUID().toString()),
                        vaultFileName = vName,
                        originalName = o.optString("originalName", vName),
                        originalSize = o.optLong("originalSize", 0L),
                        addedAtMs = o.optLong("addedAtMs", 0L),
                        category = o.optInt("category", VeloxNative.CAT_BINARY)
                    )
                )
            }
            out.sortByDescending { it.addedAtMs }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun saveItemsLocked(context: Context, items: List<VaultItem>) {
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("vaultFileName", item.vaultFileName)
                    put("originalName", item.originalName)
                    put("originalSize", item.originalSize)
                    put("addedAtMs", item.addedAtMs)
                    put("category", item.category)
                }
            )
        }
        val dir = vaultDir(context)
        val tmp = File(dir, "$INDEX_FILE.tmp")
        val target = File(dir, INDEX_FILE)
        tmp.writeText(arr.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    fun encryptIntoVault(context: Context, srcPath: String, deleteOriginal: Boolean): VaultItem? = synchronized(lock) {
        val pw = unlockedPassword ?: return null
        val src = File(srcPath)
        if (!src.isFile) return null
        val id = UUID.randomUUID().toString()
        val vaultFileName = "$id.vlxv"
        val dst = File(vaultDir(context), vaultFileName)
        val n = VeloxNative.vaultEncryptFile(src.absolutePath, dst.absolutePath, pw)
        if (n < 0L || !dst.isFile) return null

        val item = VaultItem(
            id = id,
            vaultFileName = vaultFileName,
            originalName = src.name,
            originalSize = src.length(),
            addedAtMs = System.currentTimeMillis(),
            category = VeloxFileOpener.inferCategory(src.name)
        )
        val cur = listItems(context).toMutableList()
        cur.add(0, item)
        saveItemsLocked(context, cur)

        if (deleteOriginal) {
            if (VeloxNative.deleteEntry(src.absolutePath)) {
                VeloxNative.indexRemovePath(src.absolutePath)
            }
        }
        item
    }

    fun decryptForPreview(context: Context, item: VaultItem): File? {
        val pw = unlockedPassword ?: return null
        val src = File(vaultDir(context), item.vaultFileName)
        if (!src.isFile) return null
        val safeName = item.originalName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val dst = File(previewDir(context), "${VAULT_PREVIEW_PREFIX}${item.id.take(8)}_$safeName")
        val res = VeloxNative.vaultDecryptFile(src.absolutePath, dst.absolutePath, pw)
        return if (res >= 0L && dst.isFile) dst else null
    }

    fun exportToDownloads(context: Context, item: VaultItem): File? {
        val pw = unlockedPassword ?: return null
        val src = File(vaultDir(context), item.vaultFileName)
        if (!src.isFile) return null
        val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dl.exists()) dl.mkdirs()
        val dst = resolveUniqueFile(dl, item.originalName)
        val res = VeloxNative.vaultDecryptFile(src.absolutePath, dst.absolutePath, pw)
        if (res >= 0L && dst.isFile) {
            VeloxNative.indexUpsertPath(dst.absolutePath)
            return dst
        }
        return null
    }

    fun deleteItem(context: Context, item: VaultItem): Boolean = synchronized(lock) {
        val f = File(vaultDir(context), item.vaultFileName)
        val ok = !f.exists() || f.delete()
        if (ok) {
            val cur = listItems(context).filterNot { it.id == item.id }
            saveItemsLocked(context, cur)
        }
        ok
    }

    private fun resolveUniqueFile(dir: File, name: String): File {
        val direct = File(dir, name)
        if (!direct.exists()) return direct
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        for (i in 1..9999) {
            val c = File(dir, "$stem ($i)$ext")
            if (!c.exists()) return c
        }
        return File(dir, "${System.currentTimeMillis()}_$name")
    }
}
