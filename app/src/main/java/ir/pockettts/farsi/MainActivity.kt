package ir.pockettts.farsi

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.ActivityCompat
import ir.pockettts.farsi.engine.*
import ir.pockettts.farsi.studio.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {

    private val pocketEngine: TtsEngine = PocketTtsEngine()
    private val onlineEngine = OnlineNeuralTtsEngine()
    private val kokoroSecondaryEngine: TtsEngine = KokoroFallbackEngine()
    private var mediaPlayer: MediaPlayer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme(
                    colorScheme = darkColorScheme(
                        primary = Color(0xFFF4F4F5),
                        secondary = Color(0xFFE4E4E7),
                        background = Color(0xFF09090B),
                        surface = Color(0xFF151519)
                    )
                ) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        MainScreenHost(
                            pocketEngine = pocketEngine,
                            onlineEngine = onlineEngine,
                            secondaryEngine = kokoroSecondaryEngine,
                            cacheDir = cacheDir,
                            onPlayWav = { wavFile -> playWavFile(wavFile) },
                            onRequestStoragePermission = { requestStoragePermissionsSafely() }
                        )
                    }
                }
            }
        }
    }

    private fun playWavFile(wavFile: File) {
        try {
            mediaPlayer?.release()
            mediaPlayer = MediaPlayer().apply {
                setDataSource(wavFile.absolutePath)
                prepare()
                start()
            }
        } catch (t: Throwable) {
            t.printStackTrace()
        }
    }

    private fun requestStoragePermissionsSafely() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (!Environment.isExternalStorageManager()) {
                    try {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                        startActivity(intent)
                    } catch (_: Throwable) {
                        try {
                            val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                            startActivity(intent)
                        } catch (_: Throwable) {
                        }
                    }
                }
            } else {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                    ),
                    1001
                )
            }
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        try { mediaPlayer?.release() } catch (_: Throwable) {}
        try { pocketEngine.release() } catch (_: Throwable) {}
        try { onlineEngine.release() } catch (_: Throwable) {}
        try { kokoroSecondaryEngine.release() } catch (_: Throwable) {}
        super.onDestroy()
    }
}

class WebBlobBridge(private val context: android.content.Context) {
    @JavascriptInterface
    fun saveBase64DataUrl(dataUrl: String, fileName: String) {
        try {
            val cleanB64 = dataUrl.substringAfter("base64,", "")
            if (cleanB64.isEmpty()) return
            val bytes = Base64.decode(cleanB64, Base64.DEFAULT)
            val cleanName = fileName.ifBlank { "avavazeh_export.wav" }
            val tmp = File(context.cacheDir, cleanName)
            tmp.writeBytes(bytes)
            val mime = if (cleanName.endsWith(".mp3", ignoreCase = true)) "audio/mpeg" else "audio/wav"
            val loc = WavStitcher.saveToPublicDownloads(context, tmp, cleanName, mime)
            try { tmp.delete() } catch (_: Throwable) {}
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(context, "ذخیره شد در $loc", Toast.LENGTH_LONG).show()
            }
        } catch (t: Throwable) {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(context, "خطا در ذخیره فایل: ${t.message}", Toast.LENGTH_LONG).show()
            }
        }
    }
}

