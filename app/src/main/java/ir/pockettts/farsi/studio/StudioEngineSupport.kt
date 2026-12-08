package ir.pockettts.farsi.studio

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import ir.pockettts.farsi.engine.EngineInitResult
import ir.pockettts.farsi.engine.TtsEngine
import java.io.File

/**
 * تنظیمات مشترک پوشه مدل بین «صفحه تست موتور» و «استودیوی ساخت کتاب».
 * مسیر در SharedPreferences ذخیره می‌شود تا هر دو صفحه دقیقاً یک پوشه را ببینند.
 */
object ModelSettings {
    private const val PREF = "pockettts_model_settings_v1"
    private const val KEY_DIR = "model_dir"

    fun defaultDir(): File = File(Environment.getExternalStorageDirectory(), "PocketTTS/model")

    fun getModelDir(context: Context): File {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_DIR, null)
        return if (p.isNullOrBlank()) defaultDir() else File(p)
    }

    fun setModelDir(context: Context, dir: File) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DIR, dir.absolutePath)
            .apply()
    }

    /** آیا مجوز دسترسی به همه فایل‌ها (برای خواندن مدل از حافظه گوشی) داده شده است؟ */
    fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Environment.isExternalStorageManager()
            } catch (_: Throwable) {
                false
            }
        } else {
            true
        }

    /**
     * تبدیل URI درخت پوشه (SAF / OpenDocumentTree) به مسیر واقعی فایل.
     * برای حافظه اصلی (primary) و کارت SD کار می‌کند؛ در غیر این صورت null.
     */
    fun treeUriToFile(uri: Uri): File? {
        return try {
            val docId = DocumentsContract.getTreeDocumentId(uri)
            val parts = docId.split(":", limit = 2)
            val volume = parts[0]
            val rel = if (parts.size > 1) parts[1] else ""
            val base = if (volume.equals("primary", ignoreCase = true)) {
                Environment.getExternalStorageDirectory()
            } else {
                File("/storage/$volume")
            }
            if (rel.isBlank()) base else File(base, rel)
        } catch (_: Throwable) {
            null
        }
    }
}

/** انتخاب موتور بر اساس کلید — تضمین می‌کند موتور انتخاب‌شده دقیقاً همان اجرا شود. */
object EngineResolver {
    const val KEY_POCKET = "pocket"
    const val KEY_ONLINE = "online"
    const val KEY_KOKORO = "kokoro"

    fun resolve(key: String, pocket: TtsEngine, online: TtsEngine, kokoro: TtsEngine): TtsEngine =
        when (key) {
            KEY_ONLINE -> online
            KEY_KOKORO -> kokoro
            else -> pocket
        }

    fun labelFa(key: String): String = when (key) {
        KEY_ONLINE -> "۵ گوینده آنلاین"
        KEY_KOKORO -> "Kokoro (موتور دوم)"
        else -> "Pocket-TTS v2 (آفلاین)"
    }
}

data class EngineFileStatus(
    val fileName: String,
    val exists: Boolean,
    val sizeBytes: Long,
    val plausible: Boolean,
    val note: String
)

data class EngineStatusReport(
    val engineKey: String,
    val engineName: String,
    val modelDir: String,
    val dirExists: Boolean,
    val files: List<EngineFileStatus>,
    val missingCount: Int,
    val invalidCount: Int,
    val sessionsCreated: Boolean,
    val ready: Boolean,
    val message: String
)

/**
 * بازرسی دقیق وضعیت موتور: وجود فایل‌ها، اندازه معقول (اعتبار پایه)،
 * ساخته‌شدن ONNX Sessionها و آمادگی واقعی برای تولید صدا.
 * هیچ تغییری در لایه موتور اعمال نمی‌کند — فقط می‌خواند.
 */
object EngineStatusInspector {

    private fun plausible(name: String, size: Long): Pair<Boolean, String> {
        if (size <= 0L) return Pair(false, "خالی")
        val lower = name.lowercase()
        return when {
            lower.endsWith(".onnx") && size < 4096L -> Pair(false, "کوچک‌تر از حد انتظار")
            lower.endsWith(".onnx.data") && size < 4096L -> Pair(false, "کوچک‌تر از حد انتظار")
            lower.endsWith(".tsv") && size < 16L -> Pair(false, "جدول خالی/ناقص")
            lower.endsWith(".bin") && size < 64L -> Pair(false, "باینری ناقص")
            lower.endsWith(".npy") && size < 64L -> Pair(false, "npy ناقص")
            else -> Pair(true, "سالم")
        }
    }

