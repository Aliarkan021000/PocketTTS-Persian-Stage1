package ir.pockettts.farsi.studio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Random
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.math.sin

data class StudioChapter(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val text: String,
    val wavPath: String? = null,
    val durationSec: Double = 0.0,
    val status: String = "idle" // "idle" | "rendering" | "done" | "error"
)

data class PlayerTrackItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val filePathOrUri: String,
    val isContentUri: Boolean = false,
    val durationMs: Long = 0L
)

data class AudiobookBookmark(
    val id: String = UUID.randomUUID().toString(),
    val bookId: String = "",
    val trackId: String,
    val trackTitle: String,
    val positionMs: Long,
    val note: String
)

enum class AmbientPreset(val id: String, val labelFa: String) {
    NONE("none", "بدون صدا"),
    RAIN("rain", "باران ملایم"),
    WARM_DRONE("warm", "آوای آرام شب")
}

class AmbientSoundPlayer {
    @Volatile
    private var running = false
    @Volatile
    private var currentVolume = 0.18f
    @Volatile
    private var activePreset = AmbientPreset.NONE
    private var workerThread: Thread? = null

    fun setVolume(vol: Float) {
        currentVolume = vol.coerceIn(0f, 0.5f)
    }

    fun start(preset: AmbientPreset, volume: Float) {
        stop()
        if (preset == AmbientPreset.NONE) return
        activePreset = preset
        currentVolume = volume.coerceIn(0f, 0.5f)
        running = true

        workerThread = thread(isDaemon = true, name = "AmbientSoundThread") {
            val sr = 24000
            val minBuf = AudioTrack.getMinBufferSize(
                sr,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)

            var track: AudioTrack? = null
            try {
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sr)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                track.play()
                val buf = ShortArray(1024)
                val rng = Random(42L)
                var lp = 0f
                var phase1 = 0.0
                var phase2 = 0.0

                while (running) {
                    val vol = currentVolume
                    if (activePreset == AmbientPreset.RAIN) {
                        for (i in buf.indices) {
                            val white = rng.nextFloat() * 2f - 1f
                            lp = lp * 0.94f + white * 0.06f
                            val sample = (lp * 2.2f * vol).coerceIn(-0.95f, 0.95f)
                            buf[i] = (sample * 32767f).toInt().toShort()
                        }
                    } else {
                        for (i in buf.indices) {
                            phase1 += 2.0 * Math.PI * 110.0 / sr
                            phase2 += 2.0 * Math.PI * 164.81 / sr
                            if (phase1 > 2.0 * Math.PI) phase1 -= 2.0 * Math.PI
                            if (phase2 > 2.0 * Math.PI) phase2 -= 2.0 * Math.PI
                            val wave = (sin(phase1) * 0.6 + sin(phase2) * 0.4).toFloat()
                            val sample = (wave * vol * 0.55f).coerceIn(-0.95f, 0.95f)
                            buf[i] = (sample * 32767f).toInt().toShort()
                        }
                    }
                    if (!running) break
                    track.write(buf, 0, buf.size)
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    track?.stop()
                    track?.release()
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun stop() {
        running = false
        try {
            workerThread?.join(200)
        } catch (_: Throwable) {
        }
        workerThread = null
    }
}

object StudioPersistence {
    private const val PREF_NAME = "avavazeh_android_studio_v1"
    private const val KEY_STUDIO = "studio_json"
    private const val KEY_BOOKMARKS = "bookmarks_json"
    private const val KEY_RESUME_ID = "resume_track_id"
    private const val KEY_RESUME_POS = "resume_pos_ms"

    fun saveStudio(
        context: Context,
        bookId: String,
        bookTitle: String,
        author: String,
        gapMs: Int,
        fullBookWavPath: String?,
        chapters: List<StudioChapter>
    ) {
        val obj = JSONObject().apply {
            put("bookId", bookId)
            put("bookTitle", bookTitle)
            put("author", author)
            put("gapMs", gapMs)
            put("fullBookWavPath", fullBookWavPath ?: "")
            val arr = JSONArray()
            chapters.forEach { ch ->
                arr.put(JSONObject().apply {
                    put("id", ch.id)
                    put("title", ch.title)
                    put("text", ch.text)
                    put("wavPath", ch.wavPath ?: "")
                    put("durationSec", ch.durationSec)
                    put("status", if (ch.status == "rendering") "idle" else ch.status)
                })
            }
            put("chapters", arr)
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_STUDIO, obj.toString())
            .apply()
    }

    data class LoadedStudioState(
        val bookId: String,
        val bookTitle: String,
        val author: String,
        val gapMs: Int,
        val fullBookWavPath: String?,
        val chapters: List<StudioChapter>
    )

    fun loadStudio(context: Context): LoadedStudioState? {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_STUDIO, null) ?: return null
        return try {
            val obj = JSONObject(raw)
            val arr = obj.optJSONArray("chapters") ?: JSONArray()
            val list = ArrayList<StudioChapter>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                val wp = item.optString("wavPath", "").takeIf { it.isNotBlank() && File(it).exists() }
                list.add(
                    StudioChapter(
                        id = item.optString("id", UUID.randomUUID().toString()),
                        title = item.optString("title", "فصل ${i + 1}"),
                        text = item.optString("text", ""),
                        wavPath = wp,
                        durationSec = item.optDouble("durationSec", 0.0),
                        status = if (wp != null) "done" else "idle"
                    )
                )
            }
            val fullPath = obj.optString("fullBookWavPath", "").takeIf { it.isNotBlank() && File(it).exists() }
            LoadedStudioState(
                bookId = obj.optString("bookId", "").ifBlank { UUID.randomUUID().toString() },
                bookTitle = obj.optString("bookTitle", "کتاب صوتی فارسی من"),
                author = obj.optString("author", "راوی هوشمند"),
                gapMs = obj.optInt("gapMs", 800),
                fullBookWavPath = fullPath,
                chapters = list
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun clearStudio(context: Context, oldBookId: String) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit().remove(KEY_STUDIO).apply()
        if (oldBookId.isNotBlank()) {
            val remaining = loadBookmarks(context).filterNot { it.bookId == oldBookId }
            saveBookmarks(context, remaining)
        }
    }

    fun saveBookmarks(context: Context, list: List<AudiobookBookmark>) {
        val arr = JSONArray()
        list.forEach { b ->
            arr.put(JSONObject().apply {
                put("id", b.id)
                put("bookId", b.bookId)
                put("trackId", b.trackId)
                put("trackTitle", b.trackTitle)
                put("positionMs", b.positionMs)
                put("note", b.note)
            })
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_BOOKMARKS, arr.toString())
            .apply()
    }

    fun saveBookmarksForBook(context: Context, bookId: String, bookBookmarks: List<AudiobookBookmark>) {
        val others = if (bookId.isBlank()) {
            emptyList()
        } else {
            loadBookmarks(context).filter { it.bookId != bookId && it.bookId.isNotBlank() }
        }
        saveBookmarks(context, bookBookmarks + others)
    }

    fun loadBookmarks(context: Context): List<AudiobookBookmark> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_BOOKMARKS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                AudiobookBookmark(
                    id = o.optString("id", UUID.randomUUID().toString()),
                    bookId = o.optString("bookId", ""),
                    trackId = o.optString("trackId", ""),
                    trackTitle = o.optString("trackTitle", ""),
                    positionMs = o.optLong("positionMs", 0L),
                    note = o.optString("note", "")
                )
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun saveResumeState(context: Context, trackId: String, positionMs: Long) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RESUME_ID, trackId)
            .putLong(KEY_RESUME_POS, positionMs)
            .apply()
    }

    fun loadResumeState(context: Context): Pair<String?, Long> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return Pair(prefs.getString(KEY_RESUME_ID, null), prefs.getLong(KEY_RESUME_POS, 0L))
    }
}
