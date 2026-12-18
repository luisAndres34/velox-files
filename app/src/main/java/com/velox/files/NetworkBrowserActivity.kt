package com.velox.files

import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.os.Environment
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.velox.files.nativecore.VeloxNative
import com.velox.files.network.NetworkProtocol
import com.velox.files.network.NetworkServerProfile
import com.velox.files.network.NetworkServerStore
import com.velox.files.network.NetworkSessionVault
import com.velox.files.network.RemoteClient
import com.velox.files.network.RemoteEntry
import com.velox.files.transfer.TransferManager
import com.velox.files.transfer.TransferOp
import com.velox.files.ui.FileVectorIconDrawer
import com.velox.files.ui.FloatingDock
import com.velox.files.ui.FloatingIcon
import com.velox.files.ui.FloatingMenuKit
import com.velox.files.ui.FloatingPalette
import com.velox.files.ui.FloatingTopBar
import com.velox.files.util.Formatters
import com.velox.files.util.VeloxFileOpener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Full SMB2/SMB3, SFTP (SSH), FTP/FTPS, and WebDAV network file browser:
 * - Manage saved network connections (credentials kept only in volatile in-memory vault)
 * - Browse remote folders, download to Downloads, upload local files, mkdir, delete
 * - Open remote documents/images/PDFs directly in Velox viewers via private temp cache
 */
class NetworkBrowserActivity : AppCompatActivity() {

    private val dp: Float get() = resources.displayMetrics.density
    private fun Int.dpPx(): Int = (this * dp).toInt()

    private lateinit var topBar: FloatingTopBar
    private lateinit var recyclerView: RecyclerView
    private lateinit var loadingBar: ProgressBar
    private lateinit var emptyText: TextView
    private lateinit var bottomDock: FloatingDock
    private lateinit var transferPill: LinearLayout
    private lateinit var transferTitleTv: TextView
    private lateinit var transferSubTv: TextView
    private lateinit var transferProgress: ProgressBar
    private lateinit var transferCancelBtn: TextView

    private val servers = mutableListOf<NetworkServerProfile>()
    private var activeProfile: NetworkServerProfile? = null
    private var activeClient: RemoteClient? = null
    private var currentRemoteDir: String = ""
    private val remoteEntries = mutableListOf<RemoteEntry>()

    private val previewCacheDir: File by lazy { File(cacheDir, "velox_net_preview") }

