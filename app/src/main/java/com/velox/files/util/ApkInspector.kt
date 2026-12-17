package com.velox.files.util

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import com.velox.files.ui.FloatingMenuKit
import com.velox.files.ui.FloatingPalette
import java.io.File
import java.security.MessageDigest

/**
 * APK Inspector showing package metadata, SDK targets, requested permissions, and SHA-256
 * signing certificate fingerprint before handing an `.apk` off to the system installer.
 */
object ApkInspector {

    @Suppress("DEPRECATION")
    private fun queryFlags(): Int {
        val sigFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        return PackageManager.GET_PERMISSIONS or sigFlag
    }

    @Suppress("DEPRECATION")
    private fun extractCertSha256(pkgInfo: PackageInfo): String {
        val rawCerts = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkgInfo.signingInfo?.apkContentsSigners ?: pkgInfo.signingInfo?.signingCertificateHistory
        } else {
            pkgInfo.signatures
        }
        val first = rawCerts?.firstOrNull()?.toByteArray() ?: return "No disponible"
        val digest = MessageDigest.getInstance("SHA-256").digest(first)
        return digest.joinToString(":") { "%02X".format(it) }
    }

    fun showApkFileInspector(context: Context, apkPath: String) {
        val file = File(apkPath)
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val pkgInfo = pm.getPackageArchiveInfo(apkPath, queryFlags())
        if (pkgInfo == null) {
            VeloxFileOpener.openWithSystemApp(context, apkPath)
            return
        }
        pkgInfo.applicationInfo?.apply {
            sourceDir = apkPath
            publicSourceDir = apkPath
        }
        val icon = runCatching { pkgInfo.applicationInfo?.loadIcon(pm) }.getOrNull()
        val label = runCatching { pkgInfo.applicationInfo?.loadLabel(pm)?.toString() }.getOrNull()
            ?: file.nameWithoutExtension
        val verCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pkgInfo.longVersionCode else @Suppress("DEPRECATION") pkgInfo.versionCode.toLong()
        val minSdk = pkgInfo.applicationInfo?.minSdkVersion ?: 0
        val targetSdk = pkgInfo.applicationInfo?.targetSdkVersion ?: 0
        val perms = pkgInfo.requestedPermissions?.toList() ?: emptyList()
        val sha256 = extractCertSha256(pkgInfo)

        showInspectorDialog(
            context = context,
            icon = icon,
            appName = label,
            packageName = pkgInfo.packageName,
            versionText = "${pkgInfo.versionName ?: "?"} ($verCode)",
            sizeText = Formatters.formatBytes(file.length()),
            sdkText = "minSdk $minSdk • targetSdk $targetSdk",
            sha256 = sha256,
            permissions = perms,
            positiveLabel = "Instalar APK",
            onPositive = { installApk(context, apkPath) }
        )
    }

    fun showInstalledAppInspector(context: Context, packageName: String, totalBytes: Long, splitCount: Int) {
        val pm = context.packageManager
        val pkgInfo = runCatching {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, queryFlags())
        }.getOrNull() ?: return
        val icon = runCatching { pkgInfo.applicationInfo?.loadIcon(pm) }.getOrNull()
        val label = runCatching { pkgInfo.applicationInfo?.loadLabel(pm)?.toString() }.getOrNull() ?: packageName
        val verCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pkgInfo.longVersionCode else @Suppress("DEPRECATION") pkgInfo.versionCode.toLong()
        val minSdk = pkgInfo.applicationInfo?.minSdkVersion ?: 0
        val targetSdk = pkgInfo.applicationInfo?.targetSdkVersion ?: 0
        val perms = pkgInfo.requestedPermissions?.toList() ?: emptyList()
        val sha256 = extractCertSha256(pkgInfo)
        val splitNote = if (splitCount > 0) " • ${splitCount + 1} APKs (Split)" else ""

        showInspectorDialog(
            context = context,
            icon = icon,
            appName = label,
            packageName = packageName,
            versionText = "${pkgInfo.versionName ?: "?"} ($verCode)",
            sizeText = "${Formatters.formatBytes(totalBytes)}$splitNote",
            sdkText = "minSdk $minSdk • targetSdk $targetSdk",
            sha256 = sha256,
            permissions = perms,
            positiveLabel = null,
            onPositive = null
        )
    }

    private fun showInspectorDialog(
        context: Context,
        icon: Drawable?,
        appName: String,
        packageName: String,
        versionText: String,
        sizeText: String,
        sdkText: String,
        sha256: String,
        permissions: List<String>,
        positiveLabel: String?,
        onPositive: (() -> Unit)?
    ) {
        val dp = context.resources.displayMetrics.density
        fun Int.dpPx() = (this * dp).toInt()

        FloatingMenuKit.showFloatingCustom(
            context = context,
            title = "Inspector de APK",
            positiveLabel = positiveLabel,
            negativeLabel = "Cerrar",
            onPositive = if (onPositive != null) {
                { dlg ->
                    dlg.dismiss()
                    onPositive()
                }
            } else null
        ) { body, _ ->
            val hdr = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            if (icon != null) {
                hdr.addView(ImageView(context).apply {
                    setImageDrawable(icon)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }, LinearLayout.LayoutParams(48.dpPx(), 48.dpPx()).apply { marginEnd = 12.dpPx() })
            }
            val titleCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            titleCol.addView(TextView(context).apply {
                text = appName
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                typeface = Typeface.DEFAULT_BOLD
            })
            titleCol.addView(TextView(context).apply {
                text = packageName
                setTextColor(FloatingPalette.ACCENT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            })
            titleCol.addView(TextView(context).apply {
                text = "v$versionText • $sizeText • $sdkText"
                setTextColor(FloatingPalette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            })
            hdr.addView(titleCol)
            body.addView(hdr, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 12.dpPx() })

            body.addView(TextView(context).apply {
                text = "Firma SHA-256:"
                setTextColor(FloatingPalette.ACCENT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
            })
            body.addView(TextView(context).apply {
                text = sha256
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10.dpPx() })

            body.addView(TextView(context).apply {
                text = "Permisos solicitados (${permissions.size}):"
                setTextColor(FloatingPalette.ACCENT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
            })
            val permSummary = if (permissions.isEmpty()) {
                "Sin permisos especiales declarados"
            } else {
                permissions.take(40).joinToString("\n") { "• ${it.substringAfterLast('.')}" } +
                    if (permissions.size > 40) "\n… y ${permissions.size - 40} más" else ""
            }
            body.addView(TextView(context).apply {
                text = permSummary
                setTextColor(FloatingPalette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            })
        }
    }

    fun installApk(context: Context, apkPath: String) {
        try {
            val file = File(apkPath)
            val uri = UriOpener.getShareableUri(context, file) ?: run {
                Toast.makeText(context, "No se pudo preparar el APK para instalar", Toast.LENGTH_SHORT).show()
                return
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Throwable) {
            Toast.makeText(context, "No se pudo lanzar el instalador de Android", Toast.LENGTH_SHORT).show()
        }
    }
}