@Composable
fun MainScreenHost(
    pocketEngine: TtsEngine,
    onlineEngine: OnlineNeuralTtsEngine,
    secondaryEngine: TtsEngine,
    cacheDir: File,
    onPlayWav: (File) -> Unit,
    onRequestStoragePermission: () -> Unit
) {
    val context = LocalContext.current
    var topMode by remember { mutableStateOf("studio") } // "studio" | "player" | "webview" | "about" | "native"
    var selectedEngineKey by remember { mutableStateOf("online") }

    val persisted = remember { StudioPersistence.loadStudio(context) }
    var playerBookId by remember { mutableStateOf(persisted?.bookId ?: "") }
    var playerBookTitle by remember { mutableStateOf(persisted?.bookTitle ?: "کتاب صوتی فارسی") }
    var playerAuthor by remember { mutableStateOf(persisted?.author ?: "راوی هوشمند") }
    var playerTracks by remember {
        mutableStateOf(
            buildList {
                persisted?.let { st ->
                    val fp = st.fullBookWavPath
                    if (fp != null && File(fp).exists()) {
                        add(
                            PlayerTrackItem(
                                id = "full_${st.bookTitle}",
                                title = "🎧 کل کتاب یکجا: ${st.bookTitle}",
                                subtitle = "${st.author} • فایل کامل کتاب",
                                filePathOrUri = fp
                            )
                        )
                    }
                    st.chapters.forEachIndexed { idx, ch ->
                        val p = ch.wavPath
                        if (p != null && File(p).exists()) {
                            add(
                                PlayerTrackItem(
                                    id = "ch_${ch.id}",
                                    title = "${idx + 1}. ${ch.title}",
                                    subtitle = "${st.bookTitle} • ${formatSecondsMmSs(ch.durationSec)}",
                                    filePathOrUri = p,
                                    durationMs = (ch.durationSec * 1000.0).toLong()
                                )
                            )
                        }
                    }
                }
            }
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF0F0F12))
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(
                Triple("studio", "📚 کتابخانه", Color(0xFFE4E4E7)),
                Triple("player", "🎧 پلی‌یر", Color(0xFFD4D4D8)),
                Triple("webview", "🌐 استودیو وب", Color(0xFFE4E4E7)),
                Triple("about", "ℹ️ درباره", Color(0xFFF4F4F5))
            ).forEach { (key, label, activeColor) ->
                val selected = topMode == key
                Button(
                    onClick = { topMode = key },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (selected) activeColor else Color(0xFF27272A),
                        contentColor = if (selected) Color.Black else Color.White
                    )
                ) {
                    Text(label, fontSize = 12.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                }
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (topMode) {
                "webview" -> OnlineStudioWebViewScreen(onlineEngine = onlineEngine)
                "player" -> AudiobookPlayerScreen(
                    bookId = playerBookId,
                    bookTitle = playerBookTitle,
                    author = playerAuthor,
                    studioTracks = playerTracks
                )
                "about" -> AboutDeveloperScreen(
                    pocketEngine = pocketEngine,
                    onlineEngine = onlineEngine,
                    secondaryEngine = secondaryEngine,
                    selectedEngineKey = selectedEngineKey,
                    onEngineKeyChange = { selectedEngineKey = it },
                    cacheDir = cacheDir,
                    onPlayWav = onPlayWav,
                    onRequestStoragePermission = onRequestStoragePermission
                )
                "native" -> Stage1TestScreen(
                    pocketEngine = pocketEngine,
                    onlineEngine = onlineEngine,
                    secondaryEngine = secondaryEngine,
                    selectedEngineKey = selectedEngineKey,
                    onEngineKeyChange = { selectedEngineKey = it },
                    cacheDir = cacheDir,
                    onPlayWav = onPlayWav,
                    onRequestStoragePermission = onRequestStoragePermission
                )
                else -> BookStudioScreen(
                    pocketEngine = pocketEngine,
                    onlineEngine = onlineEngine,
                    secondaryEngine = secondaryEngine,
                    selectedEngineKey = selectedEngineKey,
                    onEngineKeyChange = { selectedEngineKey = it },
                    onRequestStoragePermission = onRequestStoragePermission,
                    onBookCleared = {
                        playerBookId = ""
                        playerBookTitle = "کتاب صوتی جدید"
                        playerAuthor = ""
                        playerTracks = emptyList()
                    },
                    onSendTracksToPlayer = { bTitle, bAuthor, tracks ->
                        playerBookId = StudioPersistence.loadStudio(context)?.bookId ?: playerBookId
                        playerBookTitle = bTitle
                        playerAuthor = bAuthor
                        playerTracks = tracks
                        topMode = "player"
                    }
                )
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun OnlineStudioWebViewScreen(onlineEngine: OnlineNeuralTtsEngine) {
    val context = LocalContext.current
    val initialUrl = onlineEngine.normalizedServerUrl().ifEmpty { OnlineNeuralTtsEngine.DEFAULT_SHARED_URL }
    var webUrl by remember { mutableStateOf(initialUrl) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var webViewError by remember { mutableStateOf<String?>(null) }

    var pendingFileCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    val webFileChooserLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris = try {
            WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        } catch (_: Throwable) {
            null
        }
        pendingFileCallback?.onReceiveValue(uris)
        pendingFileCallback = null
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF151519))
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedTextField(
                    value = webUrl,
                    onValueChange = { webUrl = it },
                    label = { Text("آدرس استودیو وب", fontSize = 10.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = {
                        val target = webUrl.trim().let {
                            if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it"
                        }
                        webUrl = target
                        try { webViewRef?.loadUrl(target) } catch (_: Throwable) {}
                    }
                ) {
                    Text("بارگذاری", fontSize = 11.sp)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Button(
                    onClick = {
                        try {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(webUrl))
                            context.startActivity(intent)
                        } catch (_: Throwable) {}
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFE4E4E7),
                        contentColor = Color.Black
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("باز کردن در کروم گوشی", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
                OutlinedButton(
                    onClick = {
                        webUrl = if (webUrl == OnlineNeuralTtsEngine.DEFAULT_SHARED_URL)
                            OnlineNeuralTtsEngine.DEFAULT_DEV_URL
                        else
                            OnlineNeuralTtsEngine.DEFAULT_SHARED_URL
                        try { webViewRef?.loadUrl(webUrl) } catch (_: Throwable) {}
                    }
                ) {
                    Text("تغییر سرور", fontSize = 11.sp)
                }
                OutlinedButton(
                    onClick = {
                        try { webViewRef?.reload() } catch (_: Throwable) {}
                    }
                ) {
                    Text("رفرش", fontSize = 11.sp)
                }
            }
        }
        if (webViewError != null) {
            Text(
                text = "خطا در بارگذاری WebView: $webViewError — لطفاً دکمه کروم را بزنید.",
                color = Color(0xFFF87171),
                fontSize = 12.sp,
                modifier = Modifier.padding(16.dp)
            )
        } else {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    try {
                        WebView(ctx).apply {
                            webViewRef = this
                            try {
                                CookieManager.getInstance().setAcceptCookie(true)
                                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            } catch (_: Throwable) {}
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = true
                            settings.mediaPlaybackRequiresUserGesture = false
                            settings.userAgentString = settings.userAgentString.replace("; wv", "")
                            addJavascriptInterface(WebBlobBridge(ctx), "AndroidBlobSaver")
                            setDownloadListener(DownloadListener { url, _, contentDisposition, mimeType, _ ->
                                val fallbackName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                                if (url.startsWith("blob:") || url.startsWith("data:")) {
                                    val safeUrl = url.replace("'", "")
                                    val safeName = fallbackName.replace("'", "")
                                    evaluateJavascript(
                                        "(async()=>{try{const r=await fetch('$safeUrl');const b=await r.blob();const fr=new FileReader();fr.onloadend=()=>{AndroidBlobSaver.saveBase64DataUrl(fr.result,'$safeName')};fr.readAsDataURL(b);}catch(e){}})()",
                                        null
                                    )
                                } else {
                                    try {
                                        val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                        ctx.startActivity(i)
                                    } catch (_: Throwable) {}
                                }
                            })
                            webViewClient = WebViewClient()
                            webChromeClient = object : WebChromeClient() {
                                override fun onShowFileChooser(
                                    webView: WebView?,
                                    filePathCallback: ValueCallback<Array<Uri>>?,
                                    fileChooserParams: FileChooserParams?
                                ): Boolean {
                                    pendingFileCallback?.onReceiveValue(null)
                                    pendingFileCallback = filePathCallback
                                    return try {
                                        val intent = fileChooserParams?.createIntent()
                                            ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                                                addCategory(Intent.CATEGORY_OPENABLE)
                                                type = "*/*"
                                            }
                                        webFileChooserLauncher.launch(intent)
                                        true
                                    } catch (_: Throwable) {
                                        pendingFileCallback = null
                                        false
                                    }
                                }
                            }
                            loadUrl(webUrl)
                        }
                    } catch (t: Throwable) {
                        webViewError = t.message ?: "WebView در این گوشی در دسترس نیست"
                        android.view.View(ctx)
                    }
                }
            )
        }
    }
}

