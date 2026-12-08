package ir.pockettts.farsi.engine

import android.os.Debug
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class OnlineVoicePreset(
    val id: String,
    val titleFa: String,
    val descFa: String
)

data class OnlineTonePreset(
    val id: String,
    val titleFa: String
)

/**
 * موتور آنلاین چندگوینده فارسی پشت همان رابط استاندارد TtsEngine
 * پشتیبانی از ۵ گوینده نیورال (Kore, Puck, Fenrir, Charon, Zephyr) + ۴ لحن + دیالوگ چندگوینده
 * نکته: از مسیرهای سروری /api/persian/tts و /api/persian/render-full-chapter استفاده می‌کند.
 */
class OnlineNeuralTtsEngine(
    var serverBaseUrl: String = DEFAULT_SHARED_URL
) : TtsEngine {

    companion object {
        const val DEFAULT_SHARED_URL = "https://remix-studio-1913.ai.studio"
        const val DEFAULT_DEV_URL = "https://remix-707261294652.europe-west2.run.app"

        val VOICES = listOf(
            OnlineVoicePreset("Kore", "کوره (Kore)", "صدای لطیف، شمرده، گرم و آرامش‌بخش زنانه"),
            OnlineVoicePreset("Puck", "پوک (Puck)", "صدای رسا، باانرژی و روایی مردانه"),
            OnlineVoicePreset("Fenrir", "فنریر (Fenrir)", "صدای بم، عمیق و حماسی کلاسیک"),
            OnlineVoicePreset("Charon", "کارون (Charon)", "صدای پخته، متین و موقر رادیویی"),
            OnlineVoicePreset("Zephyr", "زفیر (Zephyr)", "صدای روشن، دوستانه و معاصر")
        )

        val TONES = listOf(
            OnlineTonePreset("poetic_warm", "راوی گرم و صمیمی"),
            OnlineTonePreset("solemn", "فاخر و ادیبانه"),
            OnlineTonePreset("gentle_whisper", "نجواگونه و آرامش‌بخش"),
            OnlineTonePreset("dynamic_story", "دراماتیک و پرکشش")
        )
    }

    override val engineId: String = "online_neural_5_voices"
    override val engineName: String = "صداهای آنلاین فارسی (۵ گوینده: Kore, Puck, Fenrir, Charon, Zephyr)"

    var selectedVoice: String = "Kore"
    var secondaryVoice: String = "Puck"
    var selectedStyle: String = "poetic_warm"
    var multiSpeaker: Boolean = false

    private var serverReady = false

    override fun checkModelDirectory(modelDir: File): List<ModelFileCheck> {
        // موتور آنلاین نیازی به فایل مدل آفلاین روی گوشی ندارد
        return listOf(
            ModelFileCheck("Online API (/api/persian/tts)", serverReady, 0L)
        )
    }

    fun normalizedServerUrl(): String {
        var u = serverBaseUrl.trim().trimEnd('/')
        if (u.isEmpty()) return ""
        if (!u.startsWith("http://", ignoreCase = true) && !u.startsWith("https://", ignoreCase = true)) {
            u = "https://$u"
        } else if (u.startsWith("http://", ignoreCase = true) && u.contains(".run.app", ignoreCase = true)) {
            u = "https://" + u.removePrefix("http://")
        }
        return u.trimEnd('/')
    }

    override fun initialize(modelDir: File): EngineInitResult {
        val base = normalizedServerUrl()
        if (base.isEmpty()) {
            serverReady = false
            return EngineInitResult(
                ready = false,
                message = "آدرس سرور آنلاین خالی است.",
                modelDir = base,
                fileChecks = emptyList()
            )
        }
        return try {
            val conn = (URL("$base/api/health").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
                instanceFollowRedirects = false
            }
            val code = conn.responseCode
            val body = try {
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText() ?: ""
            } catch (_: Exception) {
                ""
            }
            conn.disconnect()

            if (code in 200..299 && body.contains("\"status\":\"ok\"")) {
                serverReady = true
                EngineInitResult(
                    ready = true,
                    message = "اتصال به سرور آنلاین ۵ گوینده برقرار شد ($base).",
                    modelDir = base,
                    fileChecks = checkModelDirectory(modelDir)
                )
            } else if (code in 300..399 || code == 401 || code == 403 || code == 404) {
                serverReady = false
                EngineInitResult(
                    ready = false,
                    message = "کد وضعیت $code از $base. اگر لینک پیش‌نمایش خصوصی است، اپ را در AI Studio پابلیش (Share) کنید یا از تب «استودیو آنلاین (WebView)» استفاده نمایید.",
                    modelDir = base,
                    fileChecks = checkModelDirectory(modelDir)
                )
            } else {
                serverReady = false
                EngineInitResult(
                    ready = false,
                    message = "خطای اتصال سرور (کد $code): $body",
                    modelDir = base,
                    fileChecks = checkModelDirectory(modelDir)
                )
            }
        } catch (e: Exception) {
            serverReady = false
            EngineInitResult(
                ready = false,
                message = "خطا در برقراری ارتباط با سرور: ${e.message}",
                modelDir = base,
                fileChecks = checkModelDirectory(modelDir)
            )
        }
    }

    override fun isReady(): Boolean = true

    override fun normalize(text: String): String = NormalizeFa.normalizeForModel(text)

    override fun phonemise(text: String, keepEzafe: Boolean): String {
        return NormalizeFa.normalizeForModel(text)
    }

    override fun runG2pAcceptanceSuite(): List<G2pTestCaseResult> {
        return TtsEngine.G2P_ACCEPTANCE_REFERENCE.map { (id, persian, expected) ->
            val norm = normalize(persian)
            G2pTestCaseResult(
                id = id,
                inputPersian = persian,
                normalizedText = norm,
                expectedPhonemes = expected,
                actualPhonemes = "(موتور آنلاین مستقیماً متن فارسی را به صدای ۲۴ کیلوهرتز تبدیل می‌کند؛ برای تست فونم‌های ByT5 موتور آفلاین Pocket-TTS v2 را انتخاب کنید)",
                passed = false,
                latencyMs = 0L
            )
        }
    }

    override fun synthesizeToWav(
        text: String,
        outputWav: File,
        onStatus: ((String) -> Unit)?
    ): SynthesisResult {
        val base = normalizedServerUrl()
        require(base.isNotEmpty()) { "لطفاً آدرس سرور آنلاین را وارد کنید." }

        val (nativeBefore, _) = getMemorySnapshotMb()
        val startNs = System.nanoTime()

        onStatus?.invoke("در حال نرمال‌سازی متن و ارسال به سرور آنلاین (گوینده: $selectedVoice)...")
        val normalized = NormalizeFa.normalizeForModel(text)
        val lines = text.trim().split(Regex("\\n+")).map { it.trim() }.filter { it.isNotEmpty() }

        val endpoint: String
        val payload = JSONObject()
        if (multiSpeaker && lines.size > 1) {
            endpoint = "$base/api/persian/render-full-chapter"
            val chunksArr = JSONArray()
            lines.forEach { chunksArr.put(it) }
            payload.put("chunks", chunksArr)
            payload.put("voice", selectedVoice)
            payload.put("secondaryVoice", secondaryVoice)
            payload.put("style", selectedStyle)
            payload.put("multiSpeaker", true)
        } else {
            endpoint = "$base/api/persian/tts"
            payload.put("text", text.trim())
            payload.put("voice", selectedVoice)
            payload.put("style", selectedStyle)
            payload.put("multiSpeaker", false)
        }

        var code = -1
        var respText = ""
        var lastErr: Exception? = null
        for (attempt in 1..3) {
            try {
                val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 25000
                    readTimeout = 120000
                    instanceFollowRedirects = false
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }
                conn.outputStream.use { os ->
                    os.write(payload.toString().toByteArray(Charsets.UTF_8))
                }
                code = conn.responseCode
                respText = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText() ?: ""
                conn.disconnect()
                if (code in 200..299 || code in listOf(400, 401, 403, 404)) break
                if (attempt < 3) Thread.sleep(1500L * attempt)
            } catch (e: Exception) {
                lastErr = e
                if (attempt < 3) Thread.sleep(1500L * attempt) else throw e
            }
        }
        if (code == -1 && lastErr != null) throw lastErr

        if (code !in 200..299) {
            if (code in 300..399 || code == 401 || code == 403 || code == 404) {
                throw IllegalStateException(
                    "سرور آنلاین پاسخ کد $code داد. لطفاً آدرس سرور پابلیش‌شده (Shared App URL) را وارد کنید یا داخل تب «استودیو آنلاین (WebView)» وارد شوید."
                )
            }
            throw IllegalStateException("خطای سرور ($code): $respText")
        }

        onStatus?.invoke("دریافت فایل WAV ۲۴ کیلوهرتز و ذخیره روی گوشی...")
        val json = JSONObject(respText)
        val dataUrl = json.optString("audioDataUrl", "")
        require(dataUrl.contains("base64,")) { "پاسخ صوتی معتبر از سرور دریافت نشد." }

        val b64 = dataUrl.substringAfter("base64,")
        val wavBytes = Base64.decode(b64, Base64.DEFAULT)
        outputWav.parentFile?.mkdirs()
        FileOutputStream(outputWav).use { it.write(wavBytes) }

        val elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0
        val pcmBytes = (wavBytes.size - 44).coerceAtLeast(0)
        val audioSec = pcmBytes.toDouble() / (24000.0 * 2.0)
        val frames = (pcmBytes / (1920 * 2)).coerceAtLeast(1)
        val rtf = if (audioSec > 0.0) elapsedSec / audioSec else 0.0
        val (nativeAfter, javaUsed) = getMemorySnapshotMb()

        return SynthesisResult(
            wavFile = outputWav,
            normalizedText = normalized,
            phonemesWithEzafe = "Online Voice: $selectedVoice | Style: $selectedStyle | MultiSpeaker: $multiSpeaker",
            chunksRendered = lines.ifEmpty { listOf(text.trim()) },
            totalFrames = frames,
            sampleRate = 24000,
            audioDurationSec = audioSec,
            synthesisTimeSec = elapsedSec,
            rtf = rtf,
            memoryReport = MemoryReport(
                nativeHeapBeforeMb = nativeBefore,
                nativeHeapAfterMb = nativeAfter,
                nativeHeapDeltaMb = nativeAfter - nativeBefore,
                javaHeapUsedMb = javaUsed
            )
        )
    }

    override fun getMemorySnapshotMb(): Pair<Double, Double> {
        val nativeMb = Debug.getNativeHeapAllocatedSize().toDouble() / (1024.0 * 1024.0)
        val rt = Runtime.getRuntime()
        val javaMb = (rt.totalMemory() - rt.freeMemory()).toDouble() / (1024.0 * 1024.0)
        return Pair(nativeMb, javaMb)
    }

    override fun release() {
        serverReady = false
    }
}
