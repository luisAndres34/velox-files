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
        if (isDir) sftp.rmdir(p) else sftp.rm(p)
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
        writer.write("$cmd\r\n")
        writer.flush()
        return readReply()
    }

    private fun openPasvDataSocket(): Socket {
        val resp = sendCmd("PASV")
        val open = resp.indexOf('(')
        val close = resp.indexOf(')', open + 1)
        if (open < 0 || close < 0) throw IllegalStateException("PASV no soportado: $resp")
        val nums = resp.substring(open + 1, close).split(',').map { it.trim().toInt() }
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
        sendCmd("CWD $dir")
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
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("total ")) continue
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
        val p = resolvePath(remotePath)
        sendCmd(if (isDir) "RMD $p" else "DELE $p")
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

    private fun openConn(urlStr: String, method: String): HttpURLConnection {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.connectTimeout = 12_000
        conn.readTimeout = 25_000
        conn.requestMethod = method
        authHeader?.let { conn.setRequestProperty("Authorization", it) }
        return conn
    }

    override fun list(remoteDir: String): List<RemoteEntry> {
        val targetUrl = buildTargetUrl(remoteDir, trailingSlash = true)
        val conn = openConn(targetUrl, "PROPFIND")
        conn.setRequestProperty("Depth", "1")
        conn.setRequestProperty("Content-Type", "application/xml; charset=utf-8")
        conn.doOutput = true
        val body = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/></d:prop></d:propfind>"""
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

        val code = conn.responseCode
        if (code !in 200..299) {
            conn.disconnect()
            throw IllegalStateException("WebDAV PROPFIND error HTTP $code")
        }
        val xml = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        conn.disconnect()

        val reqPath = URL(targetUrl).path.trimEnd('/')
        val out = ArrayList<RemoteEntry>()
        val parser = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }.newPullParser()
        parser.setInput(xml.reader())

        var inResponse = false
        var href = ""
        var isCol = false
        var size = 0L
        var curTag = ""

        var ev = parser.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> {
                    val local = parser.name.lowercase()
                    if (local == "response") {
                        inResponse = true; href = ""; isCol = false; size = 0L
                    } else if (inResponse) {
                        if (local == "collection") isCol = true
                        curTag = local
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inResponse) {
                        val txt = parser.text.trim()
                        if (curTag == "href" && txt.isNotEmpty()) href = txt
                        else if (curTag == "getcontentlength" && txt.isNotEmpty()) size = txt.toLongOrNull() ?: 0L
                    }
                }
                XmlPullParser.END_TAG -> {
                    val local = parser.name.lowercase()
                    if (local == curTag) curTag = ""
                    if (local == "response" && inResponse) {
                        inResponse = false
                        val decodedPath = runCatching {
                            val rawPath = if (href.startsWith("http")) URL(href).path else href
                            URLDecoder.decode(rawPath, "UTF-8").trimEnd('/')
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
        val conn = openConn(buildTargetUrl(remotePath), "GET")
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
        val conn = openConn(buildTargetUrl(childRel), "PUT")
        conn.doOutput = true
        conn.setFixedLengthStreamingMode(localFile.length())
        try {
            BufferedInputStream(FileInputStream(localFile), 64 * 1024).use { inp ->
                conn.outputStream.use { out -> RemoteClient.copyTracked(inp, out, cancel, bytesDone) }
            }
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("WebDAV PUT error HTTP ${conn.responseCode}")
            }
        } finally {
            conn.disconnect()
        }
    }

    override fun mkdir(remoteDir: String, name: String) {
        val childRel = if (remoteDir.trim('/').isEmpty()) name else "${remoteDir.trim('/')}/$name"
        val conn = openConn(buildTargetUrl(childRel, trailingSlash = true), "MKCOL")
        try {
            if (conn.responseCode !in 200..299 && conn.responseCode != 405) {
                throw IllegalStateException("WebDAV MKCOL error HTTP ${conn.responseCode}")
            }
        } finally {
            conn.disconnect()
        }
    }

    override fun delete(remotePath: String, isDir: Boolean) {
        val conn = openConn(buildTargetUrl(remotePath, trailingSlash = isDir), "DELETE")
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
