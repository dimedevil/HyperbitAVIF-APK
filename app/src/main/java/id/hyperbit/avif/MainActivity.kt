package id.hyperbit.avif

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.*
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import androidx.exifinterface.media.ExifInterface
import androidx.heifwriter.HeifWriter
import com.caverock.androidsvg.SVG
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import java.io.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.*

data class QueueItem(
    val id: String = UUID.randomUUID().toString(),
    val sourceUri: Uri,
    val displayName: String,
    val origExt: String,
    val origSize: Long,
    var width: Int = 0,
    var height: Int = 0,
    var status: String = "idle", // idle | converting | done | error
    var outputFile: File? = null,
    var outputUri: Uri? = null,
    var outputDisplayName: String = "",
    var resultSize: Long = 0L,
    var resultWidth: Int = 0,
    var resultHeight: Int = 0,
    var elapsedSec: Double = 0.0,
    var outputIsP3: Boolean = false,
    var outputColorLabel: String = "sRGB",
    var errorMsg: String? = null
)

data class DecodedSource(
    val bitmap: Bitmap,
    val sourceColorSpaceName: String,
    val targetColorSpace: ColorSpace,
    val isDisplayP3Target: Boolean
)

class MainActivity : AppCompatActivity() {

    private val bgMain = Color.parseColor("#0A0A0C")
    private val bgCard = Color.parseColor("#131318")
    private val bgInput = Color.parseColor("#1B1B22")
    private val borderCol = Color.parseColor("#272730")
    private val accentGreen = Color.parseColor("#10B981")
    private val accentCyan = Color.parseColor("#06B6D4")
    private val accentAmber = Color.parseColor("#F59E0B")
    private val accentRed = Color.parseColor("#EF4444")
    private val textPrimary = Color.parseColor("#F4F4F5")
    private val textSecondary = Color.parseColor("#A1A1AA")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var telemetryJob: Job? = null
    private val items = mutableListOf<QueueItem>()
    private val activeCount = AtomicInteger(0)
    private var outputTreeUri: Uri? = null
    private var uiInitialized = false

    // Engine Settings
    private var selectedAspectRatio: String = "original"
    private var selectedSharpness: Int = 0 // 0=Off, 1=Ringan, 2=Sedang, 3=Kuat
    private var selectedSubsampling: Int = 420
    private var selectedTune: Int = 0 // 0=Auto, 1=IQ, 2=SSIM, 3=PSNR
    private var selectedColorMode: Int = 0 // 0=Auto sRGB (Color-Managed), 1=Preserve Display P3 (AVIF)
    private var selectedThreadMode: String = "balanced" // eco | balanced | turbo
    private var selectedResizePreset: Int = 0 // 0=Asli, 720, 850, 1080, 1440, 2160

    // Telemetry state
    private var lastProcCpuMs: Long = -1L
    private var lastWallMs: Long = -1L

    // UI References
    private lateinit var targetFormatSpinner: Spinner
    private lateinit var qualitySeek: SeekBar
    private lateinit var qualityValueText: TextView
    private lateinit var speedSeek: SeekBar
    private lateinit var speedValueText: TextView
    private lateinit var losslessCheck: CheckBox
    private lateinit var stripMetadataCheck: CheckBox
    private lateinit var preserveAlphaCheck: CheckBox
    private lateinit var customWidthInput: EditText
    private lateinit var customHeightInput: EditText
    private lateinit var outputFolderText: TextView
    private lateinit var sourceFilterSpinner: Spinner
    private lateinit var queueContainer: LinearLayout
    private lateinit var queueHeaderText: TextView
    private lateinit var totalProgressBar: ProgressBar
    private lateinit var totalProgressText: TextView
    private lateinit var logScrollView: ScrollView
    private lateinit var logTextView: TextView
    private lateinit var avifOptionsContainer: LinearLayout
    private lateinit var cpuPercentText: TextView
    private lateinit var cpuDetailText: TextView
    private lateinit var cpuGraphView: CpuGraphView
    private lateinit var ramAppText: TextView
    private lateinit var ramSystemText: TextView
    private lateinit var ramProgressBar: ProgressBar

    private val ratioButtons = mutableMapOf<String, Button>()
    private val sharpButtons = mutableMapOf<Int, Button>()
    private val subButtons = mutableMapOf<Int, Button>()
    private val tuneButtons = mutableMapOf<Int, Button>()
    private val colorModeButtons = mutableMapOf<Int, Button>()
    private val threadButtons = mutableMapOf<String, Button>()
    private val presetButtons = mutableMapOf<Int, Button>()

    private val logLines = mutableListOf<String>()
    private val logLock = Any()

