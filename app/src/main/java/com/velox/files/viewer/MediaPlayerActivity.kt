package com.velox.files.viewer

import android.app.PictureInPictureParams
import android.content.Context
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.velox.files.ui.FloatingIcon
import com.velox.files.ui.FloatingMenuKit
import com.velox.files.ui.FloatingPalette
import com.velox.files.ui.FloatingTopBar
import com.velox.files.ui.setFloatingVisible
import com.velox.files.util.VeloxFileOpener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

/**
 * Integrated Floating Audio & Video Player:
 * - Clean 2-row floating controls (Transport row + Speed/Loop/PiP/Subtitles/Background chips)
 * - Picture-in-Picture (PiP) mode for video (API 26+)
 * - External & auto-detected sibling `.srt` subtitle parser + live caption overlay
 * - Embedded MP3/FLAC album cover art extraction via `MediaMetadataRetriever`
 * - Gestures: double-tap ±10s, vertical swipe left = brightness, right = volume
 * - Background audio handoff via [VeloxAudioService]
 */
class MediaPlayerActivity : AppCompatActivity(), SurfaceHolder.Callback {

    companion object {
        const val EXTRA_PATH = "extra_media_path"
        const val EXTRA_IS_AUDIO = "extra_media_is_audio"
        const val EXTRA_ATTACH_BACKGROUND = "extra_media_attach_bg"
    }

    private data class SrtCue(val startMs: Int, val endMs: Int, val text: String)

    private val dp: Float get() = resources.displayMetrics.density
    private fun Int.dpPx(): Int = (this * dp).toInt()

    private lateinit var surfaceView: SurfaceView
    private lateinit var audioCard: LinearLayout
    private lateinit var audioArtIv: ImageView
    private lateinit var audioGlyphTv: TextView
    private lateinit var audioTitleTv: TextView
    private lateinit var audioSubTv: TextView
    private lateinit var subtitleTv: TextView
    private lateinit var gestureHudTv: TextView
    private lateinit var topBar: FloatingTopBar
    private lateinit var controlCapsule: LinearLayout
    private lateinit var seekBar: SeekBar
    private lateinit var curTimeTv: TextView
    private lateinit var durTimeTv: TextView
    private lateinit var playPauseBtn: TextView
    private lateinit var speedBtn: TextView
    private lateinit var loopBtn: TextView
    private var bgAudioBtn: TextView? = null
    private var pipBtn: TextView? = null
    private var subBtn: TextView? = null

    private var mediaPath: String? = null
    private var mediaUri: Uri? = null
    private var displayName: String = "Media"
    private var isAudioOnly: Boolean = false
    private var attachBackground: Boolean = false

    private var player: MediaPlayer? = null
    private var usingBackgroundService: Boolean = false
    private var isPrepared: Boolean = false
    private var subtitleCues: List<SrtCue> = emptyList()
    private var subtitlesEnabled: Boolean = true