    fun inspect(
        engine: TtsEngine,
        engineKey: String,
        modelDir: File,
        initResult: EngineInitResult?
    ): EngineStatusReport {
        if (engineKey == EngineResolver.KEY_ONLINE) {
            val ok = initResult?.ready == true
            return EngineStatusReport(
                engineKey = engineKey,
                engineName = engine.engineName,
                modelDir = initResult?.modelDir ?: "",
                dirExists = true,
                files = listOf(
                    EngineFileStatus(
                        fileName = "Online API (/api/persian/tts)",
                        exists = ok,
                        sizeBytes = 0L,
                        plausible = ok,
                        note = if (ok) "متصل" else "عدم اتصال"
                    )
                ),
                missingCount = if (ok) 0 else 1,
                invalidCount = 0,
                sessionsCreated = ok,
                ready = ok,
                message = if (ok) "سرور آنلاین ۵ گوینده متصل و آماده تولید است." else (initResult?.message ?: "اتصال به سرور برقرار نشد.")
            )
        }

        val checks = try {
            engine.checkModelDirectory(modelDir)
        } catch (_: Throwable) {
            emptyList()
        }
        val files = checks.map { c ->
            val (ok, note) = if (c.exists) plausible(c.fileName, c.sizeBytes) else Pair(false, "غایب")
            EngineFileStatus(
                fileName = c.fileName,
                exists = c.exists,
                sizeBytes = c.sizeBytes,
                plausible = ok,
                note = note
            )
        }
        val missing = files.count { !it.exists }
        val invalid = files.count { it.exists && !it.plausible }
        val sessions = initResult?.ready == true && engine.isReady()
        val ready = sessions && missing == 0 && invalid == 0
        val msg = when {
            !modelDir.exists() -> "پوشه مدل وجود ندارد: ${modelDir.absolutePath}"
            missing > 0 -> "$missing فایل مدل غایب است."
            invalid > 0 -> "$invalid فایل مدل ناقص/نامعتبر است."
            !sessions -> "فایل‌ها کامل‌اند ولی Sessionهای ONNX ساخته نشده‌اند (دکمه «بارگذاری» را بزنید)."
            else -> "موتور کامل آماده تولید صدا است."
        }
        return EngineStatusReport(
            engineKey = engineKey,
            engineName = engine.engineName,
            modelDir = modelDir.absolutePath,
            dirExists = modelDir.exists() && modelDir.isDirectory,
            files = files,
            missingCount = missing,
            invalidCount = invalid,
            sessionsCreated = sessions,
            ready = ready,
            message = msg
        )
    }
}

class RenderCancelledException : Exception("تولید صدا توسط کاربر متوقف شد.")

/**
 * نشست مشترک موتور — تک‌منبعِ حقیقت بین «صفحه تست موتور» و «استودیوی ساخت کتاب».
 *
 * چرا لازم است:
 *  ۱. موتور آنلاین با هر فراخوانی initialize() یک درخواست health جدید به سرور می‌زند.
 *     اگر آماده‌بودن به یک نشست مشترک گره بخورد، تعویض تب‌ها باعث تماس تکراری نمی‌شود.
 *  ۲. موتور آفلاین (Pocket/Kokoro) گران است؛ ONNX Sessionها فقط یک بار در همین نشست
 *     ساخته می‌شوند و بین صفحه تست و استودیو به اشتراک گذاشته می‌شوند.
 *  ۳. مسیر پوشه مدل و زمان آخرین init همین‌جا نگه داشته می‌شود تا هر دو صفحه
 *     دقیقاً یک وضعیت را ببینند.
 *
 * این کلاس به موتور دست نمی‌زند؛ فقط initialize/isReady موجود را هماهنگ می‌کند.
 */
object EngineSession {
    data class Snapshot(
        val engineKey: String = "",
        val modelPath: String = "",
        val ready: Boolean = false,
        val message: String = "",
        val lastInitAtMs: Long = 0L
    )

    private var snapshot = Snapshot()

    fun current(): Snapshot = snapshot

    /** آیا همین موتور، با همین مسیر مدل، قبلاً با موفقیت آماده شده است؟ */
    fun isReadyFor(engineKey: String, modelDir: File): Boolean =
        snapshot.engineKey == engineKey &&
            snapshot.modelPath == modelDir.absolutePath &&
            snapshot.ready

    fun markBusy(engineKey: String, modelDir: File, message: String) {
        snapshot = Snapshot(
            engineKey = engineKey,
            modelPath = modelDir.absolutePath,
            ready = false,
            message = message,
            lastInitAtMs = System.currentTimeMillis()
        )
    }

