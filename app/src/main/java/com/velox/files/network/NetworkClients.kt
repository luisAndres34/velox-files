package com.velox.files.network

import android.content.Context
import android.util.Base64
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.EnumSet
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

enum class NetworkProtocol(val label: String, val defaultPort: Int) {
    SMB("SMB (Windows / NAS)", 445),
    SFTP("SFTP (SSH)", 22),
    FTP("FTP / FTPS", 21),
    WEBDAV("WebDAV (HTTP/S)", 443)
}

data class NetworkServerProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val protocol: NetworkProtocol,
    val host: String,
    val port: Int,
    val shareOrRoot: String = "",
    val username: String = "",
    val useTls: Boolean = false
)

data class RemoteEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val mtimeSec: Long = 0L
)

/**
 * Volatile in-memory session password vault — passwords are NEVER serialized to Intent extras
 * or world-readable storage.
 */
object NetworkSessionVault {
    private val passwords = ConcurrentHashMap<String, String>()
    fun putPassword(serverId: String, password: String) {
        passwords[serverId] = password
    }
    fun getPassword(serverId: String): String? = passwords[serverId]
    fun clearPassword(serverId: String) {
        passwords.remove(serverId)
    }
}

object NetworkServerStore {
    private const val PREF = "velox_network_servers"
    private const val KEY = "profiles_json"

    fun list(context: Context): List<NetworkServerProfile> {
        val raw = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY, null)
            ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<NetworkServerProfile>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val proto = runCatching {
                    NetworkProtocol.valueOf(o.optString("protocol", "SMB"))
                }.getOrDefault(NetworkProtocol.SMB)
                out.add(
                    NetworkServerProfile(
                        id = o.optString("id", UUID.randomUUID().toString()),
                        name = o.optString("name", o.optString("host")),
                        protocol = proto,
                        host = o.optString("host"),
                        port = o.optInt("port", proto.defaultPort),
                        shareOrRoot = o.optString("shareOrRoot", ""),
                        username = o.optString("username", ""),
                        useTls = o.optBoolean("useTls", proto == NetworkProtocol.WEBDAV)
                    )
                )
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun save(context: Context, profiles: List<NetworkServerProfile>) {
        val arr = JSONArray()
        for (p in profiles) {
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("protocol", p.protocol.name)
                    put("host", p.host)
                    put("port", p.port)
                    put("shareOrRoot", p.shareOrRoot)
                    put("username", p.username)
                    put("useTls", p.useTls)
                }
            )
        }
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY, arr.toString())
            .apply()
    }

    fun upsert(context: Context, profile: NetworkServerProfile) {
        val cur = list(context).toMutableList()
        val idx = cur.indexOfFirst { it.id == profile.id }
        if (idx >= 0) cur[idx] = profile else cur.add(0, profile)
        save(context, cur)
    }

    fun delete(context: Context, id: String) {
        NetworkSessionVault.clearPassword(id)
        save(context, list(context).filterNot { it.id == id })
    }
}

interface RemoteClient : Closeable {
    fun list(remoteDir: String): List<RemoteEntry>
    fun download(remotePath: String, destFile: File)
    fun upload(localFile: File, remoteDir: String)
    fun downloadWithProgress(
        remotePath: String,
        destFile: File,
        cancel: AtomicBoolean,
        bytesDone: AtomicLong
    ) = download(remotePath, destFile)

    fun uploadWithProgress(
        localFile: File,
        remoteDir: String,
        remoteName: String = localFile.name,
        cancel: AtomicBoolean,
        bytesDone: AtomicLong
    ) = upload(localFile, remoteDir)

    fun mkdir(remoteDir: String, name: String)
    fun delete(remotePath: String, isDir: Boolean)

    companion object {
        fun connect(profile: NetworkServerProfile, password: String): RemoteClient = when (profile.protocol) {
            NetworkProtocol.SMB -> SmbRemoteClient(profile, password)
            NetworkProtocol.SFTP -> SftpRemoteClient(profile, password)
            NetworkProtocol.FTP -> FtpRemoteClient(profile, password)
            NetworkProtocol.WEBDAV -> WebDavRemoteClient(profile, password)
        }

        internal fun copyTracked(
            inp: java.io.InputStream,
            out: java.io.OutputStream,
            cancel: AtomicBoolean,
            bytesDone: AtomicLong
        ) {
            val buf = ByteArray(64 * 1024)
            while (true) {
                if (cancel.get()) throw CancellationException("Transferencia cancelada")
                val n = inp.read(buf)
                if (n < 0) break
                if (n > 0) {
                    out.write(buf, 0, n)
                    bytesDone.addAndGet(n.toLong())
                }
            }
            out.flush()
        }
    }
}