    private val uploadPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val u = uri ?: return@registerForActivityResult
        uploadDocumentUri(u)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        FloatingPalette.applyTheme(this)
        FloatingMenuKit.enableVeloxEdgeToEdge(this)
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this).apply {
            setBackgroundColor(FloatingPalette.BG)
        }

        recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@NetworkBrowserActivity)
            clipToPadding = false
        }

        emptyText = TextView(this).apply {
            text = "Añade un servidor SMB, SFTP, FTP o WebDAV para comenzar"
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(32.dpPx(), 0, 32.dpPx(), 0)
            visibility = View.GONE
        }

        loadingBar = ProgressBar(this).apply { visibility = View.GONE }

        topBar = FloatingTopBar(
            this,
            title = "Red y servidores",
            subtitle = "SMB • SFTP • FTP • WebDAV",
            onBack = { handleBackNavigation() }
        )

        bottomDock = FloatingDock(this)
        rebuildBottomDock()

        transferPill = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            elevation = 12f * dp
            setPadding(14.dpPx(), 10.dpPx(), 12.dpPx(), 10.dpPx())
            background = FloatingMenuKit.createCapsuleBackground(
                this@NetworkBrowserActivity,
                FloatingPalette.DOCK_ELEVATED,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 20f,
                strokeDp = 1f
            )
        }
        val tRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 8.dpPx() }
        }
        transferTitleTv = TextView(this).apply {
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        transferSubTv = TextView(this).apply {
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tCol.addView(transferTitleTv)
        tCol.addView(transferSubTv)
        transferCancelBtn = TextView(this).apply {
            text = "Cancelar"
            setTextColor(FloatingPalette.DANGER)
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(10.dpPx(), 5.dpPx(), 10.dpPx(), 5.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@NetworkBrowserActivity, 0x22F85149, 0x55F85149, radiusDp = 12f, strokeDp = 1f
            )
            setOnClickListener { TransferManager.cancelActive() }
        }
        tRow.addView(tCol)
        tRow.addView(transferCancelBtn)
        transferProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = true
            progressTintList = android.content.res.ColorStateList.valueOf(FloatingPalette.ACCENT)
            indeterminateTintList = android.content.res.ColorStateList.valueOf(FloatingPalette.ACCENT)
        }
        transferPill.addView(tRow)
        transferPill.addView(transferProgress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 4.dpPx()).apply {
            topMargin = 6.dpPx()
        })

        root.addView(recyclerView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        root.addView(emptyText, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))
        root.addView(loadingBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))
        root.addView(topBar, FloatingMenuKit.topFloatingBarLayoutParams(this))
        root.addView(transferPill, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ).apply {
            marginStart = 12.dpPx()
            marginEnd = 12.dpPx()
            bottomMargin = 82.dpPx()
        })
        root.addView(bottomDock, FloatingMenuKit.bottomFloatingDockLayoutParams(this))

        setContentView(root)
        FloatingMenuKit.applySystemAndImeInsets(root) { top, bottom, _ ->
            (topBar.layoutParams as FrameLayout.LayoutParams).topMargin = top + 10.dpPx()
            topBar.requestLayout()
            (bottomDock.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottom + 14.dpPx()
            bottomDock.requestLayout()
            (transferPill.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottom + 82.dpPx()
            transferPill.requestLayout()
            recyclerView.setPadding(12.dpPx(), top + 78.dpPx(), 12.dpPx(), bottom + 96.dpPx())
        }

        observeNetworkTransfers()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackNavigation()
            }
        })

        showServerList()
    }

    override fun onDestroy() {
        val c = activeClient
        activeClient = null
        if (c != null) {
            Thread { runCatching { c.close() } }.start()
        }
        if (previewCacheDir.exists()) {
            previewCacheDir.listFiles()?.forEach { it.delete() }
        }
        super.onDestroy()
    }

    private fun handleBackNavigation() {
        if (activeClient != null) {
            if (currentRemoteDir.isNotEmpty()) {
                val parent = currentRemoteDir.trim('/').substringBeforeLast('/', "")
                loadRemoteDir(parent)
            } else {
                disconnectAndShowServers()
            }
        } else {
            finish()
        }
    }

    private fun rebuildBottomDock() {
        bottomDock.removeAllViews()
        if (activeClient == null) {
            bottomDock.addAction(FloatingIcon.NEW_FOLDER, "Añadir") { showServerEditorDialog(null) }
            bottomDock.addAction(FloatingIcon.SHARE, "Wi-Fi PC") {
                startActivity(Intent(this, WifiShareActivity::class.java))
            }
        } else {
            bottomDock.addAction(FloatingIcon.UP, "Subir niv.") {
                if (currentRemoteDir.isNotEmpty()) {
                    loadRemoteDir(currentRemoteDir.trim('/').substringBeforeLast('/', ""))
                }
            }
            bottomDock.addAction(FloatingIcon.PASTE, "Subir arch.") {
                uploadPicker.launch(arrayOf("*/*"))
            }
            bottomDock.addAction(FloatingIcon.NEW_FOLDER, "Carpeta") { showRemoteMkdirDialog() }
            bottomDock.addAction(FloatingIcon.ROTATE, "Recargar") { loadRemoteDir(currentRemoteDir) }
            bottomDock.addAction(FloatingIcon.CLOSE, "Salir", FloatingPalette.DANGER) {
                disconnectAndShowServers()
            }
        }
    }

    private fun showServerList() {
        servers.clear()
        servers.addAll(NetworkServerStore.list(this))
        topBar.setTitle("Red y servidores")
        topBar.setSubtitle("SMB • SFTP • FTP • WebDAV")
        recyclerView.adapter = ServerListAdapter()
        emptyText.text = "No hay servidores guardados.\nPulsa «Añadir» para conectar SMB, SFTP, FTP o WebDAV."
        emptyText.visibility = if (servers.isEmpty()) View.VISIBLE else View.GONE
        rebuildBottomDock()
    }

    private fun disconnectAndShowServers() {
        val c = activeClient
        activeClient = null
        activeProfile = null
        currentRemoteDir = ""
        remoteEntries.clear()
        if (c != null) {
            lifecycleScope.launch(Dispatchers.IO) { runCatching { c.close() } }
        }
        showServerList()
    }

    private fun connectToServer(profile: NetworkServerProfile) {
        val cachedPw = NetworkSessionVault.getPassword(profile.id)
        if (profile.username.isNotBlank() && cachedPw == null) {
            FloatingMenuKit.showFloatingInput(
                context = this,
                title = "Conectar a ${profile.name}",
                subtitle = "${profile.protocol.name} • ${profile.username}@${profile.host}",
                hint = "Contraseña",
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                positiveLabel = "Conectar"
            ) { pw ->
                NetworkSessionVault.putPassword(profile.id, pw)
                openRemoteSession(profile, pw)
            }
        } else {
            openRemoteSession(profile, cachedPw ?: "")
        }
    }

    private fun openRemoteSession(profile: NetworkServerProfile, password: String) {
        loadingBar.visibility = View.VISIBLE
        emptyText.visibility = View.GONE
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val client = RemoteClient.connect(profile, password)
                    val entries = client.list("")
                    client to entries
                }
            }
            loadingBar.visibility = View.GONE
            res.onSuccess { (client, entries) ->
                activeClient = client
                activeProfile = profile
                currentRemoteDir = ""
                remoteEntries.clear()
                remoteEntries.addAll(entries)
                topBar.setTitle(profile.name)
                topBar.setSubtitle("/ (${entries.size} elementos)")
                recyclerView.adapter = RemoteEntriesAdapter()
                emptyText.text = "Carpeta remota vacía"
                emptyText.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
                rebuildBottomDock()
            }.onFailure { err ->
                NetworkSessionVault.clearPassword(profile.id)
                Toast.makeText(
                    this@NetworkBrowserActivity,
                    "Error al conectar: ${err.message ?: err.javaClass.simpleName}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun loadRemoteDir(dir: String) {
        val client = activeClient ?: return
        loadingBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { client.list(dir) } }
            loadingBar.visibility = View.GONE
            res.onSuccess { entries ->
                currentRemoteDir = dir
                remoteEntries.clear()
                remoteEntries.addAll(entries)
                val label = if (dir.isEmpty()) "/" else "/$dir"
                topBar.setSubtitle("$label (${entries.size} elementos)")
                recyclerView.adapter?.notifyDataSetChanged()
                emptyText.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
            }.onFailure { err ->
                Toast.makeText(this@NetworkBrowserActivity, "Error: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openRemoteFileInViewer(entry: RemoteEntry) {
        val client = activeClient ?: return
        loadingBar.visibility = View.VISIBLE
        Toast.makeText(this, "Descargando ${entry.name}…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    if (!previewCacheDir.exists()) previewCacheDir.mkdirs()
                    val safe = entry.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    val dst = File(previewCacheDir, "${entry.path.hashCode().toUInt()}_$safe")
                    client.download(entry.path, dst)
                    dst
                }
            }
            loadingBar.visibility = View.GONE
            res.onSuccess { file ->
                VeloxFileOpener.openFile(this@NetworkBrowserActivity, file.absolutePath)
            }.onFailure { err ->
                Toast.makeText(this@NetworkBrowserActivity, "Error al abrir: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun observeNetworkTransfers() {
        lifecycleScope.launch {
            TransferManager.state.collect { snap ->
                if (snap == null) {
                    transferPill.visibility = View.GONE
                } else {
                    transferPill.visibility = View.VISIBLE
                    transferTitleTv.text = if (snap.percent >= 0) "${snap.title} • ${snap.percent}%" else snap.title
                    transferSubTv.text = snap.subtitle
                    if (snap.percent < 0) {
                        if (!transferProgress.isIndeterminate) transferProgress.isIndeterminate = true
                    } else {
                        if (transferProgress.isIndeterminate) transferProgress.isIndeterminate = false
                        transferProgress.progress = snap.percent
                    }
                    transferCancelBtn.isEnabled = !snap.isCancelling
                    transferCancelBtn.alpha = if (snap.isCancelling) 0.45f else 1f
                }
            }
        }
        lifecycleScope.launch {
            TransferManager.completions.collect { done ->
                Toast.makeText(
                    this@NetworkBrowserActivity,
                    done.message,
                    if (done.success) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
                ).show()
                if (done.success && activeClient != null && done.affectedDir == currentRemoteDir) {
                    loadRemoteDir(currentRemoteDir)
                }
            }
        }
    }

    private fun downloadRemoteFileToDownloads(entry: RemoteEntry) {
        val profile = activeProfile ?: return
        val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath
        TransferManager.enqueue(
            this,
            TransferOp.NetworkDownload(
                profile = profile,
                remotePath = entry.path,
                fileName = entry.name,
                totalBytes = entry.size,
                destDir = dlDir
            )
        )
        Toast.makeText(this, "Descargando ${entry.name} en segundo plano…", Toast.LENGTH_SHORT).show()
    }

    private fun uploadDocumentUri(uri: android.net.Uri) {
        val profile = activeProfile ?: return
        val targetRemoteDir = currentRemoteDir
        loadingBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val staged = withContext(Dispatchers.IO) {
                runCatching {
                    var name = "archivo_${System.currentTimeMillis()}"
                    contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() }?.let { name = it }
                    }
                    if (!previewCacheDir.exists()) previewCacheDir.mkdirs()
                    val tmp = File(previewCacheDir, "up_${System.currentTimeMillis()}_${name.replace(Regex("[^A-Za-z0-9._-]"), "_")}")
                    contentResolver.openInputStream(uri)?.use { inp ->
                        tmp.outputStream().use { out -> inp.copyTo(out, 64 * 1024) }
                    } ?: error("No se pudo leer el archivo local")
                    tmp to name
                }
            }
            loadingBar.visibility = View.GONE
            staged.onSuccess { (tmpFile, name) ->
                TransferManager.enqueue(
                    this@NetworkBrowserActivity,
                    TransferOp.NetworkUpload(
                        profile = profile,
                        localFilePath = tmpFile.absolutePath,
                        remoteName = name,
                        remoteDir = targetRemoteDir,
                        deleteLocalAfter = true
                    )
                )
                Toast.makeText(this@NetworkBrowserActivity, "Subiendo $name en segundo plano…", Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                Toast.makeText(this@NetworkBrowserActivity, "Error al preparar subida: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showRemoteMkdirDialog() {
        val client = activeClient ?: return
        FloatingMenuKit.showFloatingInput(
            context = this,
            title = "Nueva carpeta remota",
            hint = "Nombre de carpeta",
            positiveLabel = "Crear"
        ) { name ->
            val clean = name.trim()
            if (clean.isEmpty()) return@showFloatingInput
            loadingBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) { runCatching { client.mkdir(currentRemoteDir, clean) } }
                loadingBar.visibility = View.GONE
                res.onSuccess { loadRemoteDir(currentRemoteDir) }
                    .onFailure { Toast.makeText(this@NetworkBrowserActivity, "Error: ${it.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun showRemoteEntryActions(entry: RemoteEntry) {
        val items = mutableListOf<FloatingMenuKit.FloatingActionItem>()
        val handlers = mutableListOf<() -> Unit>()
        if (!entry.isDir) {
            items.add(FloatingMenuKit.FloatingActionItem("Abrir con visor", FloatingIcon.VIEW_MODE))
            handlers.add { openRemoteFileInViewer(entry) }
            items.add(FloatingMenuKit.FloatingActionItem("Descargar a Descargas", FloatingIcon.PASTE))
            handlers.add { downloadRemoteFileToDownloads(entry) }
        }
        items.add(FloatingMenuKit.FloatingActionItem("Eliminar en servidor", FloatingIcon.DELETE, danger = true))
        handlers.add {
            FloatingMenuKit.showFloatingConfirm(
                context = this,
                title = "¿Eliminar en servidor?",
                message = "Se eliminará '${entry.name}' del servidor remoto.",
                positiveLabel = "Eliminar",
                danger = true
            ) {
                val client = activeClient ?: return@showFloatingConfirm
                loadingBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val res = withContext(Dispatchers.IO) { runCatching { client.delete(entry.path, entry.isDir) } }
                    loadingBar.visibility = View.GONE
                    res.onSuccess { loadRemoteDir(currentRemoteDir) }
                        .onFailure { Toast.makeText(this@NetworkBrowserActivity, "Error: ${it.message}", Toast.LENGTH_LONG).show() }
                }
            }
        }
        FloatingMenuKit.showFloatingActionMenu(this, entry.name, items) { which -> handlers[which]() }
    }

    private fun showServerEditorDialog(existing: NetworkServerProfile?) {
        var proto = existing?.protocol ?: NetworkProtocol.SMB
        lateinit var nameEd: EditText
        lateinit var hostEd: EditText
        lateinit var portEd: EditText
        lateinit var shareEd: EditText
        lateinit var userEd: EditText
        lateinit var tlsSwitch: Switch

        fun makeInput(hint: String, initial: String, type: Int = InputType.TYPE_CLASS_TEXT): EditText =
            EditText(this).apply {
                this.hint = hint
                setText(initial)
                setSingleLine(true)
                inputType = type
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                setHintTextColor(FloatingPalette.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(12.dpPx(), 10.dpPx(), 12.dpPx(), 10.dpPx())
                background = FloatingMenuKit.createCapsuleBackground(
                    this@NetworkBrowserActivity,
                    FloatingPalette.CHIP_BG,
                    FloatingPalette.DOCK_BORDER,
                    radiusDp = 12f,
                    strokeDp = 1f
                )
            }

        FloatingMenuKit.showFloatingCustom(
            context = this,
            title = if (existing == null) "Nueva conexión de red" else "Editar servidor",
            positiveLabel = "Guardar",
            negativeLabel = "Cancelar",
            onPositive = { dlg ->
                val host = hostEd.text?.toString()?.trim().orEmpty()
                if (host.isEmpty()) {
                    Toast.makeText(this, "Introduce la IP o dominio del servidor", Toast.LENGTH_SHORT).show()
                    return@showFloatingCustom
                }
                val port = portEd.text?.toString()?.trim()?.toIntOrNull() ?: proto.defaultPort
                val profile = NetworkServerProfile(
                    id = existing?.id ?: java.util.UUID.randomUUID().toString(),
                    name = nameEd.text?.toString()?.trim().orEmpty().ifEmpty { host },
                    protocol = proto,
                    host = host,
                    port = port,
                    shareOrRoot = shareEd.text?.toString()?.trim().orEmpty(),
                    username = userEd.text?.toString()?.trim().orEmpty(),
                    useTls = tlsSwitch.isChecked
                )
                NetworkServerStore.upsert(this, profile)
                dlg.dismiss()
                showServerList()
            }
        ) { body, _ ->
            val protoRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val protoBtns = ArrayList<TextView>()
            fun refreshProtos() {
                NetworkProtocol.entries.forEachIndexed { idx, p ->
                    val tv = protoBtns[idx]
                    val sel = p == proto
                    tv.setTextColor(if (sel) FloatingPalette.ON_ACCENT else FloatingPalette.TEXT_PRIMARY)
                    tv.background = FloatingMenuKit.createCapsuleBackground(
                        this@NetworkBrowserActivity,
                        if (sel) FloatingPalette.ACCENT else FloatingPalette.CHIP_BG,
                        Color.TRANSPARENT,
                        radiusDp = 12f,
                        strokeDp = 0f
                    )
                }
            }
            NetworkProtocol.entries.forEach { p ->
                val tv = TextView(this).apply {
                    text = p.name
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(10.dpPx(), 7.dpPx(), 10.dpPx(), 7.dpPx())
                    setOnClickListener {
                        proto = p
                        portEd.setText(p.defaultPort.toString())
                        tlsSwitch.isChecked = p == NetworkProtocol.WEBDAV
                        refreshProtos()
                    }
                }
                protoBtns.add(tv)
                protoRow.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = 6.dpPx()
                })
            }
            body.addView(protoRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 10.dpPx()
            })

            fun addField(ed: EditText) {
                body.addView(ed, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = 8.dpPx()
                })
            }
            nameEd = makeInput("Nombre (ej. NAS Casa)", existing?.name ?: "")
            hostEd = makeInput("IP o Host (ej. 192.168.1.50)", existing?.host ?: "")
            portEd = makeInput("Puerto", (existing?.port ?: proto.defaultPort).toString(), InputType.TYPE_CLASS_NUMBER)
            shareEd = makeInput("Recurso SMB o ruta raíz (ej. Shared o /home)", existing?.shareOrRoot ?: "")
            userEd = makeInput("Usuario (vacío = anónimo)", existing?.username ?: "")
            addField(nameEd)
            addField(hostEd)
            addField(portEd)
            addField(shareEd)
            addField(userEd)

            val tlsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(4.dpPx(), 4.dpPx(), 4.dpPx(), 2.dpPx())
            }
            tlsRow.addView(TextView(this).apply {
                text = "Usar TLS / HTTPS (FTPS / WebDAV)"
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            tlsSwitch = Switch(this).apply { isChecked = existing?.useTls ?: (proto == NetworkProtocol.WEBDAV) }
            tlsRow.addView(tlsSwitch)
            body.addView(tlsRow)
            refreshProtos()
        }
    }

    private inner class ServerVH(
        val row: LinearLayout,
        val badge: TextView,
        val nameTv: TextView,
        val hostTv: TextView
    ) : RecyclerView.ViewHolder(row)

    private inner class ServerListAdapter : RecyclerView.Adapter<ServerVH>() {
        override fun getItemCount(): Int = servers.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ServerVH {
            val row = LinearLayout(this@NetworkBrowserActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(14.dpPx(), 12.dpPx(), 14.dpPx(), 12.dpPx())
                background = FloatingMenuKit.createInteractivePillDrawable(
                    this@NetworkBrowserActivity,
                    FloatingPalette.SURFACE,
                    FloatingPalette.DOCK_BORDER,
                    radiusDp = 16f,
                    strokeDp = 1f
                )
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 8.dpPx() }
            }
            val badge = TextView(this@NetworkBrowserActivity).apply {
                setTextColor(FloatingPalette.ON_ACCENT)
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(10.dpPx(), 6.dpPx(), 10.dpPx(), 6.dpPx())
                background = FloatingMenuKit.createCapsuleBackground(
                    this@NetworkBrowserActivity,
                    FloatingPalette.ACCENT,
                    Color.TRANSPARENT,
                    radiusDp = 10f,
                    strokeDp = 0f
                )
            }
            row.addView(badge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = 12.dpPx()
            })
            val col = LinearLayout(this@NetworkBrowserActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val nameTv = TextView(this@NetworkBrowserActivity).apply {
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val hostTv = TextView(this@NetworkBrowserActivity).apply {
                setTextColor(FloatingPalette.TEXT_SECONDARY)
                textSize = 12f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            col.addView(nameTv)
            col.addView(hostTv)
            row.addView(col)
            return ServerVH(row, badge, nameTv, hostTv)
        }

        override fun onBindViewHolder(holder: ServerVH, position: Int) {
            val p = servers[position]
            holder.badge.text = p.protocol.name
            holder.nameTv.text = p.name
            val sharePart = if (p.shareOrRoot.isNotEmpty()) "/${p.shareOrRoot.trimStart('/')}" else ""
            holder.hostTv.text = "${p.host}:${p.port}$sharePart"
            holder.row.setOnClickListener { connectToServer(p) }
            holder.row.setOnLongClickListener {
                FloatingMenuKit.showFloatingActionMenu(
                    this@NetworkBrowserActivity,
                    p.name,
                    listOf(
                        FloatingMenuKit.FloatingActionItem("Conectar", FloatingIcon.JUMP),
                        FloatingMenuKit.FloatingActionItem("Editar", FloatingIcon.EDIT),
                        FloatingMenuKit.FloatingActionItem("Eliminar", FloatingIcon.DELETE, danger = true)
                    )
                ) { which ->
                    when (which) {
                        0 -> connectToServer(p)
                        1 -> showServerEditorDialog(p)
                        2 -> {
                            NetworkServerStore.delete(this@NetworkBrowserActivity, p.id)
                            showServerList()
                        }
                    }
                }
                true
            }
        }
    }

    private inner class RemoteBadge(context: android.content.Context) : View(context) {
        private val drawer = FileVectorIconDrawer(dp)
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        var isDir = false
        var category = VeloxNative.CAT_BINARY

        override fun onDraw(canvas: Canvas) {
            rect.set(0f, 0f, width.toFloat(), height.toFloat())
            bgPaint.color = FloatingPalette.CHIP_BG
            canvas.drawRoundRect(rect, 11f * dp, 11f * dp, bgPaint)
            drawer.draw(canvas, rect, category, isDir, VeloxFileOpener.categoryTint(category))
        }
    }

    private inner class RemoteVH(
        val row: LinearLayout,
        val badge: RemoteBadge,
        val nameTv: TextView,
        val subTv: TextView
    ) : RecyclerView.ViewHolder(row)

    private inner class RemoteEntriesAdapter : RecyclerView.Adapter<RemoteVH>() {
        override fun getItemCount(): Int = remoteEntries.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RemoteVH {
            val row = LinearLayout(this@NetworkBrowserActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(12.dpPx(), 9.dpPx(), 12.dpPx(), 9.dpPx())
                background = FloatingMenuKit.createInteractivePillDrawable(
                    this@NetworkBrowserActivity,
                    FloatingPalette.SURFACE,
                    FloatingPalette.DOCK_BORDER,
                    radiusDp = 15f,
                    strokeDp = 1f
                )
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 6.dpPx() }
            }
            val badge = RemoteBadge(this@NetworkBrowserActivity)
            row.addView(badge, LinearLayout.LayoutParams(40.dpPx(), 40.dpPx()).apply { marginEnd = 10.dpPx() })

            val col = LinearLayout(this@NetworkBrowserActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val nameTv = TextView(this@NetworkBrowserActivity).apply {
                setTextColor(FloatingPalette.TEXT_PRIMARY)
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val subTv = TextView(this@NetworkBrowserActivity).apply {
                setTextColor(FloatingPalette.TEXT_SECONDARY)
                textSize = 11.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            col.addView(nameTv)
            col.addView(subTv)
            row.addView(col)
            return RemoteVH(row, badge, nameTv, subTv)
        }

        override fun onBindViewHolder(holder: RemoteVH, position: Int) {
            val e = remoteEntries[position]
            val cat = if (e.isDir) VeloxNative.CAT_DIR else VeloxFileOpener.inferCategory(e.name)
            holder.badge.isDir = e.isDir
            holder.badge.category = cat
            holder.badge.invalidate()
            holder.nameTv.text = e.name
            holder.subTv.text = if (e.isDir) "Carpeta remota" else Formatters.formatBytes(e.size)
            holder.row.setOnClickListener {
                if (e.isDir) loadRemoteDir(e.path) else openRemoteFileInViewer(e)
            }
            holder.row.setOnLongClickListener {
                showRemoteEntryActions(e)
                true
            }
        }
    }
}