    // Activity Result Launchers
    private val pickFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (!uris.isNullOrEmpty()) {
            uris.forEach { uri ->
                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) {
                }
            }
            addUrisToQueue(uris)
        }
    }

    private val pickInputFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            scanFolderRecursive(treeUri)
        }
    }

    private val pickOutputFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            outputTreeUri = treeUri
            val doc = DocumentFile.fromTreeUri(this, treeUri)
            outputFolderText.text = "Output: ${doc?.name ?: treeUri.lastPathSegment}"
            appendLog("[Setting] Folder Output -> ${doc?.name ?: treeUri}")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bgMain
        window.navigationBarColor = bgMain

        setContentView(buildUi())
        uiInitialized = true

        val engineVer = if (NativeAvifBridge.isAvailable) {
            try {
                NativeAvifBridge.getAvifVersion()
            } catch (t: Throwable) {
                "Native JNI error: ${t.message}"
            }
        } else {
            "Native JNI tidak termuat (${NativeAvifBridge.loadError ?: "ABI tidak cocok"})"
        }
        val cores = Runtime.getRuntime().availableProcessors()
        appendLog("[System] Hyperbit AVIF Studio siap — $engineVer")
        appendLog("[System] CPU: $cores core | Default: AVIF Q=72, Effort/Speed=6, Sub=4:2:0, Tune=Auto, Color=Auto sRGB, CPU=${cpuProfileLabel(selectedThreadMode)}")

        startTelemetryLoop()
        handleIncomingShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingShareIntent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        telemetryJob?.cancel()
        scope.cancel()
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent == null) return
        val incoming = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val u = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                if (u != null) incoming.add(u)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                val list = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                if (!list.isNullOrEmpty()) incoming.addAll(list)
            }
        }
        if (incoming.isNotEmpty()) {
            appendLog("[Import] Menerima ${incoming.size} file dari Share Intent.")
            addUrisToQueue(incoming)
        }
    }

    // =========================================================================
    // LIVE CPU GRAPH & RAM USAGE TELEMETRY
    // =========================================================================

    private fun startTelemetryLoop() {
        telemetryJob?.cancel()
        lastProcCpuMs = Process.getElapsedCpuTime()
        lastWallMs = SystemClock.elapsedRealtime()

        telemetryJob = scope.launch {
            while (isActive) {
                delay(750L)
                updateSystemTelemetry()
            }
        }
    }

    private fun updateSystemTelemetry() {
        if (!::cpuGraphView.isInitialized) return

        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val nowWall = SystemClock.elapsedRealtime()
        val nowCpu = Process.getElapsedCpuTime()

        val wallDelta = (nowWall - lastWallMs).coerceAtLeast(1L)
        val cpuDelta = (nowCpu - lastProcCpuMs).coerceAtLeast(0L)
        lastWallMs = nowWall
        lastProcCpuMs = nowCpu

        val rawPct = (cpuDelta.toDouble() / (wallDelta.toDouble() * cores.toDouble())) * 100.0
        val activeJobs = activeCount.get()
        val cpuPct = if (activeJobs > 0) {
            rawPct.coerceIn(12.0, 100.0).roundToInt()
        } else {
            rawPct.coerceIn(1.0, 100.0).roundToInt()
        }

        cpuPercentText.text = "$cpuPct%"
        cpuDetailText.text = "$cores Core • Profil: ${cpuProfileLabel(selectedThreadMode)} • Worker: $activeJobs"
        cpuGraphView.pushSample(cpuPct.toFloat())

        val nativeBytes = Debug.getNativeHeapAllocatedSize()
        val rt = Runtime.getRuntime()
        val dalvikBytes = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
        val appRamBytes = nativeBytes + dalvikBytes

        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)

        val totalSys = memInfo.totalMem.coerceAtLeast(1L)
        val usedSys = (totalSys - memInfo.availMem).coerceAtLeast(0L)
        val sysPct = ((usedSys.toDouble() / totalSys.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)

        ramAppText.text = "RAM Aplikasi (Native C++ & Bitmap): ${formatBytes(appRamBytes)}"
        ramSystemText.text = "RAM Sistem: ${formatBytes(usedSys)} / ${formatBytes(totalSys)} ($sysPct%)"
        ramProgressBar.progress = sysPct
    }

    // =========================================================================
    // UI BUILDER (1:1 HYPERBIT DARK STUDIO AESTHETIC)
    // =========================================================================

    private fun buildUi(): View {
        val rootScroll = ScrollView(this).apply {
            setBackgroundColor(bgMain)
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(28))
        }
        rootScroll.addView(root)

        // 1. Header Card (clean title without subtitle)
        val header = makeCard().apply {
            val topRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(TextView(this@MainActivity).apply {
                text = "Hyperbit AVIF Studio"
                setTextColor(textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })

            val badge = TextView(this@MainActivity).apply {
                text = "AV1 JNI"
                setTextColor(Color.BLACK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = roundRect(accentGreen, 99)
            }
            topRow.addView(badge)
            addView(topRow)
        }
        root.addView(header)

        // 2. Import & Output Action Bar
        val importCard = makeCard()
        importCard.addView(makeSectionTitle("INPUT & FOLDER OUTPUT"))

        val importRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        importRow.addView(makeActionButton("Tambah File", accentGreen, Color.BLACK) {
            pickFilesLauncher.launch(arrayOf("image/*", "*/*"))
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(6) }
        })
        importRow.addView(makeActionButton("Scan Folder", bgInput, textPrimary, borderCol) {
            pickInputFolderLauncher.launch(null)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(6) }
        })
        importCard.addView(importRow)

        val outRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        outputFolderText = TextView(this).apply {
            text = "Output: Downloads/Hyperbit-AVIF (Default)"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        outRow.addView(outputFolderText)
        outRow.addView(makeSmallButton("Pilih Folder") {
            pickOutputFolderLauncher.launch(null)
        })
        importCard.addView(outRow)
        root.addView(importCard)

        // 3. Format, Quality & AV1 Tuning Card
        val encodeCard = makeCard()
        encodeCard.addView(makeSectionTitle("FORMAT OUTPUT & ENGINE KOMPRESI"))

        val fmtLabels = listOf(
            "AVIF — AV1 Native (libavif + libaom)",
            "WebP — Kompresi Modern Cepat",
            "HEIC — Apple/HEVC High Efficiency",
            "HEIF — HEVC Container",
            "JPG — Kompatibilitas Universal",
            "PNG — Lossless RGBA"
        )
        targetFormatSpinner = Spinner(this).apply {
            background = roundRect(bgInput, 10, borderCol)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            adapter = darkSpinnerAdapter(fmtLabels)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    onTargetFormatChanged()
                    updateAllEstimates()
                    if (uiInitialized) {
                        appendLog("[Setting] Format Output -> ${fmtLabels[pos]}")
                    }
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        encodeCard.addView(targetFormatSpinner, matchWrap(bottom = 12))

        // Quality Slider
        val qHeader = makeRowBetween("Kualitas Gambar", "72")
        qualityValueText = qHeader.second
        encodeCard.addView(qHeader.first)
        qualitySeek = SeekBar(this).apply {
            max = 99
            progress = 71 // 1..100 -> 72
            setOnSeekBarChangeListener(simpleSeekListener(
                onChanged = { p ->
                    qualityValueText.text = (p + 1).toString()
                    updateAllEstimates()
                },
                onStop = { p ->
                    if (uiInitialized) appendLog("[Setting] Kualitas Gambar -> ${p + 1}")
                }
            ))
        }
        encodeCard.addView(qualitySeek, matchWrap(bottom = 10))

        // AVIF-Specific Options Container
        avifOptionsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val sHeader = makeRowBetween("Effort / Speed AV1 (0 Lambat/Kecil — 10 Cepat)", "6")
        speedValueText = sHeader.second
        avifOptionsContainer.addView(sHeader.first)
        speedSeek = SeekBar(this).apply {
            max = 10
            progress = 6
            setOnSeekBarChangeListener(simpleSeekListener(
                onChanged = { p -> speedValueText.text = p.toString() },
                onStop = { p ->
                    if (uiInitialized) appendLog("[Setting] Effort / Speed AV1 -> $p")
                }
            ))
        }
        avifOptionsContainer.addView(speedSeek, matchWrap(bottom = 10))

        // Subsampling
        avifOptionsContainer.addView(makeSubLabel("Chroma Subsampling"))
        val subRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(420 to "4:2:0 (Terkecil)", 422 to "4:2:2 (Seimbang)", 444 to "4:4:4 (Tajam)").forEach { (code, label) ->
            val btn = makeToggleChip(label, code == selectedSubsampling) {
                selectedSubsampling = code
                refreshToggleGroup(subButtons, code)
                updateAllEstimates()
                appendLog("[Setting] Chroma Subsampling -> ${subsamplingLabel(code)}")
            }
            subButtons[code] = btn
            subRow.addView(btn, LinearLayout.LayoutParams(0, dp(36), 1f).apply { rightMargin = dp(4) })
        }
        avifOptionsContainer.addView(subRow, matchWrap(bottom = 10))

        // Perceptual Tune
        avifOptionsContainer.addView(makeSubLabel("Perceptual Tuning (libaom 3.13+)"))
        val tuneRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(0 to "Auto", 1 to "IQ", 2 to "SSIM", 3 to "PSNR").forEach { (code, label) ->
            val btn = makeToggleChip(label, code == selectedTune) {
                selectedTune = code
                refreshToggleGroup(tuneButtons, code)
                appendLog("[Setting] Perceptual Tune -> ${tuneLabel(code)}")
            }
            tuneButtons[code] = btn
            tuneRow.addView(btn, LinearLayout.LayoutParams(0, dp(36), 1f).apply { rightMargin = dp(4) })
        }
        avifOptionsContainer.addView(tuneRow, matchWrap(bottom = 10))

        // Color Space Management (Fixes HEIC Display P3 / HDR -> AVIF washed-out colors)
        avifOptionsContainer.addView(makeSubLabel("Profil Warna (Color Management HEIC/P3)"))
        val colorRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(
            0 to "Auto sRGB (Anti Pudar)",
            1 to "Pertahankan Display P3"
        ).forEach { (code, label) ->
            val btn = makeToggleChip(label, code == selectedColorMode) {
                selectedColorMode = code
                refreshToggleGroup(colorModeButtons, code)
                appendLog("[Setting] Profil Warna -> ${colorModeLabel(code)}")
            }
            colorModeButtons[code] = btn
            colorRow.addView(btn, LinearLayout.LayoutParams(0, dp(36), 1f).apply { rightMargin = dp(4) })
        }
        avifOptionsContainer.addView(colorRow, matchWrap(bottom = 8))

        encodeCard.addView(avifOptionsContainer)

        // Checkboxes
        losslessCheck = makeDarkCheckBox("Mode Lossless (Kualitas Sempurna / Tanpa Kompresi Rugi)", false) {
            qualitySeek.isEnabled = !it
            updateAllEstimates()
            if (uiInitialized) appendLog("[Setting] Mode Lossless -> ${if (it) "AKTIF" else "NONAKTIF"}")
        }
        stripMetadataCheck = makeDarkCheckBox("Hapus Metadata EXIF (Ukuran Lebih Kecil)", true) {
            if (uiInitialized) appendLog("[Setting] Hapus Metadata EXIF -> ${if (it) "AKTIF" else "NONAKTIF"}")
        }
        preserveAlphaCheck = makeDarkCheckBox("Pertahankan Transparansi Alpha Channel", true) {
            if (uiInitialized) appendLog("[Setting] Pertahankan Alpha -> ${if (it) "AKTIF" else "NONAKTIF"}")
        }
        encodeCard.addView(losslessCheck)
        encodeCard.addView(stripMetadataCheck)
        encodeCard.addView(preserveAlphaCheck)
        root.addView(encodeCard)

        // 4. Resize, Aspect Ratio Crop & Unsharp Mask Card
        val geoCard = makeCard()
        geoCard.addView(makeSectionTitle("DIMENSI, CROP RASIO & PENAJAMAN"))

        geoCard.addView(makeSubLabel("Preset Resolusi (Sisi Terpanjang)"))
        val presets = listOf(
            0 to "Asli",
            720 to "720p",
            850 to "850px",
            1080 to "1080p",
            1440 to "1440p",
            2160 to "4K"
        )
        val presetGrid = GridLayout(this).apply {
            columnCount = 3
            rowCount = 2
        }
        presets.forEachIndexed { i, (px, label) ->
            val btn = makeToggleChip(label, px == selectedResizePreset) {
                selectedResizePreset = px
                if (px > 0) {
                    customWidthInput.setText("")
                    customHeightInput.setText("")
                }
                refreshToggleGroup(presetButtons, px)
                updateAllEstimates()
                appendLog("[Setting] Preset Resolusi -> $label")
            }
            presetButtons[px] = btn
            val lp = GridLayout.LayoutParams(
                GridLayout.spec(i / 3),
                GridLayout.spec(i % 3, 1f)
            ).apply {
                width = 0
                height = dp(34)
                setMargins(dp(2), dp(2), dp(2), dp(2))
            }
            presetGrid.addView(btn, lp)
        }
        geoCard.addView(presetGrid, matchWrap(bottom = 10))

        // Custom Width & Height
        val dimRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        customWidthInput = makeDarkEditText("Lebar Kustom (px)")
        customHeightInput = makeDarkEditText("Tinggi Kustom (px)")
        val dimWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!customWidthInput.text.isNullOrBlank() || !customHeightInput.text.isNullOrBlank()) {
                    selectedResizePreset = 0
                    refreshToggleGroup(presetButtons, 0)
                }
                updateAllEstimates()
            }
        }
        val dimFocusListener = View.OnFocusChangeListener { _, hasFocus ->
            if (!hasFocus && uiInitialized) {
                val cw = customWidthInput.text.toString().trim()
                val ch = customHeightInput.text.toString().trim()
                if (cw.isNotEmpty() || ch.isNotEmpty()) {
                    appendLog("[Setting] Dimensi Kustom -> W=${cw.ifEmpty { "Auto" }} x H=${ch.ifEmpty { "Auto" }}")
                }
            }
        }
        customWidthInput.addTextChangedListener(dimWatcher)
        customHeightInput.addTextChangedListener(dimWatcher)
        customWidthInput.onFocusChangeListener = dimFocusListener
        customHeightInput.onFocusChangeListener = dimFocusListener
        dimRow.addView(customWidthInput, LinearLayout.LayoutParams(0, dp(42), 1f).apply { rightMargin = dp(6) })
        dimRow.addView(customHeightInput, LinearLayout.LayoutParams(0, dp(42), 1f).apply { leftMargin = dp(6) })
        geoCard.addView(dimRow, matchWrap(bottom = 10))

        // Aspect Ratio Crop (Center Crop 1:1 with EXE)
        geoCard.addView(makeSubLabel("Crop Rasio Aspek"))
        val ratios = listOf(
            "original" to "Asli",
            "1:1" to "1:1",
            "4:3" to "4:3",
            "3:4" to "3:4",
            "16:9" to "16:9",
            "9:16" to "9:16",
            "3:2" to "3:2",
            "4:5" to "4:5"
        )
        val ratioGrid = GridLayout(this).apply {
            columnCount = 4
            rowCount = 2
        }
        ratios.forEachIndexed { i, (key, label) ->
            val btn = makeToggleChip(label, key == selectedAspectRatio) {
                selectedAspectRatio = key
                refreshToggleGroup(ratioButtons, key)
                updateAllEstimates()
                appendLog("[Setting] Crop Rasio -> $label (Center)")
            }
            ratioButtons[key] = btn
            val lp = GridLayout.LayoutParams(
                GridLayout.spec(i / 4),
                GridLayout.spec(i % 4, 1f)
            ).apply {
                width = 0
                height = dp(34)
                setMargins(dp(2), dp(2), dp(2), dp(2))
            }
            ratioGrid.addView(btn, lp)
        }
        geoCard.addView(ratioGrid, matchWrap(bottom = 10))

        // Unsharp Mask
        geoCard.addView(makeSubLabel("Penajaman C++ (Unsharp Mask)"))
        val sharpRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(0 to "Off", 1 to "Ringan", 2 to "Sedang", 3 to "Kuat").forEach { (lvl, label) ->
            val btn = makeToggleChip(label, lvl == selectedSharpness) {
                selectedSharpness = lvl
                refreshToggleGroup(sharpButtons, lvl)
                appendLog("[Setting] Penajaman C++ (Unsharp Mask) -> $label")
            }
            sharpButtons[lvl] = btn
            sharpRow.addView(btn, LinearLayout.LayoutParams(0, dp(34), 1f).apply { rightMargin = dp(4) })
        }
        geoCard.addView(sharpRow, matchWrap(bottom = 10))

        // Multi-Threading CPU Mode
        geoCard.addView(makeSubLabel("Profil CPU Multi-Thread"))
        val thrRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(
            "eco" to "Hemat Baterai",
            "balanced" to "Seimbang",
            "turbo" to "Turbo Max"
        ).forEach { (mode, label) ->
            val btn = makeToggleChip(label, mode == selectedThreadMode) {
                selectedThreadMode = mode
                refreshToggleGroup(threadButtons, mode)
                val conc = getBatchConcurrency()
                val thrSingle = getSelectedThreadBudget(1)
                val thrBatch = getSelectedThreadBudget(conc)
                appendLog("[Setting] Profil CPU -> $label (Single=$thrSingle thr, Batch=$conc job x $thrBatch thr)")
                updateSystemTelemetry()
            }
            threadButtons[mode] = btn
            thrRow.addView(btn, LinearLayout.LayoutParams(0, dp(36), 1f).apply { rightMargin = dp(4) })
        }
        geoCard.addView(thrRow)
        root.addView(geoCard)

        // 5. Batch Control, Filter & Archive Card
        val batchCard = makeCard()
        batchCard.addView(makeSectionTitle("KONTROL ANTREAN & EKSPOR ARSIP"))

        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        filterRow.addView(TextView(this).apply {
            text = "Filter Sumber: "
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        val filterLabels = listOf("Semua Format", "JPG/JPEG", "PNG", "WebP", "AVIF", "HEIC/HEIF", "SVG", "BMP/GIF")
        sourceFilterSpinner = Spinner(this).apply {
            background = roundRect(bgInput, 8, borderCol)
            adapter = darkSpinnerAdapter(filterLabels)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    refreshQueueUi()
                    if (uiInitialized) appendLog("[Filter] Tampilkan sumber -> ${filterLabels[pos]}")
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        filterRow.addView(sourceFilterSpinner)
        batchCard.addView(filterRow, matchWrap(bottom = 10))

        val primaryBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        primaryBtns.addView(makeActionButton("Proses Semua", accentGreen, Color.BLACK) {
            startAllItems()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1.4f).apply { rightMargin = dp(6) }
        })
        primaryBtns.addView(makeActionButton("Bersihkan", bgInput, accentRed, borderCol) {
            if (activeCount.get() == 0) {
                val count = items.size
                items.clear()
                refreshQueueUi()
                updateTotalProgress()
                appendLog("[Queue] Antrean dibersihkan ($count file dihapus).")
            } else {
                toast("Tunggu proses konversi selesai.")
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 0.8f)
        })
        batchCard.addView(primaryBtns, matchWrap(bottom = 8))

        val archiveBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        archiveBtns.addView(makeActionButton("Unduh Semua (.ZIP)", bgInput, accentCyan, borderCol) {
            exportArchive(is7z = false)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { rightMargin = dp(6) }
        })
        archiveBtns.addView(makeActionButton("Unduh Semua (.7Z)", bgInput, accentAmber, borderCol) {
            exportArchive(is7z = true)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f)
        })
        batchCard.addView(archiveBtns, matchWrap(bottom = 10))

        totalProgressText = TextView(this).apply {
            text = "Siap — 0 file di antrean"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        batchCard.addView(totalProgressText)
        totalProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        batchCard.addView(totalProgressBar, matchWrap(top = 4))
        root.addView(batchCard)

        // 6. Queue List Card
        val queueCard = makeCard()
        queueHeaderText = makeSectionTitle("ANTREAN FILE (0)")
        queueCard.addView(queueHeaderText)
        queueContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        queueCard.addView(queueContainer)
        root.addView(queueCard)

        // 7. Live CPU Graph & RAM Usage Monitor Card (placed right above Log)
        val monitorCard = makeCard()
        val cpuTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        cpuTopRow.addView(TextView(this).apply {
            text = "GRAFIK CPU & PENGGUNAAN RAM"
            setTextColor(accentGreen)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        cpuPercentText = TextView(this).apply {
            text = "0%"
            setTextColor(accentGreen)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
        }
        cpuTopRow.addView(cpuPercentText)
        monitorCard.addView(cpuTopRow)

        cpuDetailText = TextView(this).apply {
            text = "${Runtime.getRuntime().availableProcessors()} Core • Profil: Seimbang • Worker: 0"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(2), 0, dp(6))
        }
        monitorCard.addView(cpuDetailText)

        cpuGraphView = CpuGraphView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(74)
            ).apply { bottomMargin = dp(10) }
        }
        monitorCard.addView(cpuGraphView)

        ramAppText = TextView(this).apply {
            text = "RAM Aplikasi (Native C++ & Bitmap): Memuat..."
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
        }
        monitorCard.addView(ramAppText)

        ramSystemText = TextView(this).apply {
            text = "RAM Sistem: Memuat..."
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(2), 0, dp(4))
        }
        monitorCard.addView(ramSystemText)

        ramProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        monitorCard.addView(ramProgressBar)
        root.addView(monitorCard)

        // 8. Diagnostic Console Card (full scrollable nested ScrollView + Copy + Clear + Auto-Scroll)
        val logCard = makeCard()
        val logHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        logHeaderRow.addView(TextView(this).apply {
            text = "KONSOL DIAGNOSTIK ENGINE"
            setTextColor(accentGreen)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        logHeaderRow.addView(makeSmallButton("Salin Log") {
            val text = synchronized(logLock) { logLines.joinToString("\n") }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("Hyperbit Log", text))
            toast("Log disalin ke clipboard.")
        })
        logHeaderRow.addView(makeSmallButton("Hapus Log") {
            synchronized(logLock) { logLines.clear() }
            logTextView.text = ""
        })
        logCard.addView(logHeaderRow)

        logTextView = TextView(this).apply {
            setTextColor(Color.parseColor("#86EFAC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setTextIsSelectable(true)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        logScrollView = ScrollView(this).apply {
            background = roundRect(Color.parseColor("#08080B"), 10, borderCol)
            isVerticalScrollBarEnabled = true
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(220)
            )
            addView(logTextView)
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                    }
                }
                false
            }
        }
        logCard.addView(logScrollView)
        root.addView(logCard)

        onTargetFormatChanged()
        refreshQueueUi()
        updateSystemTelemetry()
        return rootScroll
    }

    // =========================================================================
    // LIVE CPU SPARKLINE / AREA CHART VIEW
    // =========================================================================

    private class CpuGraphView(context: Context) : View(context) {
        private val maxSamples = 60
        private val samples = FloatArray(maxSamples) { 2f }
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0B0B0F")
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#272730")
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1A1A22")
            strokeWidth = 1.5f
        }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#10B981")
            style = Paint.Style.STROKE
            strokeWidth = 4f
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val linePath = Path()
        private val fillPath = Path()

        fun pushSample(pct: Float) {
            for (i in 0 until maxSamples - 1) {
                samples[i] = samples[i + 1]
            }
            samples[maxSamples - 1] = pct.coerceIn(0f, 100f)
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (h > 0) {
                fillPaint.shader = LinearGradient(
                    0f, 0f, 0f, h.toFloat(),
                    Color.argb(95, 16, 185, 129),
                    Color.argb(5, 16, 185, 129),
                    Shader.TileMode.CLAMP
                )
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val r = 18f
            canvas.drawRoundRect(0f, 0f, w, h, r, r, bgPaint)

            for (step in 1..3) {
                val gy = h * (step / 4f)
                canvas.drawLine(0f, gy, w, gy, gridPaint)
            }

            linePath.reset()
            fillPath.reset()

            val padX = 6f
            val padY = 8f
            val plotW = (w - padX * 2f).coerceAtLeast(1f)
            val plotH = (h - padY * 2f).coerceAtLeast(1f)
            val stepX = plotW / (maxSamples - 1).toFloat()

            for (i in 0 until maxSamples) {
                val x = padX + i * stepX
                val y = padY + plotH * (1f - (samples[i] / 100f))
                if (i == 0) {
                    linePath.moveTo(x, y)
                    fillPath.moveTo(x, h - padY)
                    fillPath.lineTo(x, y)
                } else {
                    linePath.lineTo(x, y)
                    fillPath.lineTo(x, y)
                }
            }
            fillPath.lineTo(padX + (maxSamples - 1) * stepX, h - padY)
            fillPath.close()

            canvas.drawPath(fillPath, fillPaint)
            canvas.drawPath(linePath, linePaint)
            canvas.drawRoundRect(1f, 1f, w - 1f, h - 1f, r, r, borderPaint)
        }
    }

    // =========================================================================
    // QUEUE & FILE IMPORT
    // =========================================================================

    private fun addUrisToQueue(uris: List<Uri>) {
        scope.launch(Dispatchers.IO) {
            var added = 0
            for (uri in uris) {
                val (name, size) = queryFileMeta(uri)
                val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
                if (!isSupportedInputExt(ext)) continue
                val (w, h) = probeImageDimensions(uri, ext)
                val item = QueueItem(
                    sourceUri = uri,
                    displayName = name,
                    origExt = ext.ifEmpty { "img" }.uppercase(Locale.US),
                    origSize = size,
                    width = w,
                    height = h
                )
                withContext(Dispatchers.Main) {
                    items.add(item)
                    added++
                }
            }
            withContext(Dispatchers.Main) {
                refreshQueueUi()
                updateTotalProgress()
                appendLog("[Import] Menambahkan $added gambar ke antrean (Total antrean: ${items.size}).")
            }
        }
    }

    private fun scanFolderRecursive(treeUri: Uri) {
        scope.launch(Dispatchers.IO) {
            val found = mutableListOf<Uri>()
            val rootDoc = DocumentFile.fromTreeUri(this@MainActivity, treeUri)
            if (rootDoc != null) {
                val stack = kotlin.collections.ArrayDeque<DocumentFile>()
                stack.addLast(rootDoc)
                while (stack.isNotEmpty() && found.size < 300) {
                    val cur = stack.removeLast()
                    cur.listFiles().forEach { child ->
                        if (child.isDirectory) {
                            stack.addLast(child)
                        } else if (child.isFile) {
                            val ext = (child.name ?: "").substringAfterLast('.', "").lowercase(Locale.US)
                            if (isSupportedInputExt(ext)) {
                                found.add(child.uri)
                            }
                        }
                    }
                }
            }
            withContext(Dispatchers.Main) {
                if (found.isEmpty()) {
                    toast("Tidak ada gambar ditemukan di folder tersebut.")
                    appendLog("[Import] Scan folder: 0 gambar ditemukan.")
                } else {
                    appendLog("[Import] Scan folder '${rootDoc?.name ?: "Folder"}' menemukan ${found.size} gambar.")
                    addUrisToQueue(found)
                }
            }
        }
    }

    private fun isSupportedInputExt(ext: String): Boolean {
        return ext in setOf("jpg", "jpeg", "png", "webp", "avif", "heic", "heif", "bmp", "gif", "svg")
    }

    private fun queryFileMeta(uri: Uri): Pair<String, Long> {
        var name = "image_${System.currentTimeMillis()}.jpg"
        var size = 0L
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (c.moveToFirst()) {
                    if (nameIdx >= 0 && !c.isNull(nameIdx)) name = c.getString(nameIdx)
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) size = c.getLong(sizeIdx)
                }
            }
        } catch (_: Exception) {
        }
        return name to size
    }

    private fun probeImageDimensions(uri: Uri, ext: String): Pair<Int, Int> {
        return try {
            if (ext == "svg") {
                contentResolver.openInputStream(uri)?.use {
                    val svg = SVG.getFromInputStream(it)
                    val w = svg.documentWidth.takeIf { d -> d > 0 }?.roundToInt()
                        ?: svg.documentViewBox?.width()?.roundToInt() ?: 1024
                    val h = svg.documentHeight.takeIf { d -> d > 0 }?.roundToInt()
                        ?: svg.documentViewBox?.height()?.roundToInt() ?: 1024
                    w to h
                } ?: (1024 to 1024)
            } else {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, opts)
                }
                if (opts.outWidth > 0 && opts.outHeight > 0) {
                    opts.outWidth to opts.outHeight
                } else {
                    0 to 0
                }
            }
        } catch (_: Exception) {
            0 to 0
        }
    }

    // =========================================================================
    // CONVERSION ENGINE (COLOR-MANAGED HEIC/P3 -> AVIF JNI, WEBP, HEIC, JPG, PNG)
    // =========================================================================

    private fun getBatchConcurrency(): Int {
        val totalCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        return when (selectedThreadMode) {
            "eco" -> 1
            "turbo" -> (totalCores / 2).coerceIn(2, 4)
            else -> 2
        }
    }

    private fun startAllItems() {
        val targets = items.filter { it.status == "idle" || it.status == "error" }
        if (targets.isEmpty()) {
            toast("Tidak ada file yang perlu diproses.")
            return
        }

        val concurrency = getBatchConcurrency()
        val thrPerJob = getSelectedThreadBudget(concurrency)
        val semaphore = Semaphore(concurrency)
        appendLog(
            "[Batch] Memulai ${targets.size} file | CPU=${cpuProfileLabel(selectedThreadMode)} " +
            "(Concurrency=$concurrency, Threads/Encode=$thrPerJob)"
        )

        targets.forEach { item ->
            scope.launch(Dispatchers.IO) {
                semaphore.withPermit {
                    processQueueItem(item, concurrency)
                }
            }
        }
    }

    private fun processSingleItem(item: QueueItem) {
        if (item.status == "converting") return
        val thr = getSelectedThreadBudget(1)
        appendLog("[Single] Memulai ${item.displayName} | CPU=${cpuProfileLabel(selectedThreadMode)} (Threads=$thr)")
        scope.launch(Dispatchers.IO) {
            processQueueItem(item, 1)
        }
    }

    private suspend fun processQueueItem(item: QueueItem, activeConcurrency: Int) {
        val startMs = SystemClock.elapsedRealtime()
        activeCount.incrementAndGet()
        withContext(Dispatchers.Main) {
            item.status = "converting"
            item.errorMsg = null
            refreshQueueUi()
            updateTotalProgress()
        }

        try {
            val fmtIdx = withContext(Dispatchers.Main) { targetFormatSpinner.selectedItemPosition }
            val quality = withContext(Dispatchers.Main) { qualitySeek.progress + 1 }
            val speed = withContext(Dispatchers.Main) { speedSeek.progress }
            val lossless = withContext(Dispatchers.Main) { losslessCheck.isChecked }
            val stripMeta = withContext(Dispatchers.Main) { stripMetadataCheck.isChecked }
            val preserveAlpha = withContext(Dispatchers.Main) { preserveAlphaCheck.isChecked }
            val customW = withContext(Dispatchers.Main) { customWidthInput.text.toString().toIntOrNull() ?: 0 }
            val customH = withContext(Dispatchers.Main) { customHeightInput.text.toString().toIntOrNull() ?: 0 }
            val cpuProfileSnap = selectedThreadMode
            val subSnap = selectedSubsampling
            val tuneSnap = selectedTune
            val colorModeSnap = selectedColorMode
            val resizePresetSnap = selectedResizePreset
            val cropRatioSnap = selectedAspectRatio
            val sharpSnap = selectedSharpness
            val threads = getSelectedThreadBudget(activeConcurrency)

            // Safe decode ceiling to prevent OutOfMemoryError on 48MP-200MP camera images
            val maxSafeDecodeSide = maxOf(4096, resizePresetSnap, customW, customH)
            val allowDisplayP3Output = (fmtIdx == 0 && colorModeSnap == 1)

            // 1. Color-Managed Decode (converts Display P3 / Adobe RGB / BT.2020 HDR cleanly -> sRGB or Display P3)
            val decoded = decodeUriColorManaged(
                uri = item.sourceUri,
                ext = item.origExt.lowercase(Locale.US),
                maxSide = maxSafeDecodeSide,
                allowDisplayP3Target = allowDisplayP3Output
            ) ?: throw IllegalStateException("Gagal decode gambar sumber (${item.origExt})")

            var workBmp = decoded.bitmap
            val targetCs = decoded.targetColorSpace
            val targetColorLabel = if (decoded.isDisplayP3Target) "Display P3 (CICP SMPTE432)" else "sRGB (BT.709)"

            if (item.width == 0 || item.height == 0) {
                item.width = workBmp.width
                item.height = workBmp.height
            }

            appendLog(
                "[Decode] ${item.displayName} (${item.origExt}, ${workBmp.width}x${workBmp.height}) | " +
                "ColorSpace Asli: ${decoded.sourceColorSpaceName} -> Kerja: $targetColorLabel"
            )

            // 2. Center Aspect Ratio Crop (1:1 with Hyperbit EXE)
            val cropRect = calculateCropRect(workBmp.width, workBmp.height, cropRatioSnap)
            if (cropRect != null) {
                val cropped = Bitmap.createBitmap(
                    workBmp,
                    cropRect.left,
                    cropRect.top,
                    cropRect.width(),
                    cropRect.height()
                )
                if (cropped != workBmp) workBmp.recycle()
                workBmp = cropped
            }

            // 3. Color-Managed Resize (preserves exact ColorSpace without dropping P3/sRGB)
            val (targetW, targetH) = computeTargetDimensions(workBmp.width, workBmp.height, resizePresetSnap, customW, customH)
            var dw = targetW
            var dh = targetH
            if (fmtIdx == 2 || fmtIdx == 3) {
                dw = max(2, dw and 1.inv())
                dh = max(2, dh and 1.inv())
            }
            if (dw != workBmp.width || dh != workBmp.height) {
                val scaled = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888, true, targetCs)
                val canvas = Canvas(scaled)
                val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
                canvas.drawBitmap(workBmp, null, Rect(0, 0, dw, dh), paint)
                workBmp.recycle()
                workBmp = scaled
            }

            // Guarantee mutable ARGB_8888 in exact targetCs via color-managed Canvas draw
            workBmp = ensureColorSpaceArgb8888(workBmp, targetCs)

            // Flatten Alpha onto white if user unchecked preserveAlpha or target is JPG
            if (!preserveAlpha || fmtIdx == 4) {
                val opaque = Bitmap.createBitmap(workBmp.width, workBmp.height, Bitmap.Config.ARGB_8888, false, targetCs)
                val canvas = Canvas(opaque)
                canvas.drawColor(Color.WHITE)
                canvas.drawBitmap(workBmp, 0f, 0f, Paint(Paint.DITHER_FLAG))
                workBmp.recycle()
                workBmp = opaque
            }

            // 4. Native C++ Unsharp Mask
            if (sharpSnap > 0 && NativeAvifBridge.isAvailable) {
                NativeAvifBridge.sharpenBitmapNative(workBmp, sharpSnap)
            }

            // 5. Prepare temp output file & log full encode recipe
            val (outExt, mime) = formatExtAndMime(fmtIdx)
            val baseName = item.displayName.substringBeforeLast('.')
            val outDisplayName = "$baseName.$outExt"
            val outDir = File(cacheDir, "hyperbit_out").apply { mkdirs() }
            val outFile = File(outDir, "${item.id}.$outExt")

            val resizeLabel = when {
                customW > 0 || customH > 0 -> "Custom(${workBmp.width}x${workBmp.height})"
                resizePresetSnap > 0 -> "${resizePresetSnap}px(${workBmp.width}x${workBmp.height})"
                else -> "Asli(${workBmp.width}x${workBmp.height})"
            }
            val avifExtras = if (fmtIdx == 0) {
                " | Effort/Speed=$speed | Sub=${subsamplingLabel(subSnap)} | Tune=${tuneLabel(tuneSnap)} | Color=$targetColorLabel"
            } else {
                " | Color=$targetColorLabel"
            }
            appendLog(
                "[Encode] ${item.displayName} -> ${outExt.uppercase(Locale.US)} | Q=${if (lossless) "Lossless" else quality}" +
                avifExtras +
                " | CPU=${cpuProfileLabel(cpuProfileSnap)} ($threads thr) | Dim=$resizeLabel | Crop=$cropRatioSnap | Sharp=${sharpenLabel(sharpSnap)}"
            )

            // 6. Encode according to selected format
            when (fmtIdx) {
                0 -> {
                    if (!NativeAvifBridge.isAvailable) {
                        throw IllegalStateException("Engine AVIF native tidak tersedia: ${NativeAvifBridge.loadError}")
                    }
                    val colorSpaceMode = if (decoded.isDisplayP3Target) 1 else 0
                    val res = NativeAvifBridge.encodeBitmapToAvif(
                        workBmp,
                        outFile.absolutePath,
                        quality,
                        speed,
                        lossless,
                        subSnap,
                        tuneSnap,
                        threads,
                        preserveAlpha,
                        colorSpaceMode,
                        null
                    )
                    if (res != "OK") {
                        throw IllegalStateException(res)
                    }
                }
                1 -> {
                    FileOutputStream(outFile).use { fos ->
                        val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            if (lossless) Bitmap.CompressFormat.WEBP_LOSSLESS else Bitmap.CompressFormat.WEBP_LOSSY
                        } else {
                            @Suppress("DEPRECATION")
                            Bitmap.CompressFormat.WEBP
                        }
                        workBmp.compress(fmt, if (lossless) 100 else quality, fos)
                    }
                }
                2, 3 -> {
                    try {
                        val writer = HeifWriter.Builder(
                            outFile.absolutePath,
                            workBmp.width,
                            workBmp.height,
                            HeifWriter.INPUT_MODE_BITMAP
                        )
                            .setQuality(quality.coerceIn(1, 100))
                            .setMaxImages(1)
                            .build()
                        try {
                            writer.start()
                            writer.addBitmap(workBmp)
                            writer.stop(15000)
                        } finally {
                            writer.close()
                        }
                    } catch (e: Exception) {
                        throw IllegalStateException("HEIC/HEIF gagal (butuh hardware HEVC encoder): ${e.message}")
                    }
                }
                4 -> {
                    FileOutputStream(outFile).use { fos ->
                        workBmp.compress(Bitmap.CompressFormat.JPEG, quality, fos)
                    }
                    if (!stripMeta) {
                        copyBasicExifToJpeg(item.sourceUri, outFile)
                    }
                }
                else -> {
                    FileOutputStream(outFile).use { fos ->
                        workBmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
                    }
                }
            }

            val finalW = workBmp.width
            val finalH = workBmp.height
            workBmp.recycle()

            // 7. Save to User Output Folder (SAF Tree) or Downloads/Hyperbit-AVIF
            val savedUri = persistOutputFile(outFile, outDisplayName, mime)
            val elapsed = (SystemClock.elapsedRealtime() - startMs) / 1000.0

            item.outputFile = outFile
            item.outputUri = savedUri
            item.outputDisplayName = outDisplayName
            item.resultSize = outFile.length()
            item.resultWidth = finalW
            item.resultHeight = finalH
            item.elapsedSec = elapsed
            item.outputIsP3 = decoded.isDisplayP3Target
            item.outputColorLabel = if (decoded.isDisplayP3Target) "Display P3" else "sRGB"

            val pct = if (item.origSize > 0) ((1.0 - item.resultSize.toDouble() / item.origSize) * 100.0).roundToInt() else 0
            withContext(Dispatchers.Main) {
                item.status = "done"
                refreshQueueUi()
                updateTotalProgress()
                appendLog(
                    "[Selesai] $outDisplayName | ${formatBytes(item.origSize)} -> ${formatBytes(item.resultSize)} " +
                    "(${if (pct >= 0) "-$pct%" else "+${-pct}%"}) | ${finalW}x${finalH} | " +
                    "${String.format(Locale.US, "%.2fs", elapsed)} | ${item.outputColorLabel}"
                )
            }
        } catch (t: Throwable) {
            withContext(Dispatchers.Main) {
                item.status = "error"
                item.errorMsg = t.message ?: "Kesalahan tidak diketahui"
                refreshQueueUi()
                updateTotalProgress()
                appendLog("[ERROR] ${item.displayName}: ${item.errorMsg}")
            }
        } finally {
            activeCount.decrementAndGet()
        }
    }

    private fun isDisplayP3ColorSpace(cs: ColorSpace?): Boolean {
        if (cs == null) return false
        val p3 = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
        if (cs == p3) return true
        val name = cs.name.lowercase(Locale.US)
        return name.contains("display p3") || name.contains("dci-p3") || name.contains("p3")
    }

    private fun ensureColorSpaceArgb8888(bmp: Bitmap, targetCs: ColorSpace): Bitmap {
        val curCs = bmp.colorSpace
        val sameSpace = (curCs == targetCs)
        if (bmp.config == Bitmap.Config.ARGB_8888 && bmp.isMutable && sameSpace) {
            return bmp
        }
        val converted = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888, true, targetCs)
        val canvas = Canvas(converted)
        canvas.drawBitmap(bmp, 0f, 0f, Paint(Paint.DITHER_FLAG))
        bmp.recycle()
        return converted
    }

    private fun decodeUriColorManaged(
        uri: Uri,
        ext: String,
        maxSide: Int = 0,
        allowDisplayP3Target: Boolean = false
    ): DecodedSource? {
        val srgb = ColorSpace.get(ColorSpace.Named.SRGB)
        val displayP3 = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)

        if (ext == "svg") {
            val bmp = contentResolver.openInputStream(uri)?.use {
                val svg = SVG.getFromInputStream(it)
                val rawW = svg.documentWidth.takeIf { d -> d > 0 } ?: svg.documentViewBox?.width() ?: 1024f
                val rawH = svg.documentHeight.takeIf { d -> d > 0 } ?: svg.documentViewBox?.height() ?: 1024f
                if (svg.documentViewBox == null && rawW > 0f && rawH > 0f) {
                    svg.setDocumentViewBox(0f, 0f, rawW, rawH)
                }
                var w = rawW.roundToInt().coerceIn(64, 4096)
                var h = rawH.roundToInt().coerceIn(64, 4096)
                if (maxSide > 0 && max(w, h) > maxSide) {
                    val s = maxSide.toFloat() / max(w, h)
                    w = (w * s).roundToInt().coerceAtLeast(1)
                    h = (h * s).roundToInt().coerceAtLeast(1)
                }
                svg.setDocumentWidth(w.toFloat())
                svg.setDocumentHeight(h.toFloat())
                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888, true, srgb)
                val canvas = Canvas(out)
                svg.renderToCanvas(canvas)
                out
            } ?: return null
            return DecodedSource(bmp, "SVG (sRGB)", srgb, false)
        }

        if (ext == "avif" && NativeAvifBridge.isAvailable) {
            val tmp = File(cacheDir, "tmp_decode_${System.nanoTime()}.avif")
            try {
                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tmp).use { output -> input.copyTo(output) }
                }
                val rawBmp = NativeAvifBridge.decodeAvifToBitmap(tmp.absolutePath)
                if (rawBmp != null) {
                    val srcCsName = rawBmp.colorSpace?.name ?: "sRGB"
                    val useP3 = allowDisplayP3Target && isDisplayP3ColorSpace(rawBmp.colorSpace)
                    val targetCs = if (useP3) displayP3 else srgb
                    var bmp = ensureColorSpaceArgb8888(rawBmp, targetCs)
                    if (maxSide > 0 && max(bmp.width, bmp.height) > maxSide) {
                        val s = maxSide.toFloat() / max(bmp.width, bmp.height)
                        val nw = (bmp.width * s).roundToInt().coerceAtLeast(1)
                        val nh = (bmp.height * s).roundToInt().coerceAtLeast(1)
                        val scaled = Bitmap.createBitmap(nw, nh, Bitmap.Config.ARGB_8888, true, targetCs)
                        Canvas(scaled).drawBitmap(bmp, null, Rect(0, 0, nw, nh), Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG))
                        bmp.recycle()
                        bmp = scaled
                    }
                    return DecodedSource(bmp, srcCsName, targetCs, useP3)
                }
            } finally {
                tmp.delete()
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                var detectedSrcName = "sRGB"
                var chosenTargetCs: ColorSpace = srgb
                var isP3Target = false

                val src = ImageDecoder.createSource(contentResolver, uri)
                val decodedBmp = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                    val srcCs = info.colorSpace
                    detectedSrcName = srcCs?.name ?: "Untagged/sRGB"
                    isP3Target = allowDisplayP3Target && isDisplayP3ColorSpace(srcCs)
                    chosenTargetCs = if (isP3Target) displayP3 else srgb

                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.isMutableRequired = true
                    // Explicitly ask Android ImageDecoder/Skia to color-manage Display P3 / AdobeRGB / BT.2020 HDR
                    decoder.setTargetColorSpace(chosenTargetCs)

                    if (maxSide > 0) {
                        val maxDim = max(info.size.width, info.size.height)
                        if (maxDim > maxSide) {
                            val scale = maxSide.toFloat() / maxDim
                            decoder.setTargetSize(
                                (info.size.width * scale).roundToInt().coerceAtLeast(1),
                                (info.size.height * scale).roundToInt().coerceAtLeast(1)
                            )
                        }
                    }
                }

                // Double protection: enforce color-managed ARGB_8888 conversion in case an OEM HEIC decoder ignored setTargetColorSpace
                val safeBmp = ensureColorSpaceArgb8888(decodedBmp, chosenTargetCs)
                return DecodedSource(safeBmp, detectedSrcName, chosenTargetCs, isP3Target)
            }
        } catch (_: Throwable) {
        }

        // Fallback BitmapFactory path (also color-managed)
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        var sample = 1
        if (maxSide > 0 && max(opts.outWidth, opts.outHeight) > maxSide) {
            while (max(opts.outWidth, opts.outHeight) / sample > maxSide) sample *= 2
        }
        val decOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = srgb
            inMutable = true
        }
        val raw = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decOpts) } ?: return null
        val srcName = decOpts.outColorSpace?.name ?: raw.colorSpace?.name ?: "sRGB"
        val safeBmp = ensureColorSpaceArgb8888(raw, srgb)
        return DecodedSource(safeBmp, srcName, srgb, false)
    }

    private fun calculateCropRect(w: Int, h: Int, ratioStr: String): Rect? {
        if (ratioStr == "original" || w <= 0 || h <= 0) return null
        val parts = ratioStr.split(":")
        if (parts.size != 2) return null
        val rw = parts[0].toDoubleOrNull() ?: return null
        val rh = parts[1].toDoubleOrNull() ?: return null
        val targetRatio = rw / rh
        val currentRatio = w.toDouble() / h.toDouble()
        if (abs(currentRatio - targetRatio) < 0.002) return null

        val cropW: Int
        val cropH: Int
        if (currentRatio > targetRatio) {
            cropH = h
            cropW = (h * targetRatio).roundToInt().coerceIn(1, w)
        } else {
            cropW = w
            cropH = (w / targetRatio).roundToInt().coerceIn(1, h)
        }

        val left = (w - cropW) / 2
        val top = (h - cropH) / 2
        return Rect(left, top, left + cropW, top + cropH)
    }

    private fun computeTargetDimensions(w: Int, h: Int, presetLongSide: Int, customW: Int, customH: Int): Pair<Int, Int> {
        if (customW > 0 && customH > 0) return customW to customH
        if (customW > 0) {
            val nh = (h.toDouble() * customW / w).roundToInt().coerceAtLeast(1)
            return customW to nh
        }
        if (customH > 0) {
            val nw = (w.toDouble() * customH / h).roundToInt().coerceAtLeast(1)
            return nw to customH
        }
        if (presetLongSide > 0 && max(w, h) > presetLongSide) {
            val scale = presetLongSide.toDouble() / max(w, h)
            return (w * scale).roundToInt().coerceAtLeast(1) to (h * scale).roundToInt().coerceAtLeast(1)
        }
        return w to h
    }

    private fun copyBasicExifToJpeg(srcUri: Uri, destJpg: File) {
        try {
            contentResolver.openInputStream(srcUri)?.use { input ->
                val srcExif = ExifInterface(input)
                val dstExif = ExifInterface(destJpg.absolutePath)
                listOf(
                    ExifInterface.TAG_MAKE,
                    ExifInterface.TAG_MODEL,
                    ExifInterface.TAG_DATETIME_ORIGINAL,
                    ExifInterface.TAG_COPYRIGHT
                ).forEach { tag ->
                    srcExif.getAttribute(tag)?.let { dstExif.setAttribute(tag, it) }
                }
                dstExif.saveAttributes()
            }
        } catch (_: Exception) {
        }
    }

    private fun persistOutputFile(srcFile: File, displayName: String, mime: String): Uri? {
        val treeUri = outputTreeUri
        if (treeUri != null) {
            try {
                val dir = DocumentFile.fromTreeUri(this, treeUri)
                dir?.findFile(displayName)?.delete()
                val created = dir?.createFile(mime, displayName)
                if (created != null) {
                    contentResolver.openOutputStream(created.uri)?.use { out ->
                        FileInputStream(srcFile).use { inp -> inp.copyTo(out) }
                    }
                    return created.uri
                }
            } catch (_: Exception) {
            }
        }

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cv = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Hyperbit-AVIF")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        FileInputStream(srcFile).use { inp -> inp.copyTo(out) }
                    }
                }
                uri
            } else {
                @Suppress("DEPRECATION")
                val dl = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "Hyperbit-AVIF"
                ).apply { mkdirs() }
                val dest = File(dl, displayName)
                srcFile.copyTo(dest, overwrite = true)
                Uri.fromFile(dest)
            }
        } catch (_: Exception) {
            Uri.fromFile(srcFile)
        }
    }

    // =========================================================================
    // ARCHIVE EXPORT (ZIP & 7Z LZMA2 WITH DUPLICATE NAME PROTECTION)
    // =========================================================================

    private fun exportArchive(is7z: Boolean) {
        val doneItems = items.filter { it.status == "done" && it.outputFile?.exists() == true }
        if (doneItems.isEmpty()) {
            toast("Belum ada file selesai untuk diarsipkan.")
            return
        }

        appendLog("[Arsip] Membuat ${if (is7z) "7Z (LZMA2)" else "ZIP"} untuk ${doneItems.size} file...")
        scope.launch(Dispatchers.IO) {
            try {
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val ext = if (is7z) "7z" else "zip"
                val mime = if (is7z) "application/x-7z-compressed" else "application/zip"
                val archiveName = "Hyperbit_Batch_$stamp.$ext"
                val tmpArchive = File(cacheDir, archiveName)
                val usedNames = mutableSetOf<String>()

                if (is7z) {
                    SevenZOutputFile(tmpArchive).use { sz ->
                        val buf = ByteArray(65536)
                        doneItems.forEach { it ->
                            val f = it.outputFile ?: return@forEach
                            val entryName = uniqueEntryName(it.outputDisplayName, usedNames)
                            val entry = sz.createArchiveEntry(f, entryName)
                            sz.putArchiveEntry(entry)
                            FileInputStream(f).use { fis ->
                                while (true) {
                                    val r = fis.read(buf)
                                    if (r <= 0) break
                                    sz.write(buf, 0, r)
                                }
                            }
                            sz.closeArchiveEntry()
                        }
                    }
                } else {
                    ZipOutputStream(BufferedOutputStream(FileOutputStream(tmpArchive))).use { zos ->
                        val buf = ByteArray(65536)
                        doneItems.forEach { it ->
                            val f = it.outputFile ?: return@forEach
                            val entryName = uniqueEntryName(it.outputDisplayName, usedNames)
                            zos.putNextEntry(ZipEntry(entryName))
                            FileInputStream(f).use { fis ->
                                while (true) {
                                    val r = fis.read(buf)
                                    if (r <= 0) break
                                    zos.write(buf, 0, r)
                                }
                            }
                            zos.closeEntry()
                        }
                    }
                }

                persistOutputFile(tmpArchive, archiveName, mime)

                withContext(Dispatchers.Main) {
                    appendLog("[Arsip] Tersimpan: $archiveName (${formatBytes(tmpArchive.length())})")
                    toast("Arsip disimpan ke Downloads/Hyperbit-AVIF/$archiveName")
                    shareFile(tmpArchive, mime)
                }
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) {
                    appendLog("[ERROR Arsip] ${t.message}")
                    toast("Gagal membuat arsip: ${t.message}")
                }
            }
        }
    }

    private fun uniqueEntryName(desired: String, used: MutableSet<String>): String {
        if (used.add(desired)) return desired
        val dot = desired.lastIndexOf('.')
        val base = if (dot > 0) desired.substring(0, dot) else desired
        val suffix = if (dot > 0) desired.substring(dot) else ""
        var counter = 2
        while (true) {
            val candidate = "${base}_${counter}$suffix"
            if (used.add(candidate)) return candidate
            counter++
        }
    }

    private fun shareFile(file: File, mime: String) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("Hyperbit", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Bagikan / Simpan Hasil"))
        } catch (_: Exception) {
        }
    }

    // =========================================================================
    // SPLIT-SLIDER BEFORE/AFTER COMPARE MODAL WITH PINCH ZOOM & PAN (1x - 8x)
    // =========================================================================

    private fun openCompareModal(item: QueueItem) {
        val outFile = item.outputFile ?: return
        if (!outFile.exists()) return

        toast("Memuat perbandingan visual...")
        appendLog("[Compare] Membuka perbandingan: ${item.displayName} vs ${item.outputDisplayName} (${item.outputColorLabel})")
        scope.launch(Dispatchers.IO) {
            val beforeDecoded = decodeUriColorManaged(
                uri = item.sourceUri,
                ext = item.origExt.lowercase(Locale.US),
                maxSide = 2400,
                allowDisplayP3Target = item.outputIsP3
            )
            val before = beforeDecoded?.bitmap
            val outExt = outFile.extension.lowercase(Locale.US)
            val after = if (outExt == "avif" && NativeAvifBridge.isAvailable) {
                NativeAvifBridge.decodeAvifToBitmap(outFile.absolutePath)
            } else {
                BitmapFactory.decodeFile(outFile.absolutePath)
            }

            withContext(Dispatchers.Main) {
                if (before == null || after == null) {
                    toast("Gagal memuat bitmap perbandingan.")
                    before?.recycle()
                    after?.recycle()
                    return@withContext
                }

                val container = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(bgCard)
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                }

                val savedPct = if (item.origSize > 0) {
                    ((1.0 - item.resultSize.toDouble() / item.origSize) * 100.0).roundToInt()
                } else 0

                container.addView(TextView(this@MainActivity).apply {
                    text = "Kiri: Asli (${formatBytes(item.origSize)}) | Kanan: Hasil (${formatBytes(item.resultSize)}, ${if (savedPct >= 0) "-$savedPct%" else "+${-savedPct}%"}, ${item.outputColorLabel})"
                    setTextColor(textPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.DEFAULT_BOLD
                })

                container.addView(TextView(this@MainActivity).apply {
                    text = "Cubit 2 jari untuk Zoom • Geser gambar saat Zoom • Geser garis hijau untuk bandingkan"
                    setTextColor(textSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setPadding(0, dp(2), 0, dp(8))
                })

                val compareView = SplitCompareView(this@MainActivity, before, after).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(390)
                    )
                }
                container.addView(compareView)

                val zoomButtons = mutableMapOf<Int, Button>()
                val zoomRow = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(10), 0, 0)
                }
                zoomRow.addView(TextView(this@MainActivity).apply {
                    text = "Zoom:"
                    setTextColor(textSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setPadding(0, 0, dp(6), 0)
                })
                listOf(1, 2, 4, 6, 8).forEach { z ->
                    val btn = makeToggleChip("${z}x", z == 1) {
                        compareView.setZoom(z.toFloat())
                    }
                    zoomButtons[z] = btn
                    zoomRow.addView(btn, LinearLayout.LayoutParams(0, dp(32), 1f).apply { rightMargin = dp(4) })
                }
                compareView.onZoomChanged = { currentZoom ->
                    val nearest = listOf(1, 2, 4, 6, 8).minByOrNull { abs(it - currentZoom) } ?: 1
                    zoomButtons.forEach { (k, b) ->
                        styleChip(b, k == nearest && abs(currentZoom - k) < 0.45f)
                    }
                }
                container.addView(zoomRow)

                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Perbandingan Visual 1:1")
                    .setView(container)
                    .setPositiveButton("Tutup") { d, _ -> d.dismiss() }
                    .setOnDismissListener {
                        before.recycle()
                        after.recycle()
                    }
                    .show()
            }
        }
    }

    private class SplitCompareView(
        context: Context,
        private val beforeBmp: Bitmap,
        private val afterBmp: Bitmap
    ) : View(context) {
        private var splitRatio = 0.5f
        private var zoomScale = 1.0f
        private var panX = 0f
        private var panY = 0f
        private var dragMode = 0 // 0=none, 1=split, 2=pan
        private var lastTouchX = 0f
        private var lastTouchY = 0f

        var onZoomChanged: ((Float) -> Unit)? = null

        private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#10B981")
            strokeWidth = 6f
        }
        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#10B981")
            style = Paint.Style.FILL
        }
        private val handleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0A0A0C")
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        private val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(190, 10, 10, 12)
        }
        private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 28f
            typeface = Typeface.DEFAULT_BOLD
        }
        private val zoomTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#34D399")
            textSize = 28f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }

        private val scaleDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val prevScale = zoomScale
                    zoomScale = (zoomScale * detector.scaleFactor).coerceIn(1f, 8f)
                    if (zoomScale <= 1.01f) {
                        zoomScale = 1f
                        panX = 0f
                        panY = 0f
                    } else if (prevScale > 0f) {
                        val ratio = zoomScale / prevScale
                        val cx = width / 2f
                        val cy = height / 2f
                        panX = (panX - (detector.focusX - cx)) * ratio + (detector.focusX - cx)
                        panY = (panY - (detector.focusY - cy)) * ratio + (detector.focusY - cy)
                        clampPan()
                    }
                    onZoomChanged?.invoke(zoomScale)
                    invalidate()
                    return true
                }
            }
        )

        fun setZoom(targetZoom: Float) {
            zoomScale = targetZoom.coerceIn(1f, 8f)
            if (zoomScale <= 1.01f) {
                zoomScale = 1f
                panX = 0f
                panY = 0f
            } else {
                clampPan()
            }
            onZoomChanged?.invoke(zoomScale)
            invalidate()
        }

        private fun clampPan() {
            val maxPanX = ((width * (zoomScale - 1f)) / 2f).coerceAtLeast(0f)
            val maxPanY = ((height * (zoomScale - 1f)) / 2f).coerceAtLeast(0f)
            panX = panX.coerceIn(-maxPanX, maxPanX)
            panY = panY.coerceIn(-maxPanY, maxPanY)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            scaleDetector.onTouchEvent(event)
            parent?.requestDisallowInterceptTouchEvent(true)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastTouchX = event.x
                    lastTouchY = event.y
                    val splitX = width * splitRatio
                    val hitRadius = 32f * resources.displayMetrics.density
                    dragMode = if (zoomScale <= 1.01f || abs(event.x - splitX) <= hitRadius) {
                        1
                    } else {
                        2
                    }
                    if (dragMode == 1) {
                        splitRatio = (event.x / width.coerceAtLeast(1)).coerceIn(0.05f, 0.95f)
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    dragMode = 0
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!scaleDetector.isInProgress && event.pointerCount == 1) {
                        if (dragMode == 1) {
                            splitRatio = (event.x / width.coerceAtLeast(1)).coerceIn(0.05f, 0.95f)
                            invalidate()
                        } else if (dragMode == 2 && zoomScale > 1.01f) {
                            panX += (event.x - lastTouchX)
                            panY += (event.y - lastTouchY)
                            clampPan()
                            invalidate()
                        }
                        lastTouchX = event.x
                        lastTouchY = event.y
                    }
                    return true
                }
                MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragMode = 0
                    return true
                }
            }
            return true
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(Color.parseColor("#0A0A0C"))
            if (width <= 0 || height <= 0 || afterBmp.width <= 0 || afterBmp.height <= 0) return

            val scale = min(width.toFloat() / afterBmp.width, height.toFloat() / afterBmp.height)
            val dw = afterBmp.width * scale
            val dh = afterBmp.height * scale
            val left = (width - dw) / 2f
            val top = (height - dh) / 2f
            val dstRect = RectF(left, top, left + dw, top + dh)

            val splitX = width * splitRatio
            bmpPaint.isFilterBitmap = zoomScale < 3.0f

            // Right side: After (Converted)
            canvas.save()
            canvas.clipRect(splitX, 0f, width.toFloat(), height.toFloat())
            canvas.translate(width / 2f + panX, height / 2f + panY)
            canvas.scale(zoomScale, zoomScale)
            canvas.translate(-width / 2f, -height / 2f)
            canvas.drawBitmap(afterBmp, null, dstRect, bmpPaint)
            canvas.restore()

            // Left side: Before (Original)
            canvas.save()
            canvas.clipRect(0f, 0f, splitX, height.toFloat())
            canvas.translate(width / 2f + panX, height / 2f + panY)
            canvas.scale(zoomScale, zoomScale)
            canvas.translate(-width / 2f, -height / 2f)
            canvas.drawBitmap(beforeBmp, null, dstRect, bmpPaint)
            canvas.restore()

            // Divider line & circle knob
            canvas.drawLine(splitX, 0f, splitX, height.toFloat(), linePaint)
            canvas.drawCircle(splitX, height / 2f, 22f, handlePaint)
            canvas.drawCircle(splitX, height / 2f, 22f, handleStroke)

            // Labels
            canvas.drawRoundRect(14f, 14f, 140f, 60f, 12f, 12f, badgeBg)
            canvas.drawText("ASLI", 42f, 47f, badgeText)

            canvas.drawRoundRect(width - 154f, 14f, width - 14f, 60f, 12f, 12f, badgeBg)
            canvas.drawText("HASIL", width - 126f, 47f, badgeText)

            val zoomLabel = String.format(Locale.US, "%.1fx", zoomScale)
            val zHalf = 54f
            canvas.drawRoundRect(width / 2f - zHalf, 14f, width / 2f + zHalf, 60f, 12f, 12f, badgeBg)
            canvas.drawText(zoomLabel, width / 2f, 47f, zoomTextPaint)
        }
    }

    // =========================================================================
    // UI REFRESH, ESTIMATOR, LABELS & THREAD-SAFE LOGGING
    // =========================================================================

    private fun onTargetFormatChanged() {
        if (!::avifOptionsContainer.isInitialized) return
        val idx = targetFormatSpinner.selectedItemPosition
        avifOptionsContainer.visibility = if (idx == 0) View.VISIBLE else View.GONE
        losslessCheck.isEnabled = (idx == 0 || idx == 1)
        if (idx == 5) {
            qualitySeek.isEnabled = false
        } else {
            qualitySeek.isEnabled = !losslessCheck.isChecked
        }
    }

    private fun estimateOutputSize(item: QueueItem): Long {
        if (item.origSize <= 0) return 0L
        val fmtIdx = targetFormatSpinner.selectedItemPosition
        val q = qualitySeek.progress + 1
        val lossless = losslessCheck.isChecked

        var factor = when (fmtIdx) {
            0 -> if (lossless) 0.72 else 0.08 + (q / 100.0).pow(1.9) * 0.42
            1 -> if (lossless) 0.80 else 0.12 + (q / 100.0).pow(1.7) * 0.50
            2, 3 -> 0.10 + (q / 100.0).pow(1.8) * 0.46
            4 -> 0.18 + (q / 100.0).pow(1.6) * 0.65
            else -> 1.15
        }

        if (fmtIdx == 0 && !lossless) {
            if (selectedSubsampling == 422) factor *= 1.14
            if (selectedSubsampling == 444) factor *= 1.32
        }

        if (item.width > 0 && item.height > 0) {
            val cw = customWidthInput.text.toString().toIntOrNull() ?: 0
            val ch = customHeightInput.text.toString().toIntOrNull() ?: 0
            val (tw, th) = computeTargetDimensions(item.width, item.height, selectedResizePreset, cw, ch)
            val areaRatio = (tw.toDouble() * th) / (item.width.toDouble() * item.height)
            factor *= areaRatio.coerceIn(0.05, 4.0)
        }

        return (item.origSize * factor).roundToLong().coerceAtLeast(1024L)
    }

    private fun updateAllEstimates() {
        if (::queueContainer.isInitialized) refreshQueueUi()
    }

    private fun refreshQueueUi() {
        if (!::queueContainer.isInitialized) return
        queueContainer.removeAllViews()

        val filterIdx = if (::sourceFilterSpinner.isInitialized) sourceFilterSpinner.selectedItemPosition else 0
        val visible = items.filter { item ->
            val e = item.origExt.lowercase(Locale.US)
            when (filterIdx) {
                1 -> e == "jpg" || e == "jpeg"
                2 -> e == "png"
                3 -> e == "webp"
                4 -> e == "avif"
                5 -> e == "heic" || e == "heif"
                6 -> e == "svg"
                7 -> e == "bmp" || e == "gif"
                else -> true
            }
        }

        queueHeaderText.text = "ANTREAN FILE (${visible.size} / ${items.size})"

        if (visible.isEmpty()) {
            queueContainer.addView(TextView(this).apply {
                text = "Belum ada gambar. Ketuk 'Tambah File' atau 'Scan Folder', atau bagikan gambar dari Galeri ke Hyperbit AVIF."
                setTextColor(textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(4), dp(12), dp(4), dp(12))
            })
            return
        }

        visible.forEach { item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundRect(bgInput, 12, borderCol)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }

            val topLine = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topLine.addView(TextView(this).apply {
                text = item.displayName
                setTextColor(textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })

            val statusColor = when (item.status) {
                "done" -> accentGreen
                "converting" -> accentAmber
                "error" -> accentRed
                else -> textSecondary
            }
            val statusLabel = when (item.status) {
                "done" -> "SELESAI"
                "converting" -> "PROSES..."
                "error" -> "ERROR"
                else -> "SIAP"
            }
            topLine.addView(TextView(this).apply {
                text = statusLabel
                setTextColor(statusColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(8), 0, 0, 0)
            })
            row.addView(topLine)

            val dims = if (item.width > 0) "${item.width}x${item.height} • " else ""
            val detailStr = when (item.status) {
                "done" -> {
                    val pct = if (item.origSize > 0) ((1.0 - item.resultSize.toDouble() / item.origSize) * 100.0).roundToInt() else 0
                    "${item.origExt} ${formatBytes(item.origSize)} → ${item.outputDisplayName.substringAfterLast('.').uppercase(Locale.US)} ${formatBytes(item.resultSize)} (${if (pct >= 0) "-$pct%" else "+${-pct}%"}) • ${item.resultWidth}x${item.resultHeight} • ${item.outputColorLabel} • ${String.format(Locale.US, "%.2fs", item.elapsedSec)}"
                }
                "error" -> "Gagal: ${item.errorMsg}"
                else -> "${dims}${item.origExt} ${formatBytes(item.origSize)} • Estimasi: ~${formatBytes(estimateOutputSize(item))}"
            }
            row.addView(TextView(this).apply {
                text = detailStr
                setTextColor(if (item.status == "error") accentRed else textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(0, dp(4), 0, dp(6))
            })

            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            if (item.status == "done" && item.outputFile?.exists() == true) {
                actions.addView(makeSmallButton("Bandingkan") { openCompareModal(item) })
                actions.addView(makeSmallButton("Bagikan") {
                    val mime = formatExtAndMime(targetFormatSpinner.selectedItemPosition).second
                    item.outputFile?.let { shareFile(it, mime) }
                }.apply { (layoutParams as? LinearLayout.LayoutParams)?.leftMargin = dp(6) })
                actions.addView(makeSmallButton("Ulang") { processSingleItem(item) })
            } else if (item.status != "converting") {
                actions.addView(makeSmallButton("Konversi") { processSingleItem(item) })
            }
            actions.addView(makeSmallButton("Hapus") {
                if (item.status != "converting") {
                    items.remove(item)
                    refreshQueueUi()
                    updateTotalProgress()
                    appendLog("[Queue] Menghapus item: ${item.displayName}")
                }
            })
            row.addView(actions)

            queueContainer.addView(row)
        }
    }

    private fun updateTotalProgress() {
        if (!::totalProgressBar.isInitialized) return
        val total = items.size
        val done = items.count { it.status == "done" }
        val err = items.count { it.status == "error" }
        val pct = if (total > 0) ((done + err) * 100 / total) else 0
        totalProgressBar.progress = pct
        totalProgressText.text = when {
            total == 0 -> "Siap — 0 file di antrean"
            done + err == total -> "Batch selesai: $done sukses, $err gagal (100%)"
            else -> "Progres batch: $done/$total selesai ($pct%)"
        }
    }

    private fun getSelectedThreadBudget(concurrency: Int): Int {
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val totalBudget = when (selectedThreadMode) {
            "eco" -> max(2, cores / 2)
            "turbo" -> cores
            else -> max(2, (cores * 3) / 4)
        }
        return (totalBudget / concurrency.coerceAtLeast(1)).coerceIn(1, 8)
    }

    private fun cpuProfileLabel(mode: String): String = when (mode) {
        "eco" -> "Hemat Baterai"
        "turbo" -> "Turbo Max"
        else -> "Seimbang"
    }

    private fun subsamplingLabel(code: Int): String = when (code) {
        444 -> "4:4:4"
        422 -> "4:2:2"
        else -> "4:2:0"
    }

    private fun tuneLabel(code: Int): String = when (code) {
        1 -> "IQ"
        2 -> "SSIM"
        3 -> "PSNR"
        else -> "Auto"
    }

    private fun colorModeLabel(code: Int): String = when (code) {
        1 -> "Pertahankan Display P3 (CICP SMPTE432)"
        else -> "Auto sRGB (Color-Managed)"
    }

    private fun sharpenLabel(level: Int): String = when (level) {
        1 -> "Ringan"
        2 -> "Sedang"
        3 -> "Kuat"
        else -> "Off"
    }

    private fun formatExtAndMime(fmtIdx: Int): Pair<String, String> = when (fmtIdx) {
        0 -> "avif" to "image/avif"
        1 -> "webp" to "image/webp"
        2 -> "heic" to "image/heic"
        3 -> "heif" to "image/heif"
        4 -> "jpg" to "image/jpeg"
        else -> "png" to "image/png"
    }

    private fun appendLog(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val snapshot = synchronized(logLock) {
            logLines.add("[$ts] $msg")
            if (logLines.size > 1500) {
                logLines.subList(0, logLines.size - 1500).clear()
            }
            logLines.joinToString("\n")
        }
        mainHandler.post {
            if (::logTextView.isInitialized) {
                logTextView.text = snapshot
            }
            if (::logScrollView.isInitialized) {
                logScrollView.post {
                    val targetY = (logTextView.bottom - logScrollView.height).coerceAtLeast(0)
                    logScrollView.scrollTo(0, targetY)
                    logScrollView.fullScroll(View.FOCUS_DOWN)
                }
            }
        }
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        return String.format(Locale.US, "%.2f MB", kb / 1024.0)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // =========================================================================
    // COMPACT DARK WIDGET FACTORIES
    // =========================================================================

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun roundRect(fill: Int, radiusDp: Int, stroke: Int? = null): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            if (stroke != null) setStroke(dp(1), stroke)
        }
    }

    private fun makeCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundRect(bgCard, 14, borderCol)
        setPadding(dp(14), dp(14), dp(14), dp(14))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) }
    }

    private fun makeSectionTitle(title: String): TextView = TextView(this).apply {
        text = title
        setTextColor(accentGreen)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.08f
        setPadding(0, 0, 0, dp(8))
    }

    private fun makeSubLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(textSecondary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(0, dp(2), 0, dp(4))
    }

    private fun makeRowBetween(label: String, initialVal: String): Pair<LinearLayout, TextView> {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(TextView(this).apply {
            text = label
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val valView = TextView(this).apply {
            text = initialVal
            setTextColor(accentGreen)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
        }
        row.addView(valView)
        return row to valView
    }

    private fun makeActionButton(label: String, bg: Int, fg: Int, stroke: Int? = null, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundRect(bg, 10, stroke)
            setOnClickListener { onClick() }
        }
    }

    private fun makeSmallButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            background = roundRect(Color.parseColor("#23232D"), 8, borderCol)
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(6) }
            setOnClickListener { onClick() }
        }
    }

    private fun makeToggleChip(label: String, active: Boolean, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(4), dp(4), dp(4), dp(4))
            styleChip(this, active)
            setOnClickListener { onClick() }
        }
    }

    private fun styleChip(btn: Button, active: Boolean) {
        if (active) {
            btn.background = roundRect(Color.parseColor("#133A2E"), 8, accentGreen)
            btn.setTextColor(accentGreen)
            btn.typeface = Typeface.DEFAULT_BOLD
        } else {
            btn.background = roundRect(bgInput, 8, borderCol)
            btn.setTextColor(textSecondary)
            btn.typeface = Typeface.DEFAULT
        }
    }

    private fun <T> refreshToggleGroup(map: Map<T, Button>, selected: T) {
        map.forEach { (k, b) -> styleChip(b, k == selected) }
    }

    private fun makeDarkCheckBox(label: String, checked: Boolean, onChange: (Boolean) -> Unit): CheckBox {
        return CheckBox(this).apply {
            text = label
            isChecked = checked
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
        }
    }

    private fun makeDarkEditText(hintStr: String): EditText {
        return EditText(this).apply {
            hint = hintStr
            setHintTextColor(Color.parseColor("#71717A"))
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            background = roundRect(bgInput, 8, borderCol)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
    }

    private fun darkSpinnerAdapter(items: List<String>): ArrayAdapter<String> {
        return object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getView(position, convertView, parent) as TextView
                tv.setTextColor(textPrimary)
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                return tv
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getDropDownView(position, convertView, parent) as TextView
                tv.setBackgroundColor(bgCard)
                tv.setTextColor(textPrimary)
                tv.setPadding(dp(12), dp(12), dp(12), dp(12))
                return tv
            }
        }
    }

    private fun matchWrap(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
        }
    }

    private fun simpleSeekListener(
        onChanged: (Int) -> Unit,
        onStop: ((Int) -> Unit)? = null
    ): SeekBar.OnSeekBarChangeListener {
        return object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                onChanged(progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                if (seekBar != null) onStop?.invoke(seekBar.progress)
            }
        }
    }
}