// ============================================================================
// 1. SMB2 / SMB3 Client (Windows / Samba / NAS) powered by SMBJ
// ============================================================================
class SmbRemoteClient(profile: NetworkServerProfile, password: String) : RemoteClient {
    private val client: SMBClient
    private val connection: Connection
    private val session: Session
    private val share: DiskShare

    init {
        val cfg = SmbConfig.builder()
            .withTimeout(15, TimeUnit.SECONDS)
            .withSoTimeout(25, TimeUnit.SECONDS)
            .build()
        client = SMBClient(cfg)
        connection = client.connect(profile.host, profile.port)
        val auth = if (profile.username.isBlank()) {
            AuthenticationContext.anonymous()
        } else {
            AuthenticationContext(profile.username, password.toCharArray(), null)
        }
        session = connection.authenticate(auth)
        val shareName = profile.shareOrRoot.trim('/').substringBefore('/').ifEmpty {
            throw IllegalArgumentException("Indica el nombre del recurso compartido SMB (ej. Shared)")
        }
        share = session.connectShare(shareName) as DiskShare
    }

    private fun toSmbPath(path: String): String = path.trim('/').replace('/', '\\')

    override fun list(remoteDir: String): List<RemoteEntry> {
        val smbDir = toSmbPath(remoteDir)
        val raw = share.list(smbDir)
        val out = ArrayList<RemoteEntry>(raw.size)
        for (info in raw) {
            val name = info.fileName ?: continue
            if (name == "." || name == "..") continue
            val isDir = (info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
            val childPath = if (remoteDir.trim('/').isEmpty()) name else "${remoteDir.trim('/')}/$name"
            val mtime = runCatching { info.lastWriteTime.toEpochMillis() / 1000L }.getOrDefault(0L)
            out.add(RemoteEntry(name, childPath, isDir, info.endOfFile, mtime))
        }
        out.sortWith(compareByDescending<RemoteEntry> { it.isDir }.thenBy { it.name.lowercase() })
        return out
    }

    override fun download(remotePath: String, destFile: File) {
        downloadWithProgress(remotePath, destFile, AtomicBoolean(false), AtomicLong(0L))
    }

    override fun downloadWithProgress(
        remotePath: String,
        destFile: File,
        cancel: AtomicBoolean,
        bytesDone: AtomicLong
    ) {
        destFile.parentFile?.mkdirs()
        share.openFile(
            toSmbPath(remotePath),
            EnumSet.of(AccessMask.GENERIC_READ),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            null
        ).use { rf ->
            rf.inputStream.use { inp ->
                BufferedOutputStream(FileOutputStream(destFile), 64 * 1024).use { out ->
                    RemoteClient.copyTracked(inp, out, cancel, bytesDone)
                }
            }
        }
    }

    override fun upload(localFile: File, remoteDir: String) {
        uploadWithProgress(localFile, remoteDir, localFile.name, AtomicBoolean(false), AtomicLong(0L))
    }

    override fun uploadWithProgress(
        localFile: File,
        remoteDir: String,
        remoteName: String,
        cancel: AtomicBoolean,
        bytesDone: AtomicLong
    ) {
        val target = if (remoteDir.trim('/').isEmpty()) remoteName else "${remoteDir.trim('/')}/$remoteName"
        share.openFile(
            toSmbPath(target),
            EnumSet.of(AccessMask.GENERIC_WRITE),
            EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OVERWRITE_IF,
            null
        ).use { rf ->
            BufferedInputStream(FileInputStream(localFile), 64 * 1024).use { inp ->
                rf.outputStream.use { out ->
                    RemoteClient.copyTracked(inp, out, cancel, bytesDone)
                }
            }
        }
    }

    override fun mkdir(remoteDir: String, name: String) {
        val target = if (remoteDir.trim('/').isEmpty()) name else "${remoteDir.trim('/')}/$name"
        share.mkdir(toSmbPath(target))
    }

    override fun delete(remotePath: String, isDir: Boolean) {
        val p = toSmbPath(remotePath)
        if (isDir) share.rmdir(p, true) else share.rm(p)
    }

    override fun close() {
        runCatching { share.close() }
        runCatching { session.close() }
        runCatching { connection.close() }
        runCatching { client.close() }
    }
}

// ============================================================================
// 2. SFTP (SSH) Client powered by modern JSch
// ============================================================================
class SftpRemoteClient(profile: NetworkServerProfile, password: String) : RemoteClient {
    private val session: com.jcraft.jsch.Session
    private val sftp: ChannelSftp
    private val baseRoot: String = profile.shareOrRoot.trimEnd('/').ifEmpty { "/" }

    init {
        val jsch = JSch()
        session = jsch.getSession(profile.username.ifBlank { "root" }, profile.host, profile.port)
        session.setPassword(password)
        session.setConfig("StrictHostKeyChecking", "no")
        session.connect(15_000)
        val ch = session.openChannel("sftp")
        ch.connect(15_000)
        sftp = ch as ChannelSftp
    }