    private val srtPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val u = uri ?: return@registerForActivityResult
        loadSubtitlesFromUri(u)
    }

    private fun currentPlayer(): MediaPlayer? =
        if (usingBackgroundService) VeloxAudioService.activePlayer else player
    private var isLooping: Boolean = false
    private var chromeVisible: Boolean = true
    private var userDraggingSeek: Boolean = false
    private val speeds = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    private var speedIdx: Int = 2 // 1.0x
    private var tickerJob: Job? = null
    private var hudHideJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        FloatingPalette.applyTheme(this)
        FloatingMenuKit.enableVeloxEdgeToEdge(this)
        super.onCreate(savedInstanceState)
        FloatingMenuKit.installViewerBackHandler(this)

        mediaPath = intent.getStringExtra(EXTRA_PATH)
        mediaUri = intent.data
        attachBackground = intent.getBooleanExtra(EXTRA_ATTACH_BACKGROUND, false)

        if (mediaPath == null && mediaUri?.scheme == "file") {
            mediaPath = mediaUri?.path
        }
        displayName = mediaPath?.let { File(it).name }
            ?: mediaUri?.lastPathSegment?.substringAfterLast('/')
            ?: "Reproductor Velox"

        val mime = intent.type.orEmpty()
        isAudioOnly = intent.getBooleanExtra(
            EXTRA_IS_AUDIO,
            mime.startsWith("audio/") || isAudioExtension(displayName)
        )

        if (mediaPath == null && mediaUri == null && !attachBackground) {
            Toast.makeText(this, "No se pudo abrir el archivo multimedia", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        buildUi()

        if (isAudioOnly) {
            loadEmbeddedArtworkAsync()
        } else {
            autoDetectSiblingSrtAsync()
        }

        if (attachBackground && VeloxAudioService.activePlayer != null) {
            usingBackgroundService = true
            player = null
            isPrepared = true
            isLooping = VeloxAudioService.isLoopingAudio
            val curSp = VeloxAudioService.currentSpeed
            speedIdx = speeds.indices.minByOrNull { abs(speeds[it] - curSp) } ?: 2
            speedBtn.text = "${speeds[speedIdx]}×"
            startTicker()
            syncUiState()
        } else if (isAudioOnly) {
            VeloxAudioService.stopService(this)
            prepareLocalPlayer(null)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun isAudioExtension(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in setOf("mp3", "flac", "wav", "ogg", "opus", "m4a", "aac", "wma")
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(0xFF05070B.toInt()) }

        // 1. Video SurfaceView
        surfaceView = SurfaceView(this).apply {
            visibility = if (isAudioOnly) View.GONE else View.VISIBLE
            holder.addCallback(this@MediaPlayerActivity)
        }
        root.addView(surfaceView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        ))

        // 2. Audio Artwork Card (supports real embedded MP3/FLAC cover art)
        audioCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = if (isAudioOnly) View.VISIBLE else View.GONE
            setPadding(24.dpPx(), 24.dpPx(), 24.dpPx(), 24.dpPx())
            background = FloatingMenuKit.createCapsuleBackground(
                this@MediaPlayerActivity,
                FloatingPalette.SURFACE,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 28f,
                strokeDp = 1f
            )
        }
        audioArtIv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            clipToOutline = true
            background = FloatingMenuKit.createCapsuleBackground(
                this@MediaPlayerActivity, FloatingPalette.CHIP_BG, FloatingPalette.DOCK_BORDER, 18f, 1f
            )
        }
        audioCard.addView(audioArtIv, LinearLayout.LayoutParams(184.dpPx(), 184.dpPx()).apply {
            bottomMargin = 14.dpPx()
        })
        audioGlyphTv = TextView(this).apply {
            text = "♫"
            setTextColor(FloatingPalette.ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 52f)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 12.dpPx())
        }
        audioCard.addView(audioGlyphTv)
        audioTitleTv = TextView(this).apply {
            text = displayName
            setTextColor(FloatingPalette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 2
        }
        audioSubTv = TextView(this).apply {
            text = "Audio local • Velox Media"
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.CENTER
            setPadding(0, 6.dpPx(), 0, 0)
        }
        audioCard.addView(audioTitleTv)
        audioCard.addView(audioSubTv)
        root.addView(audioCard, FrameLayout.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.82f).toInt().coerceAtMost(340.dpPx()),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))

        // 3. Touch Gesture Overlay
        val gestureLayer = View(this)
        setupGestures(gestureLayer)
        root.addView(gestureLayer, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        // 3b. Live .srt Subtitle Caption Overlay
        subtitleTv = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(12.dpPx(), 6.dpPx(), 12.dpPx(), 6.dpPx())
            background = FloatingMenuKit.createCapsuleBackground(
                this@MediaPlayerActivity, 0xB8000000.toInt(), Color.TRANSPARENT, radiusDp = 10f, strokeDp = 0f
            )
            visibility = View.GONE
        }
        root.addView(subtitleTv, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            marginStart = 20.dpPx()
            marginEnd = 20.dpPx()
            bottomMargin = 148.dpPx()
        })

        // 4. Center Gesture HUD Pill
        gestureHudTv = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(16.dpPx(), 8.dpPx(), 16.dpPx(), 8.dpPx())
            background = FloatingMenuKit.createCapsuleBackground(
                this@MediaPlayerActivity, 0xCC0D1117.toInt(), FloatingPalette.DOCK_BORDER, radiusDp = 18f, strokeDp = 1f
            )
            visibility = View.GONE
        }
        root.addView(gestureHudTv, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))

        // 5. Floating Top Bar
        topBar = FloatingTopBar(
            this,
            title = displayName,
            subtitle = if (isAudioOnly) "Audio" else "Video",
            onBack = { FloatingMenuKit.finishViewer(this) }
        ).apply {
            mediaPath?.let { p ->
                addTrailingIcon(FloatingIcon.SHARE) {
                    VeloxFileOpener.openWithSystemApp(this@MediaPlayerActivity, p)
                }
            }
        }
        root.addView(topBar, FloatingMenuKit.topFloatingBarLayoutParams(this))

        // 6. Floating Bottom Control Capsule (clean 2-row layout — never crowded!)
        controlCapsule = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            elevation = 12f * dp
            setPadding(14.dpPx(), 12.dpPx(), 14.dpPx(), 12.dpPx())
            background = FloatingMenuKit.createCapsuleBackground(
                this@MediaPlayerActivity,
                FloatingPalette.DOCK_ELEVATED,
                FloatingPalette.DOCK_BORDER,
                radiusDp = 24f,
                strokeDp = 1f
            )
        }

        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        curTimeTv = TextView(this).apply {
            text = "00:00"
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
        }
        seekBar = SeekBar(this).apply {
            max = 1000
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 8.dpPx()
                marginEnd = 8.dpPx()
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser && isPrepared) {
                        val mp = currentPlayer() ?: return
                        runCatching {
                            val target = (mp.duration.toLong() * progress / 1000L).toInt()
                            curTimeTv.text = formatMs(target)
                        }
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) { userDraggingSeek = true }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    userDraggingSeek = false
                    if (isPrepared) {
                        val mp = currentPlayer() ?: return
                        runCatching {
                            val target = (mp.duration.toLong() * (sb?.progress ?: 0) / 1000L).toInt()
                            mp.seekTo(target)
                        }
                    }
                }
            })
        }
        durTimeTv = TextView(this).apply {
            text = "00:00"
            setTextColor(FloatingPalette.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
        }
        timeRow.addView(curTimeTv)
        timeRow.addView(seekBar)
        timeRow.addView(durTimeTv)
        controlCapsule.addView(timeRow)

        fun makeCtrlBtn(label: String, accent: Boolean = false, compact: Boolean = false, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            setTextColor(if (accent) (if (FloatingPalette.isLightTheme) Color.WHITE else 0xFF04131D.toInt()) else FloatingPalette.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 11.5f else 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(if (compact) 11.dpPx() else 16.dpPx(), if (compact) 6.dpPx() else 8.dpPx(), if (compact) 11.dpPx() else 16.dpPx(), if (compact) 6.dpPx() else 8.dpPx())
            background = FloatingMenuKit.createInteractivePillDrawable(
                this@MediaPlayerActivity,
                if (accent) FloatingPalette.ACCENT else FloatingPalette.CHIP_BG,
                Color.TRANSPARENT,
                radiusDp = 15f,
                strokeDp = 0f
            )
            setOnClickListener { onClick() }
        }

        // Row 1: Primary Transport (-10s | Play/Pause | +10s)
        val transportRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 8.dpPx(), 0, 6.dpPx())
        }
        fun addToRow(row: LinearLayout, v: View) {
            row.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = 5.dpPx()
                marginEnd = 5.dpPx()
            })
        }
        addToRow(transportRow, makeCtrlBtn("-10s") { seekBy(-10_000) })
        playPauseBtn = makeCtrlBtn("Pausa", accent = true) { togglePlayPause() }
        addToRow(transportRow, playPauseBtn)
        addToRow(transportRow, makeCtrlBtn("+10s") { seekBy(10_000) })
        controlCapsule.addView(transportRow)

        // Row 2: Secondary Chips (Speed | Loop | PiP & Subtitles OR Background Audio)
        val chipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 2.dpPx(), 0, 0)
        }
        speedBtn = makeCtrlBtn("1.0×", compact = true) { cycleSpeed() }
        addToRow(chipsRow, speedBtn)
        loopBtn = makeCtrlBtn("Bucle", compact = true) { toggleLoop() }
        addToRow(chipsRow, loopBtn)
        if (isAudioOnly) {
            bgAudioBtn = makeCtrlBtn("2º plano", compact = true) { handoffToBackgroundService() }
            addToRow(chipsRow, bgAudioBtn!!)
        } else {
            pipBtn = makeCtrlBtn("PiP", compact = true) { enterPipMode() }
            addToRow(chipsRow, pipBtn!!)
            subBtn = makeCtrlBtn("Subtítulos", compact = true) { onSubtitleChipClicked() }
            addToRow(chipsRow, subBtn!!)
        }
        controlCapsule.addView(chipsRow)

        root.addView(controlCapsule, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ).apply {
            marginStart = 12.dpPx()
            marginEnd = 12.dpPx()
            bottomMargin = 16.dpPx()
        })

        setContentView(root)

        FloatingMenuKit.applySystemAndImeInsets(root) { top, bottom, _ ->
            (topBar.layoutParams as FrameLayout.LayoutParams).topMargin = top + 10.dpPx()
            topBar.requestLayout()
            (controlCapsule.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottom + 16.dpPx()
            controlCapsule.requestLayout()
            (subtitleTv.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottom + 148.dpPx()
            subtitleTv.requestLayout()
        }
    }

    private fun loadEmbeddedArtworkAsync() {
        lifecycleScope.launch {
            val meta = withContext(Dispatchers.IO) {
                val mmr = MediaMetadataRetriever()
                try {
                    if (!mediaPath.isNullOrEmpty() && File(mediaPath!!).exists()) {
                        mmr.setDataSource(mediaPath!!)
                    } else if (mediaUri != null) {
                        mmr.setDataSource(this@MediaPlayerActivity, mediaUri!!)
                    } else {
                        return@withContext null
                    }
                    val artBytes = mmr.embeddedPicture
                    val bmp = artBytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    val title = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                    val artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    val album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                    Triple(bmp, title, listOfNotNull(artist, album).filter { it.isNotBlank() }.joinToString(" • "))
                } catch (_: Throwable) {
                    null
                } finally {
                    runCatching { mmr.release() }
                }
            } ?: return@launch
            val (bmp, title, sub) = meta
            if (bmp != null) {
                audioArtIv.setImageBitmap(bmp)
                audioArtIv.visibility = View.VISIBLE
                audioGlyphTv.visibility = View.GONE
            }
            if (!title.isNullOrBlank()) {
                audioTitleTv.text = title
                topBar.setTitle(title)
            }
            if (sub.isNotBlank()) {
                audioSubTv.text = sub
            }
        }
    }

    private fun autoDetectSiblingSrtAsync() {
        val path = mediaPath ?: return
        lifecycleScope.launch {
            val cues = withContext(Dispatchers.IO) {
                val f = File(path)
                val sibling = File(f.parentFile ?: return@withContext emptyList(), "${f.nameWithoutExtension}.srt")
                if (sibling.isFile && sibling.length() in 1..(4 * 1024 * 1024)) {
                    parseSrt(sibling.readText(Charsets.UTF_8))
                } else emptyList()
            }
            if (cues.isNotEmpty()) {
                subtitleCues = cues
                subtitlesEnabled = true
                updateSubtitleChipStyle()
                showHud("Subtítulos cargados (${cues.size})")
            }
        }
    }

    private fun onSubtitleChipClicked() {
        if (subtitleCues.isEmpty()) {
            srtPicker.launch(arrayOf("*/*"))
            return
        }
        FloatingMenuKit.showFloatingActionMenu(
            context = this,
            title = "Subtítulos (.srt)",
            items = listOf(
                FloatingMenuKit.FloatingActionItem(
                    if (subtitlesEnabled) "Ocultar subtítulos" else "Mostrar subtítulos",
                    FloatingIcon.SUBTITLE
                ),
                FloatingMenuKit.FloatingActionItem("Cargar otro archivo .srt…", FloatingIcon.NEW_FOLDER)
            )
        ) { which ->
            if (which == 0) {
                subtitlesEnabled = !subtitlesEnabled
                if (!subtitlesEnabled) subtitleTv.visibility = View.GONE
                updateSubtitleChipStyle()
            } else {
                srtPicker.launch(arrayOf("*/*"))
            }
        }
    }

    private fun loadSubtitlesFromUri(uri: Uri) {
        lifecycleScope.launch {
            val cues = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.use { inp ->
                        val maxBytes = 4 * 1024 * 1024
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(16 * 1024)
                        var total = 0
                        while (total < maxBytes) {
                            val n = inp.read(buf, 0, minOf(buf.size, maxBytes - total))
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            total += n
                        }
                        parseSrt(String(out.toByteArray(), Charsets.UTF_8))
                    } ?: emptyList()
                }.getOrDefault(emptyList())
            }
            if (cues.isEmpty()) {
                Toast.makeText(this@MediaPlayerActivity, "No se encontraron subtítulos .srt válidos", Toast.LENGTH_SHORT).show()
            } else {
                subtitleCues = cues
                subtitlesEnabled = true
                updateSubtitleChipStyle()
                showHud("Subtítulos: ${cues.size} líneas")
            }
        }
    }

    private fun updateSubtitleChipStyle() {
        val active = subtitleCues.isNotEmpty() && subtitlesEnabled
        subBtn?.setTextColor(if (active) (if (FloatingPalette.isLightTheme) Color.WHITE else 0xFF04131D.toInt()) else FloatingPalette.TEXT_PRIMARY)
        subBtn?.background = FloatingMenuKit.createInteractivePillDrawable(
            this,
            if (active) FloatingPalette.ACCENT else FloatingPalette.CHIP_BG,
            Color.TRANSPARENT,
            radiusDp = 15f,
            strokeDp = 0f
        )
    }

    private fun parseSrt(raw: String): List<SrtCue> {
        val text = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val blocks = text.split(Regex("\\n[ \\t]*\\n"))
        val out = ArrayList<SrtCue>(blocks.size)
        val timeRegex = Regex("""(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})""")
        val htmlTagRegex = Regex("""<[^>]+>""")
        for (block in blocks) {
            val lines = block.trim().lines()
            val tIdx = lines.indexOfFirst { it.contains("-->") }
            if (tIdx < 0) continue
            val m = timeRegex.find(lines[tIdx]) ?: continue
            val start = srtTimeToMs(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
            val end = srtTimeToMs(m.groupValues[5], m.groupValues[6], m.groupValues[7], m.groupValues[8])
            val body = lines.drop(tIdx + 1).joinToString("\n").replace(htmlTagRegex, "").trim()
            if (body.isNotEmpty() && end > start) {
                out.add(SrtCue(start, end, body))
            }
        }
        out.sortBy { it.startMs }
        return out
    }

    private fun srtTimeToMs(h: String, m: String, s: String, ms: String): Int {
        val msPad = ms.padEnd(3, '0').take(3).toIntOrNull() ?: 0
        return ((h.toIntOrNull() ?: 0) * 3600 + (m.toIntOrNull() ?: 0) * 60 + (s.toIntOrNull() ?: 0)) * 1000 + msPad
    }

    private fun findSubtitleForPosition(posMs: Int): String? {
        if (!subtitlesEnabled || subtitleCues.isEmpty()) return null
        // Find rightmost cue with startMs <= posMs, then walk back for overlapping cues
        var lo = 0
        var hi = subtitleCues.lastIndex
        var idx = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (subtitleCues[mid].startMs <= posMs) {
                idx = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        while (idx >= 0) {
            val cue = subtitleCues[idx]
            if (posMs <= cue.endMs) return cue.text
            if (posMs - cue.startMs > 30_000) break
            idx--
        }
        return null
    }

    private fun enterPipMode() {
        if (isAudioOnly) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mp = player
            val vw = (mp?.videoWidth ?: 16).coerceAtLeast(1)
            val vh = (mp?.videoHeight ?: 9).coerceAtLeast(1)
            val clampedRatio = (vw.toFloat() / vh.toFloat()).coerceIn(0.45f, 2.35f)
            val rat = Rational((clampedRatio * 1000).toInt(), 1000)
            runCatching {
                enterPictureInPictureMode(
                    PictureInPictureParams.Builder()
                        .setAspectRatio(rat)
                        .build()
                )
            }
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!isAudioOnly && isPrepared && runCatching { player?.isPlaying == true }.getOrDefault(false)) {
            enterPipMode()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            topBar.visibility = View.GONE
            controlCapsule.visibility = View.GONE
            gestureHudTv.visibility = View.GONE
            (subtitleTv.layoutParams as FrameLayout.LayoutParams).bottomMargin = 10.dpPx()
            subtitleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            subtitleTv.requestLayout()
        } else {
            topBar.visibility = View.VISIBLE
            controlCapsule.visibility = View.VISIBLE
            chromeVisible = true
            subtitleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            (subtitleTv.layoutParams as FrameLayout.LayoutParams).bottomMargin = 148.dpPx()
            subtitleTv.requestLayout()
            fitVideoAspect()
        }
    }

    private fun setupGestures(view: View) {
        val audioMgr = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVol = audioMgr.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        var startY = 0f
        var startVal = 0f
        var dragSide = 0

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!isAudioOnly && !isInPictureInPictureMode) {
                    chromeVisible = !chromeVisible
                    topBar.setFloatingVisible(chromeVisible, animate = true, fromTop = true)
                    controlCapsule.setFloatingVisible(chromeVisible, animate = true, fromTop = false)
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val delta = if (e.x < view.width * 0.5f) -10_000 else 10_000
                seekBy(delta)
                return true
            }
        })

        view.setOnTouchListener { _, ev ->
            detector.onTouchEvent(ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startY = ev.y
                    dragSide = if (ev.x < view.width * 0.5f) -1 else 1
                    startVal = if (dragSide < 0) {
                        window.attributes.screenBrightness.takeIf { it >= 0f } ?: 0.5f
                    } else {
                        audioMgr.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVol
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = startY - ev.y
                    if (abs(dy) > 18f * dp && view.height > 0) {
                        val frac = (startVal + dy / (view.height * 0.65f)).coerceIn(0f, 1f)
                        if (dragSide < 0) {
                            val lp = window.attributes
                            lp.screenBrightness = frac.coerceAtLeast(0.02f)
                            window.attributes = lp
                            showHud("Brillo ${(frac * 100).toInt()}%")
                        } else {
                            val targetVol = (frac * maxVol).toInt().coerceIn(0, maxVol)
                            audioMgr.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                            showHud("Volumen ${(frac * 100).toInt()}%")
                        }
                    }
                }
            }
            true
        }
    }

    private fun showHud(text: String) {
        if (isInPictureInPictureMode) return
        gestureHudTv.text = text
        gestureHudTv.visibility = View.VISIBLE
        hudHideJob?.cancel()
        hudHideJob = lifecycleScope.launch {
            delay(1100L)
            gestureHudTv.visibility = View.GONE
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (!isAudioOnly && player == null) {
            prepareLocalPlayer(holder)
        } else if (!isAudioOnly) {
            runCatching { player?.setDisplay(holder) }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        fitVideoAspect()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        runCatching { player?.setDisplay(null) }
    }

    private fun prepareLocalPlayer(holder: SurfaceHolder?) {
        val mp = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(if (isAudioOnly) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            if (holder != null) setDisplay(holder)
            setOnPreparedListener { ready ->
                isPrepared = true
                durTimeTv.text = formatMs(ready.duration)
                if (!isAudioOnly) {
                    fitVideoAspect()
                    topBar.setSubtitle("${ready.videoWidth}×${ready.videoHeight} • ${formatMs(ready.duration)}")
                } else {
                    topBar.setSubtitle("Audio • ${formatMs(ready.duration)}")
                }
                ready.start()
                syncUiState()
                startTicker()
            }
            setOnCompletionListener { syncUiState() }
            setOnErrorListener { _, _, _ ->
                Toast.makeText(this@MediaPlayerActivity, "Formato no soportado por el reproductor integrado", Toast.LENGTH_LONG).show()
                mediaPath?.let { VeloxFileOpener.openWithSystemApp(this@MediaPlayerActivity, it) }
                finish()
                true
            }
        }
        try {
            if (!mediaPath.isNullOrEmpty() && File(mediaPath!!).exists()) {
                mp.setDataSource(mediaPath!!)
            } else if (mediaUri != null) {
                mp.setDataSource(this, mediaUri!!)
            }
            player = mp
            mp.prepareAsync()
        } catch (_: Throwable) {
            runCatching { mp.release() }
            Toast.makeText(this, "No se pudo reproducir el archivo", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun fitVideoAspect() {
        val mp = player ?: return
        val vw = mp.videoWidth
        val vh = mp.videoHeight
        if (vw <= 0 || vh <= 0) return
        val parent = surfaceView.parent as? View ?: return
        val pw = parent.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val ph = parent.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val ratio = vw.toFloat() / vh.toFloat()
        val pRatio = pw.toFloat() / ph.toFloat()
        val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
        if (ratio > pRatio) {
            lp.width = pw
            lp.height = (pw / ratio).toInt()
        } else {
            lp.height = ph
            lp.width = (ph * ratio).toInt()
        }
        surfaceView.layoutParams = lp
    }

    private fun togglePlayPause() {
        val mp = currentPlayer() ?: run {
            if (usingBackgroundService) {
                Toast.makeText(this, "Reproducción detenida", Toast.LENGTH_SHORT).show()
                finish()
            }
            return
        }
        if (!isPrepared) return
        runCatching {
            if (mp.isPlaying) mp.pause() else mp.start()
        }
        if (usingBackgroundService) VeloxAudioService.syncNotification(this)
        syncUiState()
    }

    private fun seekBy(deltaMs: Int) {
        val mp = currentPlayer() ?: return
        if (!isPrepared) return
        runCatching {
            val target = (mp.currentPosition + deltaMs).coerceIn(0, mp.duration.coerceAtLeast(0))
            mp.seekTo(target)
            curTimeTv.text = formatMs(target)
            showHud(if (deltaMs > 0) "+${deltaMs / 1000}s" else "${deltaMs / 1000}s")
        }
    }

    private fun cycleSpeed() {
        val mp = currentPlayer() ?: return
        if (!isPrepared) return
        speedIdx = (speedIdx + 1) % speeds.size
        val sp = speeds[speedIdx]
        runCatching {
            val wasPlaying = mp.isPlaying
            mp.playbackParams = PlaybackParams().setSpeed(sp)
            if (!wasPlaying) mp.pause()
        }
        speedBtn.text = "${sp}×"
        VeloxAudioService.currentSpeed = sp
        if (usingBackgroundService) VeloxAudioService.syncNotification(this)
        showHud("Velocidad ${sp}×")
    }

    private fun toggleLoop() {
        isLooping = !isLooping
        runCatching { currentPlayer()?.isLooping = isLooping }
        VeloxAudioService.isLoopingAudio = isLooping
        loopBtn.setTextColor(if (isLooping) (if (FloatingPalette.isLightTheme) Color.WHITE else 0xFF04131D.toInt()) else FloatingPalette.TEXT_PRIMARY)
        loopBtn.background = FloatingMenuKit.createInteractivePillDrawable(
            this,
            if (isLooping) FloatingPalette.ACCENT else FloatingPalette.CHIP_BG,
            Color.TRANSPARENT,
            radiusDp = 15f,
            strokeDp = 0f
        )
        showHud(if (isLooping) "Bucle activado" else "Bucle desactivado")
    }

    private fun handoffToBackgroundService() {
        if (!isAudioOnly) return
        if (usingBackgroundService && VeloxAudioService.activePlayer != null) {
            VeloxAudioService.syncNotification(this)
            Toast.makeText(this, "Continuando reproducción en segundo plano", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val pos = runCatching { player?.currentPosition ?: 0 }.getOrDefault(0)
        val sp = speeds[speedIdx]
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        VeloxAudioService.startBackgroundAudio(
            context = this,
            path = mediaPath,
            uriStr = mediaUri?.toString(),
            title = displayName,
            seekMs = pos,
            speed = sp
        )
        usingBackgroundService = true
        Toast.makeText(this, "Reproduciendo audio en segundo plano", Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = lifecycleScope.launch {
            while (isActive) {
                val mp = currentPlayer()
                if (usingBackgroundService && mp == null) {
                    Toast.makeText(this@MediaPlayerActivity, "Reproducción detenida", Toast.LENGTH_SHORT).show()
                    finish()
                    break
                }
                if (mp != null && isPrepared && !userDraggingSeek) {
                    runCatching {
                        val pos = mp.currentPosition
                        val dur = mp.duration.coerceAtLeast(1)
                        curTimeTv.text = formatMs(pos)
                        durTimeTv.text = formatMs(dur)
                        seekBar.progress = ((pos.toLong() * 1000L) / dur).toInt().coerceIn(0, 1000)
                        playPauseBtn.text = if (mp.isPlaying) "Pausa" else "Play"
                        if (!isAudioOnly && subtitleCues.isNotEmpty()) {
                            val cue = findSubtitleForPosition(pos)
                            if (cue != null) {
                                subtitleTv.text = cue
                                subtitleTv.visibility = View.VISIBLE
                            } else {
                                subtitleTv.visibility = View.GONE
                            }
                        }
                    }
                }
                delay(200L)
            }
        }
    }

    private fun syncUiState() {
        val playing = runCatching { currentPlayer()?.isPlaying == true }.getOrDefault(false)
        playPauseBtn.text = if (playing) "Pausa" else "Play"
    }

    private fun formatMs(ms: Int): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }

    override fun onPause() {
        super.onPause()
        // Keep playing during Picture-in-Picture!
        if (!isAudioOnly && !usingBackgroundService && !isInPictureInPictureMode) {
            runCatching { if (player?.isPlaying == true) player?.pause() }
            syncUiState()
        }
    }

    override fun onDestroy() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        tickerJob?.cancel()
        hudHideJob?.cancel()
        if (!usingBackgroundService) {
            runCatching { player?.stop() }
            runCatching { player?.release() }
            player = null
        }
        super.onDestroy()
    }
}