@Composable
fun Stage1TestScreen(
    pocketEngine: TtsEngine,
    onlineEngine: OnlineNeuralTtsEngine,
    secondaryEngine: TtsEngine,
    selectedEngineKey: String,
    onEngineKeyChange: (String) -> Unit,
    cacheDir: File,
    onPlayWav: (File) -> Unit,
    onRequestStoragePermission: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val activeEngine: TtsEngine = when (selectedEngineKey) {
        "online" -> onlineEngine
        "kokoro" -> secondaryEngine
        else -> pocketEngine
    }

    var modelDirPath by remember {
        mutableStateOf(ModelSettings.getModelDir(context).absolutePath)
    }
    var serverUrl by remember { mutableStateOf(onlineEngine.serverBaseUrl) }
    var onlineVoice by remember { mutableStateOf(onlineEngine.selectedVoice) }
    var onlineSecondaryVoice by remember { mutableStateOf(onlineEngine.secondaryVoice) }
    var onlineStyle by remember { mutableStateOf(onlineEngine.selectedStyle) }
    var onlineMultiSpeaker by remember { mutableStateOf(onlineEngine.multiSpeaker) }

    var initResult by remember { mutableStateOf<EngineInitResult?>(null) }
    // توجه: statusMessage باید قبل از modelDirPicker تعریف شود، چون کال‌بک انتخاب پوشه از آن استفاده می‌کند.
    var statusMessage by remember { mutableStateOf("آماده بارگذاری موتور انتخاب‌شده") }
    val modelDirPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val picked = ModelSettings.treeUriToFile(uri)
        if (picked != null) {
            modelDirPath = picked.absolutePath
            ModelSettings.setModelDir(context, picked)
            initResult = null
            statusMessage = "پوشه مدل تنظیم شد: ${picked.absolutePath}"
        } else {
            statusMessage = "این پوشه به مسیر فایل تبدیل نشد. مسیر را دستی وارد کنید."
        }
    }
    var g2pResults by remember { mutableStateOf<List<G2pTestCaseResult>>(emptyList()) }
    var inputSentence by remember {
        mutableStateOf("کابل شارژر را به گوشی وصل کردم و منتظر ماندم تا صفحه روشن شود.")
    }
    var livePhonemes by remember { mutableStateOf("") }
    var isBusy by remember { mutableStateOf(false) }
    var lastSynthesis by remember { mutableStateOf<SynthesisResult?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = "کتاب صوتی فارسی — موتور آفلاین + ۵ صدای آنلاین",
            fontSize = 19.sp,
            fontWeight = FontWeight.Bold,
            color = Color(0xFFFFFFFF)
        )

        // ۱. انتخاب موتور پشت Interface TtsEngine
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF151519))
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("انتخاب موتور (Interface: TtsEngine):", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { onEngineKeyChange("pocket") },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (selectedEngineKey == "pocket") Color(0xFFF4F4F5) else Color(0xFF27272A),
                            contentColor = if (selectedEngineKey == "pocket") Color.Black else Color.White
                        )
                    ) {
                        Text("Pocket-TTS v2 (آفلاین - پیش‌فرض)", fontSize = 12.sp)
                    }
                    Button(
                        onClick = { onEngineKeyChange("online") },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (selectedEngineKey == "online") Color(0xFFE4E4E7) else Color(0xFF27272A),
                            contentColor = if (selectedEngineKey == "online") Color.Black else Color.White
                        )
                    ) {
                        Text("۵ صدای آنلاین (Kore, Puck...)", fontSize = 12.sp)
                    }
                    OutlinedButton(onClick = { onEngineKeyChange("kokoro") }) {
                        Text("Kokoro (دوم)", fontSize = 12.sp)
                    }
                }

                if (selectedEngineKey == "online") {
                    OutlinedTextField(
                        value = serverUrl,
                        onValueChange = {
                            serverUrl = it
                            onlineEngine.serverBaseUrl = it
                        },
                        label = { Text("آدرس سرور آنلاین (Shared URL یا localhost:3000)") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )

                    Text("انتخاب گوینده فارسی (۵ صدا):", fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = Color(0xFF34D399))
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OnlineNeuralTtsEngine.VOICES.forEach { v ->
                            FilterChip(
                                selected = onlineVoice == v.id,
                                onClick = {
                                    onlineVoice = v.id
                                    onlineEngine.selectedVoice = v.id
                                },
                                label = { Text(v.titleFa, fontSize = 12.sp) }
                            )
                        }
                    }

                    Text("انتخاب لحن روایت:", fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = Color(0xFFFFFFFF))
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OnlineNeuralTtsEngine.TONES.forEach { t ->
                            FilterChip(
                                selected = onlineStyle == t.id,
                                onClick = {
                                    onlineStyle = t.id
                                    onlineEngine.selectedStyle = t.id
                                },
                                label = { Text(t.titleFa, fontSize = 12.sp) }
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("پخش چندگوینده (راوی + دیالوگ)", fontSize = 12.sp, color = Color(0xFFD4D4D8))
                        Switch(
                            checked = onlineMultiSpeaker,
                            onCheckedChange = {
                                onlineMultiSpeaker = it
                                onlineEngine.multiSpeaker = it
                            }
                        )
                    }

                    if (onlineMultiSpeaker) {
                        Text("صدای شخصیت دوم:", fontSize = 12.sp, color = Color(0xFFA1A1AA))
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            OnlineNeuralTtsEngine.VOICES.forEach { v ->
                                FilterChip(
                                    selected = onlineSecondaryVoice == v.id,
                                    onClick = {
                                        onlineSecondaryVoice = v.id
                                        onlineEngine.secondaryVoice = v.id
                                    },
                                    label = { Text(v.id, fontSize = 11.sp) }
                                )
                            }
                        }
                    }

                    Button(
                        enabled = !isBusy,
                        onClick = {
                            scope.launch {
                                isBusy = true
                                statusMessage = "در حال بررسی اتصال به سرور آنلاین..."
                                val res = withContext(Dispatchers.IO) {
                                    EnginePreparer.ensureReady(onlineEngine, "online", File(modelDirPath), force = true)
                                }
                                initResult = res
                                statusMessage = res.message
                                isBusy = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("۱. بررسی اتصال به سرور ۵ گوینده آنلاین")
                    }
                } else {
                    OutlinedTextField(
                        value = modelDirPath,
                        onValueChange = {
                            modelDirPath = it
                            ModelSettings.setModelDir(context, File(it))
                        },
                        label = { Text("مسیر پوشه مدل‌ها روی حافظه گوشی (مشترک با استودیو)") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { modelDirPicker.launch(null) },
                            modifier = Modifier.weight(1f)
                        ) { Text("📁 انتخاب پوشه از گوشی", fontSize = 11.sp) }
                        OutlinedButton(
                            onClick = { onRequestStoragePermission() },
                            modifier = Modifier.weight(1f)
                        ) { Text("🔑 مجوز دسترسی", fontSize = 11.sp) }
                    }

                    Text(
                        text = if (ModelSettings.hasAllFilesAccess())
                            "مجوز دسترسی به فایل‌ها: داده شده ✅"
                        else
                            "مجوز دسترسی به فایل‌ها: داده نشده ⚠️",
                        fontSize = 11.sp,
                        color = if (ModelSettings.hasAllFilesAccess()) Color(0xFF34D399) else Color(0xFFFFFFFF)
                    )

                    Button(
                        enabled = !isBusy,
                        onClick = {
                            scope.launch {
                                isBusy = true
                                statusMessage = "در حال بررسی و بارگذاری مدل‌ها..."
                                try {
                                    val res = withContext(Dispatchers.IO) {
                                        EnginePreparer.ensureReady(activeEngine, selectedEngineKey, File(modelDirPath), force = true)
                                    }
                                    initResult = res
                                    statusMessage = res.message
                                } catch (t: Throwable) {
                                    statusMessage = "خطا در بارگذاری: ${t.message ?: t.javaClass.simpleName}"
                                } finally {
                                    isBusy = false
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("۱. بارگذاری مدل‌ها از حافظه گوشی (ایجاد یک‌باره Sessionها)")
                    }

                    OutlinedButton(
                        onClick = { onRequestStoragePermission() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("اعطای دسترسی فایل‌ها برای مدل آفلاین", fontSize = 12.sp)
                    }
                }

                Text(text = statusMessage, fontSize = 12.sp, color = Color(0xFFD4D4D8))

                initResult?.let { res ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        res.fileChecks.forEach { chk ->
                            val badge = if (chk.exists) "✅ موجود" else "❌ غایب"
                            val mb = "%.2f MB".format(chk.sizeBytes / (1024.0 * 1024.0))
                            Text(
                                text = "$badge  ${chk.fileName} ($mb)",
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = if (chk.exists) Color(0xFF34D399) else Color(0xFFF87171)
                            )
                        }
                    }
                }
            }
        }

        // ۲. تست قبولی G2P روی ۴ جمله مرجع (مخصوص موتور آفلاین Pocket-TTS v2)
        if (selectedEngineKey == "pocket") {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF151519))
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "۲. تست قبولی G2P (مقایسه دقیق فونم ۴ جمله مرجع)",
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        color = Color(0xFF34D399)
                    )

                    Button(
                        enabled = !isBusy,
                        onClick = {
                            scope.launch {
                                isBusy = true
                                try {
                                    if (!activeEngine.isReady()) {
                                        val res = withContext(Dispatchers.IO) {
                                            activeEngine.initialize(File(modelDirPath))
                                        }
                                        initResult = res
                                        statusMessage = res.message
                                    }
                                    if (activeEngine.isReady()) {
                                        g2pResults = withContext(Dispatchers.IO) {
                                            activeEngine.runG2pAcceptanceSuite()
                                        }
                                    } else {
                                        statusMessage = "مدل‌های G2P در مسیر $modelDirPath یافت نشدند."
                                    }
                                } catch (t: Throwable) {
                                    statusMessage = "خطا در تست G2P: ${t.message ?: t.javaClass.simpleName}"
                                } finally {
                                    isBusy = false
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFFE4E4E7),
                            contentColor = Color.Black
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("اجرای تست قبولی G2P و چاپ فونم‌های هر ۴ جمله")
                    }

                    g2pResults.forEach { item ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF09090B), RoundedCornerShape(12.dp))
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "جمله #${item.id}: ${item.inputPersian}",
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                    color = Color.White
                                )
                                Text(
                                    text = if (item.passed) "✅ تطابق دقیق (PASS)" else "⚠️ عدم تطابق (DIFF)",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (item.passed) Color(0xFF34D399) else Color(0xFFFFFFFF)
                                )
                            }
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Text(
                                    text = "REF: ${item.expectedPhonemes}",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    color = Color(0xFFA1A1AA)
                                )
                                Text(
                                    text = "OUT: ${item.actualPhonemes}",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    color = if (item.passed) Color(0xFF34D399) else Color(0xFFF87171)
                                )
                            }
                        }
                    }
                }
            }
        }

        // ۳. تایپ جمله، ساخت صدا و پخش + گزارش حافظه
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF151519))
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = if (selectedEngineKey == "online")
                        "۳. ساخت صدا و پخش با گوینده آنلاین ($onlineVoice)"
                    else
                        "۳. ساخت صدا و پخش (FlowLM + Mimi Decoder 24kHz)",
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    color = Color(0xFFFFFFFF)
                )

                OutlinedTextField(
                    value = inputSentence,
                    onValueChange = { inputSentence = it },
                    label = { Text("متن یا جمله فارسی را وارد کنید") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (selectedEngineKey == "pocket") {
                        OutlinedButton(
                            enabled = !isBusy,
                            onClick = {
                                scope.launch {
                                    isBusy = true
                                    try {
                                        if (!activeEngine.isReady()) {
                                            val res = withContext(Dispatchers.IO) {
                                                activeEngine.initialize(File(modelDirPath))
                                            }
                                            initResult = res
                                            statusMessage = res.message
                                        }
                                        if (activeEngine.isReady()) {
                                            livePhonemes = withContext(Dispatchers.IO) {
                                                activeEngine.phonemise(inputSentence, keepEzafe = true)
                                            }
                                        } else {
                                            statusMessage = "مدل‌های G2P در مسیر $modelDirPath یافت نشدند."
                                        }
                                    } catch (t: Throwable) {
                                        statusMessage = "خطا در استخراج فونم: ${t.message ?: t.javaClass.simpleName}"
                                    } finally {
                                        isBusy = false
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("فقط استخراج فونم")
                        }
                    }

                    Button(
                        enabled = !isBusy,
                        onClick = {
                            scope.launch {
                                isBusy = true
                                try {
                                    if (selectedEngineKey != "online" && !activeEngine.isReady()) {
                                        val res = withContext(Dispatchers.IO) {
                                            activeEngine.initialize(File(modelDirPath))
                                        }
                                        initResult = res
                                        if (!res.ready) {
                                            statusMessage = res.message
                                            return@launch
                                        }
                                    }
                                    val outWav = File(cacheDir, "stage1_output.wav")
                                    val res = withContext(Dispatchers.IO) {
                                        activeEngine.synthesizeToWav(inputSentence, outWav) { progress ->
                                            scope.launch(Dispatchers.Main) {
                                                statusMessage = progress
                                            }
                                        }
                                    }
                                    livePhonemes = res.phonemesWithEzafe
                                    lastSynthesis = res
                                    statusMessage = "ساخت صدا کامل شد. در حال پخش..."
                                    onPlayWav(res.wavFile)
                                } catch (t: Throwable) {
                                    statusMessage = "خطا: ${t.message ?: t.javaClass.simpleName}"
                                } finally {
                                    isBusy = false
                                }
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("ساخت صدا و پخش ▶")
                    }
                }

                if (livePhonemes.isNotEmpty()) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Text(
                            text = "Info/Phonemes: $livePhonemes",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            color = Color(0xFFD4D4D8),
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF09090B), RoundedCornerShape(10.dp))
                                .padding(10.dp)
                        )
                    }
                }

                lastSynthesis?.let { syn ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF09090B), RoundedCornerShape(12.dp))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("گزارش عملکرد و حافظه Native:", fontWeight = FontWeight.Bold, color = Color(0xFF34D399))
                        Text("• مدت زمان صدا: %.2f ثانیه (%d فریم)".format(syn.audioDurationSec, syn.totalFrames), fontSize = 12.sp)
                        Text("• زمان تولید: %.2f ثانیه | ضریب سرعت (RTF): %.2fx".format(syn.synthesisTimeSec, syn.rtf), fontSize = 12.sp)
                        Text(
                            "• حافظه Native قبل: %.1f MB | بعد: %.1f MB | تغییرات (Delta): %+.2f MB".format(
                                syn.memoryReport.nativeHeapBeforeMb,
                                syn.memoryReport.nativeHeapAfterMb,
                                syn.memoryReport.nativeHeapDeltaMb
                            ),
                            fontSize = 12.sp,
                            color = Color(0xFFFFFFFF)
                        )
                        Text("• حافظه Java Heap مصرفی: %.1f MB".format(syn.memoryReport.javaHeapUsedMb), fontSize = 12.sp)
                        Button(
                            onClick = { onPlayWav(syn.wavFile) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("پخش مجدد فایل WAV ساخته شده")
                        }
                    }
                }
            }
        }
    }
}