    private fun resolvePath(rel: String): String {
        val clean = rel.trim('/')
        if (clean.isEmpty()) return baseRoot
        return if (baseRoot == "/") "/$clean" else "$baseRoot/$clean"
    }

    override fun list(remoteDir: String): List<RemoteEntry> {
        val dir = resolvePath(remoteDir)
        @Suppress("UNCHECKED_CAST")
        val vec = sftp.ls(dir) as java.util.Vector<ChannelSftp.LsEntry>
        val out = ArrayList<RemoteEntry>(vec.size)
        for (e in vec) {
            val name = e.filename ?: continue
            if (name == "." || name == "..") continue
            val isDir = e.attrs.isDir
            val childRel = if (remoteDir.trim('/').isEmpty()) name else "${remoteDir.trim('/')}/$name"
            out.add(RemoteEntry(name, childRel, isDir, e.attrs.size, e.attrs.mTime.toLong()))
        }
        out.sortWith(compareByDescending<RemoteEntry> { it.isDir }.thenBy { it.name.lowercase() })
        return out
    }

    override fun download(remotePath: String, destFile: File) {
        downloadWithProgress(remotePath, destFile, AtomicBoolean(false), AtomicLong(0L))
    }

    override fun downloadWithProgress(
        remotePath: String,
        destFile: File,
        cancel: AtomicBoolean,
        bytesDone: AtomicLong
    ) {
        destFile.parentFile?.mkdirs()
        sftp.get(resolvePath(remotePath)).use { inp ->
            BufferedOutputStream(FileOutputStream(destFile), 64 * 1024).use { out ->
                RemoteClient.copyTracked(inp, out, cancel, bytesDone)
            }
        }
    }

    override fun upload(localFile: File, remoteDir: String) {
        uploadWithProgress(localFile, remoteDir, localFile.name, AtomicBoolean(false), AtomicLong(0L))
    }

    override fun uploadWithProgress(
        localFile: File,
        remoteDir: String,
        remoteName: String,
        cancel: AtomicBoolean,
        bytesDone: AtomicLong
    ) {
        val childRel = if (remoteDir.trim('/').isEmpty()) remoteName else "${remoteDir.trim('/')}/$remoteName"
        BufferedInputStream(FileInputStream(localFile), 64 * 1024).use { inp ->
            sftp.put(resolvePath(childRel)).use { out ->
                RemoteClient.copyTracked(inp, out, cancel, bytesDone)
            }
        }
    }

    override fun mkdir(remoteDir: String, name: String) {
        val childRel = if (remoteDir.trim('/').isEmpty()) name else "${remoteDir.trim('/')}/$name"
        sftp.mkdir(resolvePath(childRel))
    }

    override fun delete(remotePath: String, isDir: Boolean) {
        val p = resolvePath(remotePath)
        if (!isDir) {
            sftp.rm(p)
            return
        }
        deleteDirRecursive(p)
    }

    private fun deleteDirRecursive(absDir: String) {
        @Suppress("UNCHECKED_CAST")
        val vec = sftp.ls(absDir) as java.util.Vector<ChannelSftp.LsEntry>
        for (e in vec) {
            val name = e.filename ?: continue
            if (name == "." || name == "..") continue
            val child = if (absDir == "/") "/$name" else "$absDir/$name"
            if (e.attrs.isDir) deleteDirRecursive(child) else sftp.rm(child)
        }
        sftp.rmdir(absDir)
    }

    override fun close() {
        runCatching { sftp.disconnect() }
        runCatching { session.disconnect() }
    }
}

// ============================================================================
// 3. Pure-Kotlin FTP / Explicit FTPS Client (RFC 959)
// ============================================================================
class FtpRemoteClient(private val profile: NetworkServerProfile, password: String) : RemoteClient {
    private var controlSocket: Socket
    private var reader: BufferedReader
    private var writer: OutputStreamWriter
    private val baseRoot = profile.shareOrRoot.trimEnd('/').ifEmpty { "/" }