    fun record(
        engineKey: String,
        modelDir: File,
        result: EngineInitResult
    ): EngineInitResult {
        snapshot = Snapshot(
            engineKey = engineKey,
            modelPath = modelDir.absolutePath,
            ready = result.ready,
            message = result.message,
            lastInitAtMs = System.currentTimeMillis()
        )
        return result
    }

    fun reset() {
        snapshot = Snapshot()
    }
}

/**
 * آماده‌سازی موتور با احترام به نشست مشترک.
 *
 * - موتور آنلاین: حتی اگر isReady() همیشه true باشد، یک بار بررسی سلامت سرور انجام می‌شود
 *   تا کاربر پیام واقعی «سرور بالا هست یا نه» را ببیند.
 * - موتور آفلاین: اگر همان موتور با همان مسیر قبلاً آماده شده، دوباره ساخته نمی‌شود.
 *
 * @param force اگر true باشد، بررسی قبلی نادیده گرفته می‌شود (دکمه «بررسی وضعیت»).
 */
object EnginePreparer {
    suspend fun ensureReady(
        engine: TtsEngine,
        engineKey: String,
        modelDir: File,
        force: Boolean = false
    ): EngineInitResult {
        if (!force && EngineSession.isReadyFor(engineKey, modelDir) && engine.isReady()) {
            val snap = EngineSession.current()
            return EngineInitResult(
                ready = true,
                message = snap.message.ifBlank { "موتور از قبل آماده است." },
                modelDir = modelDir.absolutePath,
                fileChecks = try {
                    engine.checkModelDirectory(modelDir)
                } catch (_: Throwable) {
                    emptyList()
                }
            )
        }

        EngineSession.markBusy(engineKey, modelDir, "در حال آماده‌سازی موتور...")
        val result = engine.initialize(modelDir)
        return EngineSession.record(engineKey, modelDir, result)
    }
}


/** توکن لغو واقعی برای توقف پردازش TTS بین بخش‌ها. */
class RenderCancellation {
    @Volatile
    var cancelled: Boolean = false
        private set

    fun reset() {
        cancelled = false
    }

    fun cancel() {
        cancelled = true
    }

    fun throwIfCancelled() {
        if (cancelled) throw RenderCancelledException()
    }
}

/** پاک‌ساز خودکار برچسب‌های نمایشنامه (مثل نراتور:) و واژه‌نامه اختصاصی اصلاح تلفظ */
object PronunciationHelper {
    private const val PREF = "pockettts_pron_rules_v1"
    private const val KEY_RULES = "rules_text"
    private const val KEY_STRIP = "strip_tags"

    private val STANDALONE_TAG_REGEX = Regex("""(?m)^\s*(?:نراتور|راوی|گوینده|Narrator)\s*[:：\-]?\s*$""", RegexOption.IGNORE_CASE)
    private val PREFIX_TAG_REGEX = Regex("""(?m)^\s*(?:نراتور|راوی|گوینده|Narrator)\s*[:：]\s*""", RegexOption.IGNORE_CASE)
    private val BRACKET_NOTE_REGEX = Regex("""\[[^\]]{1,40}\]""")
    private val MULTI_SPACE_REGEX = Regex("""[ \t]{2,}""")
    private val MULTI_NEWLINE_REGEX = Regex("""\n{3,}""")

    fun loadRules(context: Context): String =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_RULES, "") ?: ""

    fun saveRules(context: Context, rules: String) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY_RULES, rules).apply()
    }

    fun loadStripTags(context: Context): Boolean =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY_STRIP, true)

    fun saveStripTags(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putBoolean(KEY_STRIP, enabled).apply()
    }

    fun prepareForTts(text: String, rulesRaw: String, stripTags: Boolean): String {
        var out = text
        if (stripTags) {
            out = STANDALONE_TAG_REGEX.replace(out, "")
            out = PREFIX_TAG_REGEX.replace(out, "")
            out = BRACKET_NOTE_REGEX.replace(out, " ")
        }
        rulesRaw.lines().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("#") && "=" in trimmed) {
                val idx = trimmed.indexOf('=')
                val src = trimmed.substring(0, idx).trim()
                val dst = trimmed.substring(idx + 1).trim()
                if (src.isNotEmpty()) {
                    out = out.replace(src, dst)
                }
            }
        }
        out = MULTI_SPACE_REGEX.replace(out, " ")
        out = MULTI_NEWLINE_REGEX.replace(out, "\n\n")
        return out.trim()
    }
}
