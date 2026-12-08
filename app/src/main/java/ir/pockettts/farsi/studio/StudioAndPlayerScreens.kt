package ir.pockettts.farsi.studio

import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ir.pockettts.farsi.engine.OnlineNeuralTtsEngine
import ir.pockettts.farsi.engine.TtsEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

fun formatSecondsMmSs(sec: Double): String {
    val total = sec.toInt().coerceAtLeast(0)
    val m = total / 60
    val s = total % 60
    return String.format(Locale.US, "%02d:%02d", m, s)
}

fun formatMillisMmSs(ms: Long): String {
    return formatSecondsMmSs(ms / 1000.0)
}

@Composable
fun BookStudioScreen(
    pocketEngine: TtsEngine,
    onlineEngine: OnlineNeuralTtsEngine,
    secondaryEngine: TtsEngine,
    selectedEngineKey: String,
    onEngineKeyChange: (String) -> Unit,
    onRequestStoragePermission: () -> Unit,
    onBookCleared: () -> Unit = {},
    onSendTracksToPlayer: (bookTitle: String, author: String, tracks: List<PlayerTrackItem>) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val studioDir = remember { File(context.filesDir, "audiobook_studio").apply { mkdirs() } }

    val loaded = remember { StudioPersistence.loadStudio(context) }
    var bookId by remember { mutableStateOf(loaded?.bookId ?: java.util.UUID.randomUUID().toString()) }
    var modelDir by remember { mutableStateOf(ModelSettings.getModelDir(context)) }
    val cancellation = remember { RenderCancellation() }
    var engineReport by remember { mutableStateOf<EngineStatusReport?>(null) }
    var sampleWavPath by remember { mutableStateOf<String?>(null) }
    var sampleBusy by remember { mutableStateOf(false) }
    val samplePlayer = remember { mutableStateOf<MediaPlayer?>(null) }

    // پخش‌کننده نمونه هنگام خروج از صفحه آزاد می‌شود تا منابع صوتی نشتی نداشته باشند.
    DisposableEffect(Unit) {
        onDispose {
            try {
                samplePlayer.value?.release()
            } catch (_: Throwable) {
            }
            samplePlayer.value = null
        }
    }

    var bookTitle by remember { mutableStateOf(loaded?.bookTitle ?: "شازده کوچولو (نسخه صوتی)") }
    var author by remember { mutableStateOf(loaded?.author ?: "آنتوان دو سنت اگزوپری") }
    var gapMs by remember { mutableIntStateOf(loaded?.gapMs ?: 800) }
    var fullBookWavPath by remember { mutableStateOf(loaded?.fullBookWavPath) }
    var chapters by remember {
        mutableStateOf(
            loaded?.chapters?.takeIf { it.isNotEmpty() } ?: listOf(
                StudioChapter(
                    title = "فصل اول: آغاز سفر",
                    text = "شازده کوچولو روی سیاره‌اش نشست و به غروب آفتاب نگاه کرد. روباه گفت: ارزشِ گلِ تو به اندازه عمری است که به پایش صرف کرده‌ای."
                )
            )
        )
    }
    var selectedChapterId by remember { mutableStateOf(chapters.first().id) }

    var activeVoice by remember { mutableStateOf(onlineEngine.selectedVoice) }
    var activeStyle by remember { mutableStateOf(onlineEngine.selectedStyle) }
    var isRendering by remember { mutableStateOf(false) }
    var renderProgress by remember { mutableFloatStateOf(0f) }
    var stripScriptTags by remember { mutableStateOf(PronunciationHelper.loadStripTags(context)) }
    var pronRulesText by remember { mutableStateOf(PronunciationHelper.loadRules(context)) }
    val rootView = LocalView.current
    DisposableEffect(isRendering) {
        rootView.keepScreenOn = isRendering
        onDispose { rootView.keepScreenOn = false }
    }
    var statusBanner by remember { mutableStateOf("آماده ایمپورت کتاب یا تولید فصل‌ها") }
    var showCancelBookDialog by remember { mutableStateOf(false) }
    var showDeleteBookDialog by remember { mutableStateOf(false) }

    val modelDirPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val picked = ModelSettings.treeUriToFile(uri)
        if (picked != null) {
            modelDir = picked
            ModelSettings.setModelDir(context, picked)
            engineReport = null
            statusBanner = "پوشه مدل تنظیم شد: ${picked.absolutePath}"
        } else {
            statusBanner = "این پوشه به مسیر فایل تبدیل نشد. مسیر را دستی وارد کنید."
        }
    }

    val activeChapter = chapters.find { it.id == selectedChapterId } ?: chapters.first()

    fun persistNow(
        bTitle: String = bookTitle,
        bAuthor: String = author,
        bGap: Int = gapMs,
        fullPath: String? = fullBookWavPath,
        chs: List<StudioChapter> = chapters
    ) {
        StudioPersistence.saveStudio(context, bookId, bTitle, bAuthor, bGap, fullPath, chs)
    }

    fun clearStudioFiles() {
        try {
            studioDir.listFiles()?.forEach { f -> try { f.delete() } catch (_: Throwable) {} }
        } catch (_: Throwable) {
        }
    }

    fun deleteChapterAudio(ch: StudioChapter) {
        try {
            ch.wavPath?.let { p -> File(p).delete() }
        } catch (_: Throwable) {
        }
        try {
            studioDir.listFiles()?.filter { it.name.startsWith("tmp_${ch.id}_") }?.forEach {
                try { it.delete() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {
        }
    }

    // پخش نمونه با یک پخش‌کننده واحد — قبلاً هر بار MediaPlayer جدید ساخته می‌شد و release نمی‌شد،
    // پس چند نمونه پشت سر هم روی هم پخش می‌شدند.
    fun playSample(path: String) {
        try {
            samplePlayer.value?.release()
        } catch (_: Throwable) {
        }
        samplePlayer.value = try {
            MediaPlayer().apply {
                setDataSource(path)
                prepare()
                start()
            }
        } catch (t: Throwable) {
            statusBanner = "خطا در پخش نمونه: ${t.message ?: t.javaClass.simpleName}"
            null
        }
    }

    // «لغو / بازگشت»: اول پردازش TTS واقعاً متوقف می‌شود، بعد کتاب پاک می‌شود.
    fun cancelCurrentBook() {
        cancellation.cancel()
        try {
            samplePlayer.value?.release()
        } catch (_: Throwable) {
        }
        samplePlayer.value = null
        clearStudioFiles()
        val fresh = StudioChapter(title = "فصل ۱", text = "")
        bookId = java.util.UUID.randomUUID().toString()
        bookTitle = "کتاب صوتی جدید"
        author = "نویسنده ناشناس"
        fullBookWavPath = null
        sampleWavPath = null
        chapters = listOf(fresh)
        selectedChapterId = fresh.id
        persistNow("کتاب صوتی جدید", "نویسنده ناشناس", gapMs, null, listOf(fresh))
        onBookCleared()
        statusBanner = "تولید متوقف و کتاب در حال ساخت لغو شد. حالا می‌توانید کتاب جدیدی ایمپورت کنید."
    }

    // «حذف کتاب»: کتاب، فصل‌ها، فایل‌های صوتی و نشانک‌های همان کتاب کاملاً پاک می‌شوند.
    fun deleteCurrentBook() {
        cancellation.cancel()
        try {
            samplePlayer.value?.release()
        } catch (_: Throwable) {
        }
        samplePlayer.value = null
        clearStudioFiles()
        val oldBookId = bookId
        val fresh = StudioChapter(title = "فصل ۱", text = "")
        bookId = java.util.UUID.randomUUID().toString()
        bookTitle = ""
        author = ""
        fullBookWavPath = null
        sampleWavPath = null
        chapters = listOf(fresh)
        selectedChapterId = fresh.id
        StudioPersistence.clearStudio(context, oldBookId)
        onBookCleared()
        statusBanner = "کتاب، فایل‌های صوتی و نشانک‌هایش حذف شدند."
    }

    val bookFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            isRendering = true
            statusBanner = "در حال خواندن و استخراج فصل‌های کتاب..."
            try {
                val parsed = withContext(Dispatchers.IO) {
                    BookFileParser.parseFromUri(context, uri)
                }
                val newChapters = parsed.chapters.map {
                    StudioChapter(title = it.title, text = it.content)
                }
                clearStudioFiles()
                bookId = java.util.UUID.randomUUID().toString()
                onBookCleared()
                bookTitle = parsed.title
                author = parsed.author
                chapters = newChapters
                selectedChapterId = newChapters.first().id
                fullBookWavPath = null
                persistNow(parsed.title, parsed.author, gapMs, null, newChapters)
                statusBanner = if (parsed.note.isNotEmpty()) {
                    parsed.note
                } else {
                    "فایل ${parsed.formatLabel} با ${newChapters.size} فصل وارد شد."
                }
            } catch (t: Throwable) {
                statusBanner = "خطا در ایمپورت فایل: ${t.message ?: t.javaClass.simpleName}"
            } finally {
                isRendering = false
            }
        }
    }

    suspend fun renderSingleChapter(chapter: StudioChapter, offlineDir: File): StudioChapter {
        val cleanedChapterText = PronunciationHelper.prepareForTts(chapter.text, pronRulesText, stripScriptTags)
        val batches = ChapterSplitter.splitTextIntoBatches(cleanedChapterText.ifBlank { chapter.text }, maxChars = 650)
        val tempWavs = ArrayList<File>(batches.size)
        // موتور انتخاب‌شده دقیقاً همان اجرا می‌شود (Pocket / آنلاین / Kokoro)
        val engine: TtsEngine = EngineResolver.resolve(selectedEngineKey, pocketEngine, onlineEngine, secondaryEngine)

        // آماده‌سازی از طریق نشست مشترک: موتور آنلاین هم واقعاً بررسی می‌شود (قبلاً گارد != KEY_ONLINE
        // باعث می‌شد موتور آنلاین هرگز initialize نشود و خطای سرور فقط وسط تولید معلوم شود).
        val initRes = withContext(Dispatchers.IO) { EnginePreparer.ensureReady(engine, selectedEngineKey, offlineDir) }
        if (!initRes.ready) {
            throw IllegalStateException(initRes.message)
        }

        batches.forEachIndexed { bIdx, batchText ->
            cancellation.throwIfCancelled()
            val partFile = File(studioDir, "tmp_${chapter.id}_${bIdx}.wav")
            // ذخیره خودکار + ادامه تولید: بخش سالم قبلی دوباره ساخته نمی‌شود
            val reusable = partFile.exists() && partFile.length() > 44L
            if (!reusable) {
                statusBanner = "تولید «${chapter.title}» (بخش ${bIdx + 1} از ${batches.size})..."
                if (batches.isNotEmpty()) renderProgress = ((bIdx + 0.5f) / batches.size.toFloat()).coerceIn(0.05f, 0.95f)
                withContext(Dispatchers.IO) {
                    engine.synthesizeToWav(batchText, partFile, null)
                }
            }
            cancellation.throwIfCancelled()
            tempWavs.add(partFile)
        }

        val finalWav = File(studioDir, "ch_${chapter.id}.wav")
        val durSec = withContext(Dispatchers.IO) {
            if (tempWavs.size == 1) {
                tempWavs.first().copyTo(finalWav, overwrite = true)
                val bytes = finalWav.length().coerceAtLeast(44L) - 44L
                bytes.toDouble() / (24000.0 * 2.0)
            } else {
                WavStitcher.concatenateWavFiles(tempWavs, finalWav, gapMs = 260)
            }
        }
        tempWavs.forEach { try { it.delete() } catch (_: Throwable) {} }
        return chapter.copy(wavPath = finalWav.absolutePath, durationSec = durSec, status = "done")
    }

    fun collectPlayerTracks(): List<PlayerTrackItem> {
        val list = ArrayList<PlayerTrackItem>()
        chapters.forEachIndexed { idx, ch ->
            val p = ch.wavPath
            if (p != null && File(p).exists()) {
                list.add(
                    PlayerTrackItem(
                        id = "ch_${ch.id}",
                        title = "${idx + 1}. ${ch.title}",
                        subtitle = "$bookTitle • ${formatSecondsMmSs(ch.durationSec)}",
                        filePathOrUri = p,
                        durationMs = (ch.durationSec * 1000.0).toLong()
                    )
                )
            }
        }
        val fp = fullBookWavPath
        if (fp != null && File(fp).exists()) {
            list.add(
                0,
                PlayerTrackItem(
                    id = "full_$bookTitle",
                    title = "🎧 کل کتاب یکجا: $bookTitle",
                    subtitle = "$author • فایل کامل اتصال‌یافته",
                    filePathOrUri = fp
                )
            )
        }
        return list
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "📚 کتابخانه / ساخت کتاب صوتی",
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            color = Color(0xFFFFFFFF)
        )

        // کارت «کتاب فعلی» + نوار «لغو / بازگشت» و «حذف کتاب» — همیشه در دسترس در مرحله ساخت کتاب
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF151519))
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "📖 کتاب فعلی: " + (bookTitle.ifBlank { "— بدون عنوان —" }),
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    color = Color.White
                )
                Text(
                    text = "${chapters.size} فصل • ${chapters.count { it.status == "done" }} فصل آماده صدا",
                    fontSize = 11.sp,
                    color = Color(0xFFA1A1AA)
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { showCancelBookDialog = true },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("↩️ لغو / بازگشت", fontSize = 12.sp, color = Color(0xFFFFFFFF))
                    }
                    OutlinedButton(
                        onClick = { showDeleteBookDialog = true },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("🗑️ حذف کتاب", fontSize = 12.sp, color = Color(0xFFF87171))
                    }
                }

                if (isRendering) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = Color(0xFFFFFFFF)
                        )
                        Text("در حال تولید صدا (${(renderProgress * 100).toInt()}%) — صفحه روشن می‌ماند", fontSize = 11.sp, color = Color(0xFFFFFFFF))
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .background(Color(0xFF27272A), RoundedCornerShape(4.dp))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(renderProgress.coerceIn(0.04f, 1f))
                                .fillMaxHeight()
                                .background(Color(0xFFFFFFFF), RoundedCornerShape(4.dp))
                        )
                    }
                }
            }
        }

        if (showCancelBookDialog) {
            AlertDialog(
                onDismissRequest = { showCancelBookDialog = false },
                title = { Text("لغو کتاب در حال ساخت؟", fontSize = 15.sp) },
                text = {
                    Text(
                        "اگر تولید در جریان باشد، همان لحظه متوقف می‌شود. کتاب فعلی و فایل‌های صوتی ساخته‌شده‌اش پاک می‌شوند و یک کتاب خالی تازه آماده ایمپورت می‌ماند.",
                        fontSize = 12.sp
                    )
                },
                confirmButton = {
                    Button(
                        onClick = {
                            showCancelBookDialog = false
                            cancelCurrentBook()
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFFF4F4F5),
                            contentColor = Color.Black
                        )
                    ) { Text("بله، لغو کن", fontSize = 12.sp) }
                },
                dismissButton = {
                    TextButton(onClick = { showCancelBookDialog = false }) {
                        Text("انصراف", fontSize = 12.sp)
                    }
                }
            )
        }

        if (showDeleteBookDialog) {
            AlertDialog(
                onDismissRequest = { showDeleteBookDialog = false },
                title = { Text("حذف کامل کتاب؟", fontSize = 15.sp) },
                text = {
                    Text(
                        "کتاب، فصل‌ها، همه فایل‌های صوتی ساخته‌شده و نشانک‌های همین کتاب برای همیشه حذف می‌شوند. این کار قابل بازگشت نیست.",
                        fontSize = 12.sp
                    )
                },
                confirmButton = {
                    Button(
                        onClick = {
                            showDeleteBookDialog = false
                            deleteCurrentBook()
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFFDC2626),
                            contentColor = Color.White
                        )
                    ) { Text("بله، حذف کن", fontSize = 12.sp) }
                },
                dismissButton = {
                    TextButton(onClick = { showDeleteBookDialog = false }) {
                        Text("انصراف", fontSize = 12.sp)
                    }
                }
            )
        }

        // کارت ۱: ایمپورت و مشخصات کتاب
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF151519))
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    enabled = !isRendering,
                    onClick = {
                        bookFilePicker.launch(
                            arrayOf(
                                "text/*",
                                "application/epub+zip",
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                                "application/pdf",
                                "application/rtf",
                                "application/octet-stream"
                            )
                        )
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFE4E4E7),
                        contentColor = Color.Black
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "📂 ایمپورت کتاب (EPUB, DOCX, TXT, HTML, SRT, RTF, PDF)",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = bookTitle,
                        onValueChange = { bookTitle = it; persistNow(bTitle = it) },
                        label = { Text("نام کتاب", fontSize = 11.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = author,
                        onValueChange = { author = it; persistNow(bAuthor = it) },
                        label = { Text("نام نویسنده", fontSize = 11.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }

                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChip(
                        selected = selectedEngineKey == "online",
                        onClick = { onEngineKeyChange("online") },
                        label = { Text("۵ گوینده آنلاین", fontSize = 11.sp) }
                    )
                    FilterChip(
                        selected = selectedEngineKey == "pocket",
                        onClick = { onEngineKeyChange("pocket") },
                        label = { Text("موتور آفلاین Pocket-TTS", fontSize = 11.sp) }
                    )
                    FilterChip(
                        selected = selectedEngineKey == "kokoro",
                        onClick = { onEngineKeyChange("kokoro") },
                        label = { Text("Kokoro (موتور دوم)", fontSize = 11.sp) }
                    )
                }

                Text(
                    text = "موتور فعال برای تولید: " + EngineResolver.labelFa(selectedEngineKey),
                    fontSize = 11.sp,
                    color = Color(0xFF34D399)
                )

                if (selectedEngineKey == "online") {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OnlineNeuralTtsEngine.VOICES.forEach { v ->
                            FilterChip(
                                selected = activeVoice == v.id,
                                onClick = {
                                    activeVoice = v.id
                                    onlineEngine.selectedVoice = v.id
                                },
                                label = { Text(v.titleFa, fontSize = 11.sp) }
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OnlineNeuralTtsEngine.TONES.forEach { t ->
                            FilterChip(
                                selected = activeStyle == t.id,
                                onClick = {
                                    activeStyle = t.id
                                    onlineEngine.selectedStyle = t.id
                                },
                                label = { Text(t.titleFa, fontSize = 11.sp) }
                            )
                        }
                    }
                }
            }
        }

        // کارت ۲: پوشه مدل مشترک + وضعیت دقیق موتور + نمونه ۳۰–۶۰ ثانیه‌ای
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF151519))
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = if (selectedEngineKey == "online") "⚡ وضعیت سرور آنلاین و تست نمونه" else "⚙️ پوشه مدل آفلاین و وضعیت موتور",
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    color = Color(0xFFD4D4D8)
                )

                if (selectedEngineKey != "online") {
                    OutlinedTextField(
                        value = modelDir.absolutePath,
                        onValueChange = {
                            modelDir = File(it)
                            ModelSettings.setModelDir(context, modelDir)
                            engineReport = null
                        },
                        label = { Text("مسیر پوشه مدل‌ها (مشترک با صفحه تست)", fontSize = 11.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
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
                            "مجوز دسترسی به فایل‌ها: داده نشده ⚠️ (برای خواندن مدل از حافظه لازم است)",
                        fontSize = 11.sp,
                        color = if (ModelSettings.hasAllFilesAccess()) Color(0xFF34D399) else Color(0xFFFFFFFF)
                    )
                }

                Button(
                    enabled = !isRendering && !sampleBusy,
                    onClick = {
                        scope.launch {
                            sampleBusy = true
                            try {
                                val engine = EngineResolver.resolve(selectedEngineKey, pocketEngine, onlineEngine, secondaryEngine)
                                val initRes = withContext(Dispatchers.IO) {
                                    EnginePreparer.ensureReady(engine, selectedEngineKey, modelDir, force = true)
                                }
                                engineReport = EngineStatusInspector.inspect(engine, selectedEngineKey, modelDir, initRes)
                                statusBanner = initRes.message
                            } catch (t: Throwable) {
                                statusBanner = "خطا در بررسی موتور: ${t.message ?: t.javaClass.simpleName}"
                            } finally {
                                sampleBusy = false
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFD4D4D8),
                        contentColor = Color.Black
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("🔍 بررسی وضعیت موتور انتخاب‌شده", fontSize = 12.sp, fontWeight = FontWeight.Bold) }

                engineReport?.let { rep ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = (if (rep.ready) "✅ آماده تولید" else "⚠️ ناقص") + " — ${rep.engineName}",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (rep.ready) Color(0xFF34D399) else Color(0xFFFFFFFF)
                        )
                        Text(rep.message, fontSize = 11.sp, color = Color(0xFFD4D4D8))
                        Text(
                            "Sessionهای ONNX: " + (if (rep.sessionsCreated) "ساخته شد ✅" else "ساخته نشد ❌") +
                                " • غایب: ${rep.missingCount} • ناقص: ${rep.invalidCount}",
                            fontSize = 11.sp,
                            color = Color(0xFFA1A1AA)
                        )
                        rep.files.forEach { f ->
                            val badge = when {
                                !f.exists -> "❌ غایب"
                                !f.plausible -> "⚠️ ${f.note}"
                                else -> "✅"
                            }
                            Text(
                                text = "$badge  ${f.fileName}  (%.2f MB)".format(f.sizeBytes / (1024.0 * 1024.0)),
                                fontSize = 10.sp,
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                color = when {
                                    !f.exists -> Color(0xFFF87171)
                                    !f.plausible -> Color(0xFFFFFFFF)
                                    else -> Color(0xFF34D399)
                                }
                            )
                        }
                    }
                }

                HorizontalDivider(color = Color(0xFF27272A))
                Text("🎧 نمونه ۳۰–۶۰ ثانیه‌ای قبل از تولید کل کتاب", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = Color(0xFFFFFFFF))
                Text(
                    "از متن فصل انتخاب‌شده یک نمونه کوتاه ساخته می‌شود تا صدا و کیفیت را قبل از تولید کل کتاب بشنوید.",
                    fontSize = 11.sp,
                    color = Color(0xFFA1A1AA)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !isRendering && !sampleBusy && activeChapter.text.isNotBlank(),
                        onClick = {
                            scope.launch {
                                sampleBusy = true
                                try {
                                    val engine = EngineResolver.resolve(selectedEngineKey, pocketEngine, onlineEngine, secondaryEngine)
                                    val initRes = withContext(Dispatchers.IO) {
                                        EnginePreparer.ensureReady(engine, selectedEngineKey, modelDir)
                                    }
                                    engineReport = EngineStatusInspector.inspect(engine, selectedEngineKey, modelDir, initRes)
                                    if (!initRes.ready) {
                                        statusBanner = initRes.message
                                        return@launch
                                    }
                                    val cleanSampleSrc = PronunciationHelper.prepareForTts(activeChapter.text, pronRulesText, stripScriptTags).ifBlank { activeChapter.text }
                                    val sampleText = ChapterSplitter.splitTextIntoBatches(cleanSampleSrc, maxChars = 420).firstOrNull()
                                        ?: cleanSampleSrc.take(420)
                                    val out = File(studioDir, "sample_preview.wav")
                                    statusBanner = "در حال ساخت نمونه کوتاه..."
                                    withContext(Dispatchers.IO) {
                                        engine.synthesizeToWav(sampleText, out, null)
                                    }
                                    sampleWavPath = out.absolutePath
                                    statusBanner = "نمونه ساخته شد. با دکمه پخش گوش کنید."
                                } catch (t: Throwable) {
                                    statusBanner = "خطا در ساخت نمونه: ${t.message ?: t.javaClass.simpleName}"
                                } finally {
                                    sampleBusy = false
                                }
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("🎧 ساخت نمونه", fontSize = 12.sp) }

                    val sp = sampleWavPath
                    OutlinedButton(
                        enabled = sp != null && File(sp).exists(),
                        onClick = {
                            sp?.let { p -> playSample(p) }
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("▶ پخش نمونه", fontSize = 12.sp) }
                }
            }
        }

        // کارت ۲: مدیریت و ویرایش فصل‌ها
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF151519))
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "فصل‌های کتاب (${chapters.size} فصل)",
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF34D399),
                        fontSize = 14.sp
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            enabled = !isRendering,
                            onClick = {
                                val split = ChapterSplitter.splitIntoChapters(activeChapter.text, activeChapter.title)
                                if (split.size > 1) {
                                    val idx = chapters.indexOfFirst { it.id == activeChapter.id }.coerceAtLeast(0)
                                    val mutable = chapters.toMutableList()
                                    mutable.removeAt(idx)
                                    val created = split.map { StudioChapter(title = it.title, text = it.content) }
                                    mutable.addAll(idx, created)
                                    chapters = mutable
                                    selectedChapterId = created.first().id
                                    persistNow(chs = mutable)
                                    statusBanner = "متن به ${created.size} فصل تقسیم شد."
                                } else {
                                    statusBanner = "متن کوتاه است یا سرصفحه فصل جدیدی پیدا نشد."
                                }
                            }
                        ) {
                            Text("✂️ تقسیم خودکار", fontSize = 11.sp)
                        }
                        OutlinedButton(
                            enabled = !isRendering,
                            onClick = {
                                val next = StudioChapter(
                                    title = "فصل ${chapters.size + 1}",
                                    text = ""
                                )
                                val updated = chapters + next
                                chapters = updated
                                selectedChapterId = next.id
                                persistNow(chs = updated)
                            }
                        ) {
                            Text("➕ فصل", fontSize = 11.sp)
                        }
                    }
                }

                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    chapters.forEachIndexed { idx, ch ->
                        val badge = if (ch.status == "done") "✅ " else ""
                        FilterChip(
                            selected = ch.id == selectedChapterId,
                            onClick = { selectedChapterId = ch.id },
                            label = { Text("$badge${idx + 1}. ${ch.title.take(18)}", fontSize = 11.sp) }
                        )
                    }
                }

                OutlinedTextField(
                    value = activeChapter.title,
                    onValueChange = { newTitle ->
                        val updated = chapters.map {
                            if (it.id == activeChapter.id) it.copy(title = newTitle) else it
                        }
                        chapters = updated
                        persistNow(chs = updated)
                    },
                    label = { Text("عنوان فصل", fontSize = 11.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = activeChapter.text,
                    onValueChange = { newText ->
                        val updated = chapters.map {
                            if (it.id == activeChapter.id) it.copy(text = newText, status = "idle") else it
                        }
                        chapters = updated
                        persistNow(chs = updated)
                    },
                    label = { Text("متن فصل (${activeChapter.text.length} کاراکتر)", fontSize = 11.sp) },
                    minLines = 5,
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !isRendering && activeChapter.text.isNotBlank(),
                        onClick = {
                            scope.launch {
                                isRendering = true
                                cancellation.reset()
                                try {
                                    val rendered = renderSingleChapter(activeChapter, modelDir)
                                    val updated = chapters.map { if (it.id == rendered.id) rendered else it }
                                    chapters = updated
                                    persistNow(chs = updated)
                                    statusBanner = "فصل «${rendered.title}» ساخته شد (${formatSecondsMmSs(rendered.durationSec)})."
                                } catch (e: RenderCancelledException) {
                                    statusBanner = "تولید این فصل توسط شما متوقف شد."
                                } catch (t: Throwable) {
                                    statusBanner = "خطا: ${t.message ?: t.javaClass.simpleName}"
                                } finally {
                                    isRendering = false
                                }
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("🎙️ ساخت صدای این فصل", fontSize = 12.sp)
                    }

                    OutlinedButton(
                        enabled = !isRendering && activeChapter.text.isNotBlank(),
                        onClick = {
                            deleteChapterAudio(activeChapter)
                            val updated = chapters.map {
                                if (it.id == activeChapter.id) it.copy(text = "", wavPath = null, durationSec = 0.0, status = "idle") else it
                            }
                            chapters = updated
                            fullBookWavPath = null
                            persistNow(fullPath = null, chs = updated)
                            statusBanner = "متن این فصل پاک شد؛ می‌توانید متن جدید جایگزین کنید."
                        }
                    ) {
                        Text("🧹 پاک کردن متن", fontSize = 11.sp)
                    }

                    if (chapters.size > 1) {
                        OutlinedButton(
                            enabled = !isRendering,
                            onClick = {
                                // فایل صوتی همین فصل هم پاک می‌شود
                                deleteChapterAudio(activeChapter)
                                val updated = chapters.filterNot { it.id == activeChapter.id }
                                chapters = updated
                                selectedChapterId = updated.first().id
                                persistNow(chs = updated)
                                statusBanner = "فصل و فایل صوتی‌اش حذف شد."
                            }
                        ) {
                            Text("حذف فصل", fontSize = 11.sp, color = Color(0xFFF87171))
                        }
                    }
                }

                if (isRendering) {
                    OutlinedButton(
                        onClick = {
                            cancellation.cancel()
                            statusBanner = "در حال توقف تولید..."
                        },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFF87171)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("⏹ توقف تولید (لغو)", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // کارت پاک‌ساز برچسب‌ها و واژه‌نامه اصلاح تلفظ
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF151519))
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("🎛️ پاک‌ساز متن و اصلاح تلفظ", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = Color(0xFFFFFFFF))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("حذف خودکار تگ‌ها (نراتور:، راوی:، [مکث])", fontSize = 12.sp, color = Color(0xFFD4D4D8))
                    Switch(
                        checked = stripScriptTags,
                        onCheckedChange = {
                            stripScriptTags = it
                            PronunciationHelper.saveStripTags(context, it)
                        }
                    )
                }
                OutlinedTextField(
                    value = pronRulesText,
                    onValueChange = {
                        pronRulesText = it
                        PronunciationHelper.saveRules(context, it)
                    },
                    label = { Text("واژه‌نامه تلفظ (هر خط: کلمه = تلفظ درست)", fontSize = 11.sp) },
                    placeholder = { Text("مثلاً:
غور = قُرچ
ریش‌سفیدان = ریش سفیدان", fontSize = 11.sp) },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        // کارت ۳: تولید کل کتاب و ارسال به پلیر
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF151519))
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("مکث بین فصل‌ها هنگام اتصال کل کتاب:", fontSize = 12.sp, color = Color(0xFFD4D4D8))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(400 to "۰.۴ ثانیه", 800 to "۰.۸ ثانیه", 1400 to "۱.۴ ثانیه").forEach { (ms, label) ->
                        FilterChip(
                            selected = gapMs == ms,
                            onClick = { gapMs = ms; persistNow(bGap = ms) },
                            label = { Text(label, fontSize = 11.sp) }
                        )
                    }
                }

                Button(
                    enabled = !isRendering && chapters.any { it.text.isNotBlank() },
                    onClick = {
                        scope.launch {
                            isRendering = true
                            cancellation.reset()
                            try {
                                val nextList = chapters.toMutableList()
                                for (i in nextList.indices) {
                                    cancellation.throwIfCancelled()
                                    val ch = nextList[i]
                                    if (ch.text.isBlank()) continue
                                    if (ch.status != "done" || ch.wavPath == null || !File(ch.wavPath!!).exists()) {
                                        renderProgress = (i.toFloat() / nextList.size.coerceAtLeast(1).toFloat()).coerceIn(0.02f, 0.98f)
                                        statusBanner = "در حال ضبط فصل ${i + 1} از ${nextList.size}: ${ch.title}"
                                        val res = renderSingleChapter(ch, modelDir)
                                        nextList[i] = res
                                        chapters = nextList.toList()
                                        persistNow(chs = chapters)
                                    }
                                }
                                val wavs = nextList.mapNotNull { it.wavPath?.let { p -> File(p) } }.filter { it.exists() }
                                if (wavs.isNotEmpty()) {
                                    statusBanner = "در حال اتصال همه فصل‌ها به یک فایل کامل کتاب..."
                                    val outFull = File(studioDir, "full_book.wav")
                                    val totalDur = withContext(Dispatchers.IO) {
                                        WavStitcher.concatenateWavFiles(wavs, outFull, gapMs = gapMs)
                                    }
                                    renderProgress = 1f
                                    fullBookWavPath = outFull.absolutePath
                                    persistNow(fullPath = fullBookWavPath, chs = nextList)
                                    statusBanner = "کل کتاب با موفقیت ساخته و متصل شد (${formatSecondsMmSs(totalDur)})."
                                }
                            } catch (e: RenderCancelledException) {
                                statusBanner = "تولید متوقف شد. فصل‌های ساخته‌شده ذخیره شده‌اند؛ با همین دکمه از همان‌جا ادامه دهید."
                            } catch (t: Throwable) {
                                statusBanner = "خطا در تولید کل کتاب: ${t.message ?: t.javaClass.simpleName} — فصل‌های سالم ذخیره شده‌اند."
                            } finally {
                                isRendering = false
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFF4F4F5),
                        contentColor = Color.Black
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("📚 ساخت تمام فصل‌ها + خروجی یکپارچه کتاب", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }

                Text(text = statusBanner, fontSize = 12.sp, color = Color(0xFFD4D4D8))

                val tracks = collectPlayerTracks()
                if (tracks.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { onSendTracksToPlayer(bookTitle, author, tracks) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFE4E4E7),
                                contentColor = Color.Black
                            ),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("🎧 پخش در پلیر کتاب ▶", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }

                        val targetToSave = fullBookWavPath?.let { File(it) }
                            ?: activeChapter.wavPath?.let { File(it) }
                        if (targetToSave != null && targetToSave.exists()) {
                            OutlinedButton(
                                onClick = {
                                    try {
                                        val savedLoc = WavStitcher.saveToPublicDownloads(
                                            context,
                                            targetToSave,
                                            "${bookTitle}.wav"
                                        )
                                        statusBanner = "ذخیره شد در: $savedLoc"
                                    } catch (t: Throwable) {
                                        statusBanner = "خطا در ذخیره: ${t.message}"
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("💾 ذخیره در Downloads", fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun AudiobookPlayerScreen(
    bookId: String,
    bookTitle: String,
    author: String,
    studioTracks: List<PlayerTrackItem>
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var localTracks by remember { mutableStateOf<List<PlayerTrackItem>>(emptyList()) }
    val allTracks = remember(studioTracks, localTracks) { studioTracks + localTracks }

    var currentTrackIndex by remember { mutableIntStateOf(0) }
    var isPlaying by remember { mutableStateOf(false) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var playbackSpeed by remember { mutableFloatStateOf(1.0f) }

    // تایمر خواب (دقیقه یا پایان فصل)
    var sleepMinutesLeft by remember { mutableIntStateOf(0) } // 0 = off, -1 = end of chapter
    var sleepSecondsCountdown by remember { mutableIntStateOf(0) }

    // صدای پس‌زمینه (Ambient)
    var ambientPreset by remember { mutableStateOf(AmbientPreset.NONE) }
    var ambientVolume by remember { mutableFloatStateOf(0.18f) }
    val ambientPlayer = remember { AmbientSoundPlayer() }

    // نشانک‌ها
    var bookmarks by remember(bookId) {
        mutableStateOf(
            StudioPersistence.loadBookmarks(context).filter { it.bookId == bookId || it.bookId.isBlank() }
        )
    }
    var bookmarkNote by remember { mutableStateOf("") }

    var playerStatus by remember { mutableStateOf("یک فصل بسازید یا فایل صوتی از گوشی انتخاب کنید") }
    val mediaPlayerRef = remember { mutableStateOf<MediaPlayer?>(null) }

    fun applySpeed(mp: MediaPlayer, speed: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val params: PlaybackParams = mp.playbackParams
                params.speed = speed
                mp.playbackParams = params
            } catch (_: Throwable) {
            }
        }
    }

    fun loadAndOptionallyPlay(index: Int, autoPlay: Boolean, seekToMs: Long = 0L) {
        if (index !in allTracks.indices) return
        val item = allTracks[index]
        currentTrackIndex = index
        try {
            mediaPlayerRef.value?.release()
            val mp = MediaPlayer().apply {
                if (item.isContentUri) {
                    setDataSource(context, Uri.parse(item.filePathOrUri))
                } else {
                    setDataSource(item.filePathOrUri)
                }
                prepare()
                durationMs = duration.toLong().coerceAtLeast(1L)
                if (seekToMs > 0L && seekToMs < durationMs) {
                    seekTo(seekToMs.toInt())
                    positionMs = seekToMs
                } else {
                    positionMs = 0L
                }
                setOnCompletionListener {
                    isPlaying = false
                    if (sleepMinutesLeft == -1) {
                        sleepMinutesLeft = 0
                        sleepSecondsCountdown = 0
                        ambientPlayer.stop()
                        ambientPreset = AmbientPreset.NONE
                        playerStatus = "پایان فصل — تایمر خواب پخش را متوقف کرد."
                    } else if (currentTrackIndex + 1 < allTracks.size) {
                        loadAndOptionallyPlay(currentTrackIndex + 1, autoPlay = true, seekToMs = 0L)
                    }
                }
            }
            mediaPlayerRef.value = mp
            if (autoPlay) {
                mp.start()
                applySpeed(mp, playbackSpeed)
                isPlaying = true
                playerStatus = "در حال پخش: ${item.title}"
            } else {
                isPlaying = false
                playerStatus = "آماده پخش: ${item.title}"
            }
        } catch (t: Throwable) {
            isPlaying = false
            playerStatus = "خطا در باز کردن فایل صوتی: ${t.message}"
        }
    }

    val audioFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val added = uris.map { uri ->
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Throwable) {
            }
            val name = BookFileParser.getDisplayName(context, uri)
            PlayerTrackItem(
                id = "uri_${uri.hashCode()}",
                title = name.substringBeforeLast('.'),
                subtitle = "فایل صوتی گوشی",
                filePathOrUri = uri.toString(),
                isContentUri = true
            )
        }
        val wasEmpty = allTracks.isEmpty()
        localTracks = localTracks + added
        if (wasEmpty && added.isNotEmpty()) {
            playerStatus = "${added.size} فایل صوتی اضافه شد. دکمه پخش را بزنید."
        }
    }

    // هماهنگ‌سازی موقعیت پخش و تایمر خواب هر ۵۰۰ میلی‌ثانیه
    LaunchedEffect(isPlaying, sleepMinutesLeft) {
        var tick = 0
        while (isPlaying) {
            val mp = mediaPlayerRef.value
            if (mp != null) {
                try {
                    positionMs = mp.currentPosition.toLong()
                    durationMs = mp.duration.toLong().coerceAtLeast(1L)
                    if (tick % 6 == 0 && currentTrackIndex in allTracks.indices) {
                        StudioPersistence.saveResumeState(context, allTracks[currentTrackIndex].id, positionMs)
                    }
                } catch (_: Throwable) {
                }
            }
            if (sleepMinutesLeft > 0) {
                if (tick % 2 == 1) {
                    sleepSecondsCountdown--
                    if (sleepSecondsCountdown in 1..5) {
                        val fade = sleepSecondsCountdown / 5f
                        try { mp?.setVolume(fade, fade) } catch (_: Throwable) {}
                    }
                    if (sleepSecondsCountdown <= 0) {
                        try {
                            mp?.pause()
                            mp?.setVolume(1f, 1f)
                        } catch (_: Throwable) {}
                        isPlaying = false
                        sleepMinutesLeft = 0
                        ambientPlayer.stop()
                        ambientPreset = AmbientPreset.NONE
                        playerStatus = "تایمر خواب پخش را متوقف کرد."
                    }
                }
            }
            tick++
            delay(500L)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            try { mediaPlayerRef.value?.release() } catch (_: Throwable) {}
            ambientPlayer.stop()
        }
    }

    val currentTrack = allTracks.getOrNull(currentTrackIndex)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "پلیر حرفه‌ای کتاب صوتی",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFFFFFFF)
                )
                Text(
                    text = "$bookTitle — $author",
                    fontSize = 12.sp,
                    color = Color(0xFFA1A1AA)
                )
            }
            OutlinedButton(
                onClick = { audioFilePicker.launch(arrayOf("audio/*")) }
            ) {
                Text("📂 افزودن MP3/WAV", fontSize = 11.sp)
            }
        }

        // کارت کنترلر اصلی پخش
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF151519))
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = currentTrack?.title ?: "هنوز فایل صوتی انتخاب نشده",
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    color = Color.White
                )
                Text(text = playerStatus, fontSize = 11.sp, color = Color(0xFF34D399))

                Slider(
                    value = if (durationMs > 0) positionMs.toFloat() / durationMs.toFloat() else 0f,
                    onValueChange = { frac ->
                        val target = (frac * durationMs).toLong()
                        positionMs = target
                        try { mediaPlayerRef.value?.seekTo(target.toInt()) } catch (_: Throwable) {}
                    },
                    enabled = currentTrack != null && durationMs > 0
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(formatMillisMmSs(positionMs), fontSize = 11.sp, color = Color(0xFFD4D4D8))
                    Text(formatMillisMmSs(durationMs), fontSize = 11.sp, color = Color(0xFFD4D4D8))
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        enabled = currentTrackIndex > 0,
                        onClick = { loadAndOptionallyPlay(currentTrackIndex - 1, autoPlay = true) }
                    ) { Text("⏮", fontSize = 14.sp) }

                    OutlinedButton(
                        enabled = currentTrack != null,
                        onClick = {
                            val mp = mediaPlayerRef.value ?: return@OutlinedButton
                            val next = (mp.currentPosition - 15000).coerceAtLeast(0)
                            mp.seekTo(next)
                            positionMs = next.toLong()
                        }
                    ) { Text("-15s", fontSize = 12.sp) }

                    Button(
                        enabled = allTracks.isNotEmpty(),
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFFF4F4F5),
                            contentColor = Color.Black
                        ),
                        modifier = Modifier.size(58.dp),
                        onClick = {
                            val mp = mediaPlayerRef.value
                            if (mp == null) {
                                loadAndOptionallyPlay(currentTrackIndex.coerceIn(0, allTracks.lastIndex), autoPlay = true)
                            } else if (isPlaying) {
                                mp.pause()
                                isPlaying = false
                                playerStatus = "مکث موقت"
                            } else {
                                mp.start()
                                applySpeed(mp, playbackSpeed)
                                isPlaying = true
                                playerStatus = "در حال پخش: ${currentTrack?.title ?: ""}"
                            }
                        }
                    ) {
                        Text(if (isPlaying) "⏸" else "▶", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    }

                    OutlinedButton(
                        enabled = currentTrack != null,
                        onClick = {
                            val mp = mediaPlayerRef.value ?: return@OutlinedButton
                            val next = (mp.currentPosition + 30000).coerceAtMost(mp.duration)
                            mp.seekTo(next)
                            positionMs = next.toLong()
                        }
                    ) { Text("+30s", fontSize = 12.sp) }

                    OutlinedButton(
                        enabled = currentTrackIndex + 1 < allTracks.size,
                        onClick = { loadAndOptionallyPlay(currentTrackIndex + 1, autoPlay = true) }
                    ) { Text("⏭", fontSize = 14.sp) }
                }

                // کنترل سرعت پخش
                Text("سرعت گوینده:", fontSize = 12.sp, color = Color(0xFFA1A1AA))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f).forEach { spd ->
                        FilterChip(
                            selected = playbackSpeed == spd,
                            onClick = {
                                playbackSpeed = spd
                                mediaPlayerRef.value?.let { if (isPlaying) applySpeed(it, spd) }
                            },
                            label = { Text("${spd}x", fontSize = 11.sp) }
                        )
                    }
                }
            }
        }

        // کارت تایمر خواب و صدای پس‌زمینه
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF151519))
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val timerBadge = when {
                    sleepMinutesLeft > 0 -> "فعال (${formatSecondsMmSs(sleepSecondsCountdown.toDouble())})"
                    sleepMinutesLeft == -1 -> "تا پایان این فصل"
                    else -> "خاموش"
                }
                Text("⏳ تایمر خواب: $timerBadge", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = Color(0xFFFFFFFF))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(0 to "خاموش", 10 to "۱۰ دقیقه", 20 to "۲۰ دقیقه", 30 to "۳۰ دقیقه", 45 to "۴۵ دقیقه", -1 to "پایان فصل").forEach { (m, lbl) ->
                        FilterChip(
                            selected = sleepMinutesLeft == m,
                            onClick = {
                                sleepMinutesLeft = m
                                sleepSecondsCountdown = if (m > 0) m * 60 else 0
                            },
                            label = { Text(lbl, fontSize = 11.sp) }
                        )
                    }
                }

                HorizontalDivider(color = Color(0xFF27272A))
                Text("🌧️ صدای آرامش‌بخش پس‌زمینه (آفلاین):", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = Color(0xFFD4D4D8))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AmbientPreset.entries.forEach { preset ->
                        FilterChip(
                            selected = ambientPreset == preset,
                            onClick = {
                                ambientPreset = preset
                                ambientPlayer.start(preset, ambientVolume)
                            },
                            label = { Text(preset.labelFa, fontSize = 11.sp) }
                        )
                    }
                }
                if (ambientPreset != AmbientPreset.NONE) {
                    Slider(
                        value = ambientVolume,
                        valueRange = 0.02f..0.45f,
                        onValueChange = {
                            ambientVolume = it
                            ambientPlayer.setVolume(it)
                        }
                    )
                }
            }
        }

        // کارت نشانک‌های زمانی (Bookmarks)
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF151519))
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("🔖 نشانک‌های زمانی (${bookmarks.size})", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = Color(0xFF34D399))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = bookmarkNote,
                        onValueChange = { bookmarkNote = it },
                        label = { Text("یادداشت کوتاه...", fontSize = 11.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        enabled = currentTrack != null,
                        onClick = {
                            val t = currentTrack ?: return@Button
                            val nb = AudiobookBookmark(
                                bookId = bookId,
                                trackId = t.id,
                                trackTitle = t.title,
                                positionMs = positionMs,
                                note = bookmarkNote.ifBlank { "نشانک در ${formatMillisMmSs(positionMs)}" }
                            )
                            bookmarks = listOf(nb) + bookmarks
                            bookmarkNote = ""
                            StudioPersistence.saveBookmarksForBook(context, bookId, bookmarks)
                        }
                    ) { Text("ثبت", fontSize = 12.sp) }
                }
                bookmarks.take(8).forEach { bm ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF09090B), RoundedCornerShape(10.dp))
                            .clickable {
                                val targetIdx = allTracks.indexOfFirst { it.id == bm.trackId }
                                if (targetIdx >= 0) {
                                    loadAndOptionallyPlay(targetIdx, autoPlay = true, seekToMs = bm.positionMs)
                                }
                            }
                            .padding(8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${bm.trackTitle} • ${formatMillisMmSs(bm.positionMs)}", fontSize = 11.sp, color = Color(0xFFFFFFFF))
                            Text(bm.note, fontSize = 12.sp, color = Color.White)
                        }
                        TextButton(onClick = {
                            bookmarks = bookmarks.filterNot { it.id == bm.id }
                            StudioPersistence.saveBookmarksForBook(context, bookId, bookmarks)
                        }) {
                            Text("حذف", fontSize = 11.sp, color = Color(0xFFF87171))
                        }
                    }
                }
            }
        }

        // لیست فصل‌ها و فایل‌های صوتی
        if (allTracks.isNotEmpty()) {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF151519))
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("فهرست پخش (${allTracks.size})", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = Color.White)
                    allTracks.forEachIndexed { idx, track ->
                        val active = idx == currentTrackIndex
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    if (active) Color(0xFF27272A) else Color(0xFF09090B),
                                    RoundedCornerShape(10.dp)
                                )
                                .clickable { loadAndOptionallyPlay(idx, autoPlay = true) }
                                .padding(10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = track.title,
                                    fontSize = 12.sp,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                    color = if (active) Color(0xFFFFFFFF) else Color.White
                                )
                                Text(text = track.subtitle, fontSize = 10.sp, color = Color(0xFFA1A1AA))
                            }
                            Text(if (active && isPlaying) "🔊" else "▶", fontSize = 14.sp)
                        }
                    }
                }
            }
        }
    }
}