    init {
        val raw = Socket()
        raw.connect(InetSocketAddress(profile.host, profile.port), 12_000)
        raw.soTimeout = 20_000
        controlSocket = raw
        reader = BufferedReader(InputStreamReader(controlSocket.getInputStream(), Charsets.UTF_8))
        writer = OutputStreamWriter(controlSocket.getOutputStream(), Charsets.UTF_8)
        readReply() // 220 banner

        if (profile.useTls) {
            val authResp = sendCmd("AUTH TLS")
            if (authResp.startsWith("234")) {
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(
                    controlSocket,
                    profile.host,
                    profile.port,
                    true
                ) as SSLSocket
                ssl.startHandshake()
                controlSocket = ssl
                reader = BufferedReader(InputStreamReader(controlSocket.getInputStream(), Charsets.UTF_8))
                writer = OutputStreamWriter(controlSocket.getOutputStream(), Charsets.UTF_8)
            }
        }

        val user = profile.username.ifBlank { "anonymous" }
        val uResp = sendCmd("USER $user")
        if (uResp.startsWith("331")) {
            val pResp = sendCmd("PASS ${if (profile.username.isBlank()) "velox@local" else password}")
            if (!pResp.startsWith("230")) {
                throw IllegalStateException("Autenticación FTP rechazada: $pResp")
            }
        } else if (!uResp.startsWith("230")) {
            throw IllegalStateException("Error USER FTP: $uResp")
        }
        sendCmd("TYPE I")
        if (profile.useTls) {
            sendCmd("PBSZ 0")
            sendCmd("PROT P")
        }
    }

    private fun readReply(): String {
        val first = reader.readLine() ?: throw IllegalStateException("Conexión FTP cerrada")
        if (first.length >= 4 && first[3] == '-') {
            val code = first.substring(0, 3)
            while (true) {
                val line = reader.readLine() ?: break
                if (line.startsWith("$code ")) return line
            }
        }
        return first
    }

    private fun sendCmd(cmd: String): String {
        if (cmd.indexOf('\r') >= 0 || cmd.indexOf('\n') >= 0) {
            throw IllegalArgumentException("Invalid CR/LF characters in FTP command")
        }
        writer.write("$cmd\r\n")
        writer.flush()
        return readReply()
    }

    private fun openPasvDataSocket(): Socket {
        val resp = sendCmd("PASV")
        val open = resp.indexOf('(')
        val close = resp.indexOf(')', open + 1)
        if (open < 0 || close < 0) throw IllegalStateException("PASV no soportado: $resp")
        val nums = resp.substring(open + 1, close).split(',').mapNotNull { it.trim().toIntOrNull() }
        if (nums.size < 6) throw IllegalStateException("Respuesta PASV inválida: $resp")
        val port = nums[4] * 256 + nums[5]
        val s = Socket()
        s.connect(InetSocketAddress(profile.host, port), 12_000)
        s.soTimeout = 25_000
        return if (profile.useTls) {
            ((SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(s, profile.host, port, true) as SSLSocket).apply {
                startHandshake()
            }
        } else s
    }

    private fun resolvePath(rel: String): String {
        val clean = rel.trim('/')
        if (clean.isEmpty()) return baseRoot
        return if (baseRoot == "/") "/$clean" else "$baseRoot/$clean"
    }

    override fun list(remoteDir: String): List<RemoteEntry> {
        val dir = resolvePath(remoteDir)
        val cwdResp = sendCmd("CWD $dir")
        if (!cwdResp.startsWith("250")) {
            throw IllegalStateException("FTP CWD failed for $dir: $cwdResp")
        }
        val dataSock = openPasvDataSocket()
        val resp = sendCmd("LIST")
        if (!resp.startsWith("150") && !resp.startsWith("125")) {
            dataSock.close()
            return emptyList()
        }
        val lines = dataSock.use { s ->
            BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8)).readLines()
        }
        readReply() // 226 transfer complete

        val out = ArrayList<RemoteEntry>(lines.size)
        val dosRegex = Regex("""^\d{2}-\d{2}-\d{2,4}\s+\d{2}:\d{2}(?:AM|PM)?\s+(<DIR>|\d+)\s+(.+)$""", RegexOption.IGNORE_CASE)
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("total ")) continue
            val dosMatch = dosRegex.matchEntire(trimmed)
            if (dosMatch != null) {
                val sizeOrDir = dosMatch.groupValues[1]
                val name = dosMatch.groupValues[2].trim()
                if (name.isEmpty() || name == "." || name == "..") continue
                val isDir = sizeOrDir.equals("<DIR>", ignoreCase = true)
                val size = if (isDir) 0L else (sizeOrDir.toLongOrNull() ?: 0L)
                val childRel = if (remoteDir.trim('/').isEmpty()) name else "${remoteDir.trim('/')}/$name"
                out.add(RemoteEntry(name, childRel, isDir, size))
                continue
            }
            val parts = trimmed.split(Regex("\\s+"), limit = 9)
            if (parts.size >= 9) {
                val perms = parts[0]
                val isDir = perms.startsWith('d')
                val size = parts[4].toLongOrNull() ?: 0L
                val name = parts[8]
                if (name == "." || name == "..") continue
                val childRel = if (remoteDir.trim('/').isEmpty()) name else "${remoteDir.trim('/')}/$name"
                out.add(RemoteEntry(name, childRel, isDir, size))
            }
        }
        out.sortWith(compareByDescending<RemoteEntry> { it.isDir }.thenBy { it.name.lowercase() })
        return out
    }

    override fun download(remotePath: String, destFile: File) {
        downloadWithProgress(remotePath, destFile, AtomicBoolean(false), AtomicLong(0L))
    }

    override fun downloadWithProgress(
        remotePath: String,
        destFile: File,
        cancel: AtomicBoolean,
        bytesDone: AtomicLong
    ) {
        destFile.parentFile?.mkdirs()
        val dataSock = openPasvDataSocket()
        val resp = sendCmd("RETR ${resolvePath(remotePath)}")
        if (!resp.startsWith("150") && !resp.startsWith("125")) {
            dataSock.close()
            throw IllegalStateException("FTP RETR error: $resp")
        }
        dataSock.use { s ->
            BufferedOutputStream(FileOutputStream(destFile), 64 * 1024).use { out ->
                RemoteClient.copyTracked(s.getInputStream(), out, cancel, bytesDone)
            }
        }
        readReply()
    }

    override fun upload(localFile: File, remoteDir: String) {
        uploadWithProgress(localFile, remoteDir, localFile.name, AtomicBoolean(false), AtomicLong(0L))
    }

    override fun uploadWithProgress(
        localFile: File,
        remoteDir: String,
        remoteName: String,
        cancel: AtomicBoolean,
        bytesDone: AtomicLong
    ) {
        val childRel = if (remoteDir.trim('/').isEmpty()) remoteName else "${remoteDir.trim('/')}/$remoteName"
        val dataSock = openPasvDataSocket()
        val resp = sendCmd("STOR ${resolvePath(childRel)}")
        if (!resp.startsWith("150") && !resp.startsWith("125")) {
            dataSock.close()
            throw IllegalStateException("FTP STOR error: $resp")
        }
        dataSock.use { s ->
            BufferedInputStream(FileInputStream(localFile), 64 * 1024).use { inp ->
                s.getOutputStream().use { out ->
                    RemoteClient.copyTracked(inp, out, cancel, bytesDone)
                }
            }
        }
        readReply()
    }

    override fun mkdir(remoteDir: String, name: String) {
        val childRel = if (remoteDir.trim('/').isEmpty()) name else "${remoteDir.trim('/')}/$name"
        sendCmd("MKD ${resolvePath(childRel)}")
    }

    override fun delete(remotePath: String, isDir: Boolean) {
        if (!isDir) {
            sendCmd("DELE ${resolvePath(remotePath)}")
            return
        }
        val children = runCatching { list(remotePath) }.getOrDefault(emptyList())
        for (c in children) {
            delete(c.path, c.isDir)
        }
        sendCmd("RMD ${resolvePath(remotePath)}")
    }

    override fun close() {
        runCatching { sendCmd("QUIT") }
        runCatching { controlSocket.close() }
    }
}

// ============================================================================
// 4. Pure-Kotlin WebDAV (HTTP / HTTPS) Client
// ============================================================================
class WebDavRemoteClient(private val profile: NetworkServerProfile, password: String) : RemoteClient {
    private val authHeader: String? = if (profile.username.isNotBlank()) {
        val raw = "${profile.username}:$password".toByteArray(Charsets.UTF_8)
        "Basic " + Base64.encodeToString(raw, Base64.NO_WRAP)
    } else null

    private val baseUrl: String = buildString {
        val scheme = if (profile.useTls) "https" else "http"
        append(scheme).append("://").append(profile.host.trim('/'))
        val defPort = if (profile.useTls) 443 else 80
        if (profile.port > 0 && profile.port != defPort) append(':').append(profile.port)
        val root = profile.shareOrRoot.trim('/')
        if (root.isNotEmpty()) append('/').append(root)
    }

    private fun buildTargetUrl(rel: String, trailingSlash: Boolean = false): String {
        val clean = rel.trim('/')
        if (clean.isEmpty()) return if (trailingSlash) "$baseUrl/" else baseUrl
        val encoded = clean.split('/').joinToString("/") { seg ->
            URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }
        return if (trailingSlash) "$baseUrl/$encoded/" else "$baseUrl/$encoded"
    }

    private fun isSafeAuthTarget(originalUrl: String, candidateUrl: String): Boolean {
        return runCatching {
            val orig = URL(originalUrl)
            val cand = URL(candidateUrl)
            val origPort = if (orig.port > 0) orig.port else orig.defaultPort
            val candPort = if (cand.port > 0) cand.port else cand.defaultPort
            val sameHostPort = orig.host.equals(cand.host, ignoreCase = true) && origPort == candPort
            val noDowngrade = !(orig.protocol.equals("https", ignoreCase = true) &&
                cand.protocol.equals("http", ignoreCase = true))
            sameHostPort && noDowngrade
        }.getOrDefault(false)
    }

    private fun openConn(urlStr: String, method: String, includeAuth: Boolean = true): HttpURLConnection {
        val url = URL(urlStr)
        if (profile.useTls && url.protocol.equals("http", ignoreCase = true)) {
            throw SecurityException("Bloqueada degradación de HTTPS a HTTP en WebDAV")
        }
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 12_000
        conn.readTimeout = 25_000
        conn.instanceFollowRedirects = false
        conn.requestMethod = method
        if (includeAuth) {
            authHeader?.let { conn.setRequestProperty("Authorization", it) }
        }
        return conn
    }

    /**
     * Opens an HTTP/HTTPS connection following 301/302/307/308 redirects across HTTP -> HTTPS
     * boundaries (Java's HttpURLConnection refuses cross-protocol redirects by default),
     * stripping `Authorization` if the redirect changes origin or downgrades HTTPS -> HTTP.
     */
    private fun openConnFollowingRedirects(urlStr: String, method: String, maxHops: Int = 5): HttpURLConnection {
        var cur = urlStr
        repeat(maxHops) {
            val sendAuth = isSafeAuthTarget(baseUrl, cur)
            val conn = openConn(cur, method, includeAuth = sendAuth)
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (!loc.isNullOrBlank()) {
                    cur = URL(URL(cur), loc).toString()
                    return@repeat
                }
            }
            return conn
        }
        return openConn(cur, method, includeAuth = isSafeAuthTarget(baseUrl, cur))
    }

    /** Resolves HTTP -> HTTPS redirect target for streaming PUT uploads before transmitting the body. */
    private fun resolveUploadTargetUrl(urlStr: String, maxHops: Int = 4): String {
        var cur = urlStr
        repeat(maxHops) {
            val conn = openConn(cur, "HEAD", includeAuth = isSafeAuthTarget(baseUrl, cur))
            try {
                val code = conn.responseCode
                if (code in setOf(301, 302, 307, 308)) {
                    val loc = conn.getHeaderField("Location")
                    if (!loc.isNullOrBlank()) {
                        cur = URL(URL(cur), loc).toString()
                        return@repeat
                    }
                }
                return cur
            } catch (_: Throwable) {
                return cur
            } finally {
                conn.disconnect()
            }
        }
        return cur
    }

    /**
     * Raw HTTP/1.1 client over Socket/SSLSocket for WebDAV extension verbs (`PROPFIND`, `MKCOL`)
     * because Android's `HttpURLConnection.setRequestMethod` rejects non-standard HTTP verbs with
     * `ProtocolException`.
     */
    private fun sendRawWebDavRequest(
        method: String,
        targetUrl: String,
        extraHeaders: Map<String, String> = emptyMap(),
        bodyBytes: ByteArray = ByteArray(0),
        redirectsLeft: Int = 5
    ): Pair<Int, String> {
        val u = URL(targetUrl)
        val isHttps = u.protocol.equals("https", ignoreCase = true)
        val host = u.host
        val port = if (u.port > 0) u.port else if (isHttps) 443 else 80
        val reqTarget = u.file.ifEmpty { "/" }
        val hostHeader = if ((isHttps && port == 443) || (!isHttps && port == 80)) host else "$host:$port"

        val rawSock = Socket()
        rawSock.connect(InetSocketAddress(host, port), 12_000)
        rawSock.soTimeout = 25_000
        val sock: Socket = if (isHttps) {
            ((SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(rawSock, host, port, true) as SSLSocket).apply {
                startHandshake()
            }
        } else rawSock

        var redirectLocation: String? = null
        val (code, bodyStr) = sock.use { s ->
            val out = BufferedOutputStream(s.getOutputStream(), 16 * 1024)
            val sb = StringBuilder(256)
            sb.append(method).append(' ').append(reqTarget).append(" HTTP/1.1\r\n")
            sb.append("Host: ").append(hostHeader).append("\r\n")
            sb.append("Connection: close\r\n")
            if (isSafeAuthTarget(baseUrl, targetUrl)) {
                authHeader?.let { sb.append("Authorization: ").append(it).append("\r\n") }
            }
            for ((k, v) in extraHeaders) {
                sb.append(k).append(": ").append(v).append("\r\n")
            }
            if (bodyBytes.isNotEmpty()) {
                sb.append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            }
            sb.append("\r\n")
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            if (bodyBytes.isNotEmpty()) out.write(bodyBytes)
            out.flush()

            val inp = BufferedInputStream(s.getInputStream(), 32 * 1024)
            val headerBytes = java.io.ByteArrayOutputStream()
            var state = 0
            while (true) {
                val b = inp.read()
                if (b < 0) break
                headerBytes.write(b)
                state = when {
                    state == 0 && b == '\r'.code -> 1
                    state == 1 && b == '\n'.code -> 2
                    state == 2 && b == '\r'.code -> 3
                    state == 3 && b == '\n'.code -> 4
                    b == '\r'.code -> 1
                    else -> 0
                }
                if (state == 4) break
            }
            val hdrLines = headerBytes.toString(Charsets.ISO_8859_1.name()).split("\r\n")
            val statusLine = hdrLines.firstOrNull().orEmpty()
            val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 500
            var isChunked = false
            var contentLen = -1L
            for (hl in hdrLines.drop(1)) {
                val colon = hl.indexOf(':')
                if (colon <= 0) continue
                val k = hl.substring(0, colon).trim().lowercase()
                val v = hl.substring(colon + 1).trim()
                if (k == "transfer-encoding" && v.lowercase().contains("chunked")) isChunked = true
                if (k == "content-length") contentLen = v.toLongOrNull() ?: -1L
                if (k == "location" && v.isNotEmpty()) redirectLocation = v
            }

            if (statusCode in setOf(301, 302, 307, 308) && redirectLocation != null && redirectsLeft > 0) {
                return@use statusCode to ""
            }

            val bodyOut = java.io.ByteArrayOutputStream()
            if (isChunked) {
                val lineBuf = StringBuilder()
                while (true) {
                    lineBuf.setLength(0)
                    while (true) {
                        val c = inp.read()
                        if (c < 0 || c == '\n'.code) break
                        if (c != '\r'.code) lineBuf.append(c.toChar())
                    }
                    val sizeHex = lineBuf.toString().trim().substringBefore(';')
                    val chunkSize = sizeHex.toIntOrNull(16) ?: break
                    if (chunkSize <= 0) break
                    var rem = chunkSize
                    val tmp = ByteArray(minOf(chunkSize, 16 * 1024))
                    while (rem > 0) {
                        val n = inp.read(tmp, 0, minOf(rem, tmp.size))
                        if (n <= 0) break
                        bodyOut.write(tmp, 0, n)
                        rem -= n
                    }
                    inp.read(); inp.read()
                }
            } else if (contentLen >= 0L) {
                var rem = contentLen
                val tmp = ByteArray(16 * 1024)
                while (rem > 0L) {
                    val n = inp.read(tmp, 0, minOf(rem, tmp.size.toLong()).toInt())
                    if (n <= 0) break
                    bodyOut.write(tmp, 0, n)
                    rem -= n.toLong()
                }
            } else {
                inp.copyTo(bodyOut, 16 * 1024)
            }
            statusCode to bodyOut.toString(Charsets.UTF_8.name())
        }
        if (code in setOf(301, 302, 307, 308) && redirectLocation != null && redirectsLeft > 0) {
            val nextUrl = URL(u, redirectLocation!!).toString()
            return sendRawWebDavRequest(method, nextUrl, extraHeaders, bodyBytes, redirectsLeft - 1)
        }
        return code to bodyStr
    }

    override fun list(remoteDir: String): List<RemoteEntry> {
        val targetUrl = buildTargetUrl(remoteDir, trailingSlash = true)
        val body = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/></d:prop></d:propfind>"""
        val (code, xml) = sendRawWebDavRequest(
            method = "PROPFIND",
            targetUrl = targetUrl,
            extraHeaders = mapOf(
                "Depth" to "1",
                "Content-Type" to "application/xml; charset=utf-8"
            ),
            bodyBytes = body.toByteArray(Charsets.UTF_8)
        )
        if (code !in 200..299) {
            throw IllegalStateException("WebDAV PROPFIND error HTTP $code")
        }

        val reqPath = runCatching {
            URLDecoder.decode(URL(targetUrl).path.replace("+", "%2B"), "UTF-8").trimEnd('/')
        }.getOrDefault(URL(targetUrl).path.trimEnd('/'))
        val out = ArrayList<RemoteEntry>()
        val parser = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }.newPullParser()
        parser.setInput(xml.reader())

        var inResponse = false
        val hrefSb = StringBuilder()
        val sizeSb = StringBuilder()
        var isCol = false
        var curTag = ""

        var ev = parser.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> {
                    val local = parser.name.lowercase()
                    if (local == "response") {
                        inResponse = true; hrefSb.setLength(0); sizeSb.setLength(0); isCol = false
                    } else if (inResponse) {
                        if (local == "collection") isCol = true
                        curTag = local
                        if (local == "href") hrefSb.setLength(0)
                        else if (local == "getcontentlength") sizeSb.setLength(0)
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inResponse) {
                        val txt = parser.text
                        if (curTag == "href") hrefSb.append(txt)
                        else if (curTag == "getcontentlength") sizeSb.append(txt)
                    }
                }
                XmlPullParser.END_TAG -> {
                    val local = parser.name.lowercase()
                    if (local == curTag) curTag = ""
                    if (local == "response" && inResponse) {
                        inResponse = false
                        val href = hrefSb.toString().trim()
                        val size = sizeSb.toString().trim().toLongOrNull() ?: 0L
                        val decodedPath = runCatching {
                            val rawPath = if (href.startsWith("http")) URL(href).path else href
                            URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8").trimEnd('/')
                        }.getOrDefault("")
                        if (decodedPath.isNotEmpty() && decodedPath != reqPath) {
                            val name = decodedPath.substringAfterLast('/')
                            if (name.isNotEmpty()) {
                                val childRel = if (remoteDir.trim('/').isEmpty()) name else "${remoteDir.trim('/')}/$name"
                                out.add(RemoteEntry(name, childRel, isCol, size))
                            }
                        }
                    }
                }
            }
            ev = parser.next()
        }
        out.sortWith(compareByDescending<RemoteEntry> { it.isDir }.thenBy { it.name.lowercase() })
        return out
    }

    override fun download(remotePath: String, destFile: File) {
        downloadWithProgress(remotePath, destFile, AtomicBoolean(false), AtomicLong(0L))
    }

    override fun downloadWithProgress(
        remotePath: String,
        destFile: File,
        cancel: AtomicBoolean,
        bytesDone: AtomicLong
    ) {
        destFile.parentFile?.mkdirs()
        val conn = openConnFollowingRedirects(buildTargetUrl(remotePath), "GET")
        try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("WebDAV GET error HTTP ${conn.responseCode}")
            }
            conn.inputStream.use { inp ->
                BufferedOutputStream(FileOutputStream(destFile), 64 * 1024).use { out ->
                    RemoteClient.copyTracked(inp, out, cancel, bytesDone)
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    override fun upload(localFile: File, remoteDir: String) {
        uploadWithProgress(localFile, remoteDir, localFile.name, AtomicBoolean(false), AtomicLong(0L))
    }

    override fun uploadWithProgress(
        localFile: File,
        remoteDir: String,
        remoteName: String,
        cancel: AtomicBoolean,
        bytesDone: AtomicLong
    ) {
        val childRel = if (remoteDir.trim('/').isEmpty()) remoteName else "${remoteDir.trim('/')}/$remoteName"
        val resolvedUrl = resolveUploadTargetUrl(buildTargetUrl(childRel))
        val conn = openConn(resolvedUrl, "PUT", includeAuth = isSafeAuthTarget(baseUrl, resolvedUrl))
        conn.doOutput = true
        conn.setFixedLengthStreamingMode(localFile.length())
        try {
            BufferedInputStream(FileInputStream(localFile), 64 * 1024).use { inp ->
                conn.outputStream.use { out -> RemoteClient.copyTracked(inp, out, cancel, bytesDone) }
            }
            val code = conn.responseCode
            if (code in setOf(301, 302, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                if (!loc.isNullOrBlank()) {
                    conn.disconnect()
                    val redirectTarget = URL(URL(resolvedUrl), loc).toString()
                    val redirectConn = openConn(redirectTarget, "PUT", includeAuth = isSafeAuthTarget(baseUrl, redirectTarget))
                    redirectConn.doOutput = true
                    redirectConn.setFixedLengthStreamingMode(localFile.length())
                    try {
                        bytesDone.set(0L)
                        BufferedInputStream(FileInputStream(localFile), 64 * 1024).use { inp ->
                            redirectConn.outputStream.use { out -> RemoteClient.copyTracked(inp, out, cancel, bytesDone) }
                        }
                        if (redirectConn.responseCode !in 200..299) {
                            throw IllegalStateException("WebDAV PUT error HTTP ${redirectConn.responseCode}")
                        }
                        return
                    } finally {
                        redirectConn.disconnect()
                    }
                }
            }
            if (code !in 200..299) {
                throw IllegalStateException("WebDAV PUT error HTTP $code")
            }
        } finally {
            conn.disconnect()
        }
    }

    override fun mkdir(remoteDir: String, name: String) {
        val childRel = if (remoteDir.trim('/').isEmpty()) name else "${remoteDir.trim('/')}/$name"
        val (code, _) = sendRawWebDavRequest(
            method = "MKCOL",
            targetUrl = buildTargetUrl(childRel, trailingSlash = true)
        )
        if (code !in 200..299 && code != 405) {
            throw IllegalStateException("WebDAV MKCOL error HTTP $code")
        }
    }

    override fun delete(remotePath: String, isDir: Boolean) {
        val conn = openConnFollowingRedirects(buildTargetUrl(remotePath, trailingSlash = isDir), "DELETE")
        try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("WebDAV DELETE error HTTP ${conn.responseCode}")
            }
        } finally {
            conn.disconnect()
        }
    }

    override fun close() {}
}
