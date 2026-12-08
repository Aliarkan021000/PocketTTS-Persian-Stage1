package ir.pockettts.farsi.studio

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.zip.Inflater
import java.util.zip.ZipInputStream
import kotlin.math.max
import kotlin.math.min

data class ParsedBookChapter(
    val title: String,
    val content: String
)

data class ParsedBookResult(
    val title: String,
    val author: String,
    val formatLabel: String,
    val chapters: List<ParsedBookChapter>,
    val note: String = ""
)

object BookFileParser {

    fun getDisplayName(context: Context, uri: Uri): String {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = c.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "book.txt"
    }

    fun parseFromUri(context: Context, uri: Uri): ParsedBookResult {
        val filename = getDisplayName(context, uri)
        val ext = filename.substringAfterLast('.', "").lowercase()
        val baseTitle = filename.substringBeforeLast('.').ifBlank { "کتاب واردشده" }

        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalStateException("امکان باز کردن فایل وجود ندارد.")

        return when (ext) {
            "epub" -> parseEpub(bytes, baseTitle)
            "docx" -> parseDocx(bytes, baseTitle)
            "html", "htm", "xhtml" -> {
                val raw = decodeBytesBestCharset(bytes)
                val clean = stripHtml(raw)
                val chs = ChapterSplitter.splitIntoChapters(clean, baseTitle)
                ParsedBookResult(baseTitle, "نویسنده نامشخص", "HTML", chs)
            }
            "srt", "vtt" -> {
                val raw = decodeBytesBestCharset(bytes)
                val clean = parseSubtitleText(raw)
                val chs = ChapterSplitter.splitIntoChapters(clean, baseTitle)
                ParsedBookResult(baseTitle, "زیرنویس / اسکریپت", ext.uppercase(), chs)
            }
            "rtf" -> {
                val clean = parseRtf(bytes)
                val chs = ChapterSplitter.splitIntoChapters(clean, baseTitle)
                ParsedBookResult(baseTitle, "نویسنده نامشخص", "RTF", chs)
            }
            "pdf" -> parsePdfText(bytes, baseTitle)
            else -> {
                val raw = decodeBytesBestCharset(bytes)
                val clean = raw.replace("\r\n", "\n").replace("\r", "\n").trim()
                val chs = ChapterSplitter.splitIntoChapters(clean, baseTitle)
                ParsedBookResult(baseTitle, "نویسنده نامشخص", ext.uppercase().ifBlank { "TXT" }, chs)
            }
        }
    }

    fun decodeBytesBestCharset(bytes: ByteArray): String {
        if (bytes.size >= 2) {
            if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
                return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            }
            if (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
                return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            }
        }
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        val utf8 = String(bytes, Charsets.UTF_8)
        val replacementCount = utf8.count { it == '\uFFFD' }
        if (replacementCount == 0 || replacementCount * 20 < utf8.length) {
            return utf8
        }
        return try {
            String(bytes, Charset.forName("windows-1256"))
        } catch (_: Throwable) {
            utf8
        }
    }

    private fun parseSubtitleText(raw: String): String {
        val lines = raw.replace("\r\n", "\n").split("\n")
        val kept = ArrayList<String>(lines.size)
        val tsRegex = Regex("^\\d{2}:\\d{2}[:.,].*-->.*$")
        val numRegex = Regex("^\\d+$")
        for (line in lines) {
            val t = line.trim()
            if (t.isEmpty() || t.equals("WEBVTT", ignoreCase = true) || numRegex.matches(t) || tsRegex.matches(t)) {
                continue
            }
            kept.add(t.replace(Regex("<[^>]+>"), ""))
        }
        return kept.joinToString("\n")
    }

    fun stripHtml(html: String): String {
        var text = html
            .replace(Regex("(?is)<script[^>]*>.*?</script>"), " ")
            .replace(Regex("(?is)<style[^>]*>.*?</style>"), " ")
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</(p|div|h1|h2|h3|h4|h5|h6|li|tr|blockquote)>"), "\n\n")
            .replace(Regex("<[^>]+>"), " ")

        text = text
            .replace("&nbsp;", " ")
            .replace("&zwnj;", "\u200c")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&laquo;", "«")
            .replace("&raquo;", "»")

        text = Regex("&#(\\d+);").replace(text) { m ->
            val code = m.groupValues[1].toIntOrNull()
            if (code != null && code in 1..0xFFFF) code.toChar().toString() else ""
        }
        return text
            .replace(Regex("[ \t]+"), " ")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    private fun parseDocx(bytes: ByteArray, baseTitle: String): ParsedBookResult {
        var documentXml: ByteArray? = null
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name.equals("word/document.xml", ignoreCase = true)) {
                    documentXml = zis.readBytes()
                    break
                }
                entry = zis.nextEntry
            }
        }
        val xmlBytes = documentXml ?: throw IllegalStateException("فایل word/document.xml در DOCX یافت نشد.")
        val sb = StringBuilder()
        val factory = XmlPullParserFactory.newInstance()
        val parser = factory.newPullParser()
        parser.setInput(InputStreamReader(ByteArrayInputStream(xmlBytes), Charsets.UTF_8))
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                val name = parser.name
                if (name == "w:t" || name == "t") {
                    sb.append(parser.nextText())
                } else if (name == "w:tab" || name == "tab") {
                    sb.append(" ")
                } else if (name == "w:br" || name == "br") {
                    sb.append("\n")
                }
            } else if (event == XmlPullParser.END_TAG) {
                if (parser.name == "w:p" || parser.name == "p") {
                    sb.append("\n\n")
                }
            }
            event = parser.next()
        }
        val clean = sb.toString().replace(Regex("\n{3,}"), "\n\n").trim()
        val chapters = ChapterSplitter.splitIntoChapters(clean, baseTitle)
        return ParsedBookResult(baseTitle, "سند Word", "DOCX", chapters)
    }

    private fun parseEpub(bytes: ByteArray, baseTitle: String): ParsedBookResult {
        val entries = HashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    entries[entry.name] = zis.readBytes()
                }
                entry = zis.nextEntry
            }
        }

        val containerXml = entries["META-INF/container.xml"]?.toString(Charsets.UTF_8) ?: ""
        val opfPathMatch = Regex("""full-path\s*=\s*["']([^"']+)["']""").find(containerXml)
        val opfPath = opfPathMatch?.groupValues?.get(1)
            ?: entries.keys.firstOrNull { it.endsWith(".opf", ignoreCase = true) }
            ?: ""
        val opfDir = if ('/' in opfPath) opfPath.substringBeforeLast('/') + "/" else ""
        val opfXml = entries[opfPath]?.toString(Charsets.UTF_8) ?: ""

        val titleMatch = Regex("""<dc:title[^>]*>(.*?)</dc:title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(opfXml)
        val authorMatch = Regex("""<dc:creator[^>]*>(.*?)</dc:creator>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(opfXml)
        val bookTitle = stripHtml(titleMatch?.groupValues?.get(1) ?: "").ifBlank { baseTitle }
        val bookAuthor = stripHtml(authorMatch?.groupValues?.get(1) ?: "").ifBlank { "نویسنده EPUB" }

        val manifest = HashMap<String, String>()
        Regex("""<item\s+[^>]*>""", RegexOption.IGNORE_CASE).findAll(opfXml).forEach { m ->
            val tag = m.value
            val id = Regex("""id\s*=\s*["']([^"']+)["']""").find(tag)?.groupValues?.get(1)
            val href = Regex("""href\s*=\s*["']([^"']+)["']""").find(tag)?.groupValues?.get(1)
            if (id != null && href != null) manifest[id] = href
        }

        val spinePaths = ArrayList<String>()
        Regex("""<itemref\s+[^>]*idref\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE).findAll(opfXml).forEach { m ->
            val href = manifest[m.groupValues[1]]?.substringBefore('#')
            if (href != null) {
                val full = (opfDir + href).replace("//", "/")
                if (entries.containsKey(full)) spinePaths.add(full)
                else if (entries.containsKey(href)) spinePaths.add(href)
            }
        }

        if (spinePaths.isEmpty()) {
            spinePaths.addAll(
                entries.keys.filter {
                    val low = it.lowercase()
                    low.endsWith(".html") || low.endsWith(".xhtml") || low.endsWith(".htm")
                }.sorted()
            )
        }

        val chapters = ArrayList<ParsedBookChapter>()
        spinePaths.forEachIndexed { idx, path ->
            val rawHtml = entries[path]?.let { decodeBytesBestCharset(it) } ?: return@forEachIndexed
            val hTitle = Regex("""<(?:title|h1|h2)[^>]*>(.*?)</(?:title|h1|h2)>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                .find(rawHtml)?.groupValues?.get(1)?.let { stripHtml(it) }?.trim()
            val bodyText = stripHtml(
                Regex("""(?is)<body[^>]*>(.*?)</body>""").find(rawHtml)?.groupValues?.get(1) ?: rawHtml
            )
            if (bodyText.length >= 20) {
                val chTitle = if (!hTitle.isNullOrBlank() && hTitle.length <= 70) hTitle else "بخش ${idx + 1}"
                chapters.add(ParsedBookChapter(chTitle, bodyText))
            }
        }

        if (chapters.isEmpty()) {
            throw IllegalStateException("متن قابل خواندن در فایل EPUB پیدا نشد.")
        }
        return ParsedBookResult(bookTitle, bookAuthor, "EPUB", chapters)
    }

    private fun parseRtf(bytes: ByteArray): String {
        val raw = String(bytes, Charsets.ISO_8859_1)
        val sb = StringBuilder()
        val hexBuf = ByteArrayOutputStream()
        val win1256 = try { Charset.forName("windows-1256") } catch (_: Throwable) { Charsets.UTF_8 }

        fun flushHex() {
            if (hexBuf.size() > 0) {
                sb.append(String(hexBuf.toByteArray(), win1256))
                hexBuf.reset()
            }
        }

        var i = 0
        var depth = 0
        var skipDepth = -1
        while (i < raw.length) {
            val ch = raw[i]
            when (ch) {
                '{' -> {
                    flushHex()
                    depth++
                    val peek = raw.substring(i + 1, min(raw.length, i + 18))
                    if (skipDepth < 0 && (
                            peek.startsWith("\\fonttbl") ||
                            peek.startsWith("\\colortbl") ||
                            peek.startsWith("\\stylesheet") ||
                            peek.startsWith("\\info") ||
                            peek.startsWith("\\*")
                        )
                    ) {
                        skipDepth = depth
                    }
                    i++
                }
                '}' -> {
                    flushHex()
                    if (depth == skipDepth) skipDepth = -1
                    depth = max(0, depth - 1)
                    i++
                }
                '\\' -> {
                    if (i + 1 >= raw.length) break
                    val next = raw[i + 1]
                    if (next == '\'' && i + 3 < raw.length) {
                        val hexVal = raw.substring(i + 2, i + 4).toIntOrNull(16)
                        if (hexVal != null && skipDepth < 0) hexBuf.write(hexVal)
                        i += 4
                    } else if (next == '\\' || next == '{' || next == '}') {
                        flushHex()
                        if (skipDepth < 0) sb.append(next)
                        i += 2
                    } else if (next == 'u' && i + 2 < raw.length && (raw[i + 2].isDigit() || raw[i + 2] == '-')) {
                        flushHex()
                        var j = i + 2
                        if (raw[j] == '-') j++
                        while (j < raw.length && raw[j].isDigit()) j++
                        val codeSigned = raw.substring(i + 2, j).toIntOrNull() ?: 0
                        val code = if (codeSigned < 0) codeSigned + 65536 else codeSigned
                        if (skipDepth < 0 && code > 0) sb.append(code.toChar())
                        if (j < raw.length && raw[j] == ' ') j++
                        if (j < raw.length && raw[j] == '?') j++
                        i = j
                    } else {
                        flushHex()
                        var j = i + 1
                        while (j < raw.length && raw[j].isLetter()) j++
                        val ctrl = raw.substring(i + 1, j)
                        while (j < raw.length && (raw[j].isDigit() || raw[j] == '-')) j++
                        if (j < raw.length && raw[j] == ' ') j++
                        if (skipDepth < 0 && (ctrl == "par" || ctrl == "line")) {
                            sb.append("\n")
                        }
                        i = j
                    }
                }
                '\r', '\n' -> i++
                else -> {
                    flushHex()
                    if (skipDepth < 0) sb.append(ch)
                    i++
                }
            }
        }
        flushHex()
        return sb.toString().replace(Regex("\n{3,}"), "\n\n").trim()
    }

    private fun parsePdfText(bytes: ByteArray, baseTitle: String): ParsedBookResult {
        val extracted = StringBuilder()
        val rawLatin = String(bytes, Charsets.ISO_8859_1)

        fun collectFromStream(content: String) {
            // Decode UTF-16BE hex strings <FEFF...> commonly used in Unicode PDFs
            Regex("""<([0-9A-Fa-f]{4,})>""").findAll(content).forEach { m ->
                val hex = m.groupValues[1]
                if (hex.startsWith("FEFF", ignoreCase = true) && hex.length % 4 == 0) {
                    val uSb = StringBuilder()
                    var k = 4
                    while (k + 4 <= hex.length) {
                        val cp = hex.substring(k, k + 4).toIntOrNull(16) ?: 0
                        if (cp >= 32 || cp == 10) uSb.append(cp.toChar())
                        k += 4
                    }
                    val t = uSb.toString().trim()
                    if (t.isNotEmpty()) extracted.append(t).append(' ')
                }
            }
            // Also scan Tj/TJ literal strings
            Regex("""\(([^()\\]{2,})\)\s*Tj""").findAll(content).forEach { m ->
                val s = m.groupValues[1]
                if (s.any { it.code > 0x0600 || it.isLetterOrDigit() }) {
                    extracted.append(s).append(' ')
                }
            }
        }

        collectFromStream(rawLatin)

        // Decompress FlateDecode streams inside PDF using java.util.zip.Inflater
        var searchFrom = 0
        while (searchFrom < rawLatin.length) {
            val sIdx = rawLatin.indexOf("stream", searchFrom)
            if (sIdx < 0) break
            var dataStart = sIdx + 6
            if (dataStart < rawLatin.length && rawLatin[dataStart] == '\r') dataStart++
            if (dataStart < rawLatin.length && rawLatin[dataStart] == '\n') dataStart++
            val eIdx = rawLatin.indexOf("endstream", dataStart)
            if (eIdx < 0) break
            if (eIdx > dataStart && eIdx - dataStart < 2_500_000) {
                try {
                    val inf = Inflater()
                    inf.setInput(bytes, dataStart, eIdx - dataStart)
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(4096)
                    var loops = 0
                    while (!inf.finished() && loops < 400) {
                        val n = inf.inflate(buf)
                        if (n == 0) {
                            if (inf.needsInput() || inf.needsDictionary()) break
                        } else {
                            out.write(buf, 0, n)
                        }
                        loops++
                    }
                    inf.end()
                    if (out.size() > 0) {
                        collectFromStream(String(out.toByteArray(), Charsets.ISO_8859_1))
                    }
                } catch (_: Throwable) {
                }
            }
            searchFrom = eIdx + 9
        }

        val clean = extracted.toString().replace(Regex("\\s+"), " ").trim()
        val hasReadableText = clean.length >= 25
        val finalContent = if (hasReadableText) {
            clean
        } else {
            "نکته: این فایل PDF دارای فونت رمزگذاری‌شده است. برای استخراج ۱۰۰٪ دقیق تمام PDFهای فارسی، وارد تب «استودیو وب» شوید و فایل PDF را آنجا ایمپورت کنید (پشتیبانی کامل pdf.js)، یا فایل را با فرمت EPUB / DOCX / TXT وارد نمایید."
        }
        val chapters = ChapterSplitter.splitIntoChapters(finalContent, baseTitle)
        return ParsedBookResult(
            title = baseTitle,
            author = "سند PDF",
            formatLabel = "PDF",
            chapters = chapters,
            note = if (hasReadableText) "" else "برای PDFهای فونت‌خاص، از تب «استودیو وب» استفاده کنید."
        )
    }
}

object ChapterSplitter {
    private val HEADING_REGEX = Regex(
        """^(?:فصل\s+\S.*|بخش\s+\S.*|گفتار\s+\S.*|باب\s+\S.*|دفتر\s+\S.*|Chapter\s+\d+.*|Part\s+\d+.*|#{1,3}\s+.+)$""",
        RegexOption.IGNORE_CASE
    )

    fun splitIntoChapters(rawText: String, fallbackTitle: String = "فصل اول", maxChars: Int = 4500): List<ParsedBookChapter> {
        val text = rawText.replace("\r\n", "\n").replace("\r", "\n").trim()
        if (text.isEmpty()) return listOf(ParsedBookChapter(fallbackTitle, ""))

        val lines = text.split("\n")
        val rawSections = ArrayList<Pair<String, StringBuilder>>()
        var currentTitle = ""
        var currentBuf = StringBuilder()

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && trimmed.length <= 75 && HEADING_REGEX.matches(trimmed)) {
                if (currentBuf.toString().trim().length >= 15) {
                    rawSections.add((currentTitle.ifBlank { "$fallbackTitle (${rawSections.size + 1})" }) to currentBuf)
                }
                currentTitle = trimmed.removePrefix("#").trim()
                currentBuf = StringBuilder()
            } else {
                if (currentBuf.isNotEmpty()) currentBuf.append("\n")
                currentBuf.append(line)
            }
        }
        if (currentBuf.toString().trim().isNotEmpty() || rawSections.isEmpty()) {
            val t = currentTitle.ifBlank {
                if (rawSections.isEmpty()) "فصل اول" else "فصل ${rawSections.size + 1}"
            }
            rawSections.add(t to currentBuf)
        }

        val finalChapters = ArrayList<ParsedBookChapter>()
        for ((secTitle, secBuf) in rawSections) {
            val secText = secBuf.toString().trim()
            if (secText.length <= maxChars) {
                finalChapters.add(ParsedBookChapter(secTitle, secText))
            } else {
                val parts = splitTextIntoBatches(secText, maxChars)
                parts.forEachIndexed { idx, part ->
                    val label = if (parts.size == 1) secTitle else "$secTitle (بخش ${idx + 1})"
                    finalChapters.add(ParsedBookChapter(label, part))
                }
            }
        }
        return finalChapters.ifEmpty { listOf(ParsedBookChapter("فصل اول", text)) }
    }

    fun splitTextIntoBatches(text: String, maxChars: Int = 1800): List<String> {
        val clean = text.trim()
        if (clean.length <= maxChars) return listOf(clean)

        val sentences = clean.split(Regex("(?<=[.!؟؛\\n])\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val batches = ArrayList<String>()
        var cur = StringBuilder()
        for (sent in sentences) {
            if (cur.isNotEmpty() && cur.length + 1 + sent.length > maxChars) {
                batches.add(cur.toString().trim())
                cur = StringBuilder(sent)
            } else {
                if (cur.isNotEmpty()) cur.append(' ')
                cur.append(sent)
            }
        }
        if (cur.isNotEmpty()) batches.add(cur.toString().trim())
        return batches.ifEmpty { listOf(clean) }
    }
}

object WavStitcher {

    private data class ParsedWav(
        val sampleRate: Int,
        val channels: Int,
        val pcm16Bytes: ByteArray
    )

    private fun readWavPcm(file: File): ParsedWav {
        val bytes = file.readBytes()
        require(bytes.size >= 44) { "فایل WAV نامعتبر است: ${file.name}" }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var sampleRate = 24000
        var channels = 1
        var dataOffset = 44
        var dataSize = bytes.size - 44

        var pos = 12
        while (pos + 8 <= bytes.size) {
            val chunkId = String(bytes, pos, 4, Charsets.US_ASCII)
            val chunkLen = buf.getInt(pos + 4)
            if (chunkId == "fmt " && pos + 24 <= bytes.size) {
                channels = buf.getShort(pos + 10).toInt()
                sampleRate = buf.getInt(pos + 12)
            } else if (chunkId == "data") {
                dataOffset = pos + 8
                dataSize = min(chunkLen, bytes.size - dataOffset).coerceAtLeast(0)
                break
            }
            val next = pos + 8 + chunkLen + (chunkLen % 2)
            if (next <= pos) break
            pos = next
        }
        val pcm = ByteArray(dataSize)
        System.arraycopy(bytes, dataOffset, pcm, 0, dataSize)
        return ParsedWav(sampleRate, channels, pcm)
    }

    private fun normalizePcm16(pcm: ByteArray): ByteArray {
        val sampleCount = pcm.size / 2
        if (sampleCount < 200) return pcm
        val buf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        var sumSq = 0.0
        var active = 0
        var peak = 0
        for (i in 0 until sampleCount) {
            val v = buf.getShort(i * 2).toInt()
            val a = kotlin.math.abs(v)
            if (a > peak) peak = a
            if (a > 320) {
                val f = v / 32768.0
                sumSq += f * f
                active++
            }
        }
        if (active < 100 || peak < 300) return pcm
        val rms = kotlin.math.sqrt(sumSq / active)
        if (rms < 1e-4) return pcm
        val targetRms = 0.14
        var gain = (targetRms / rms).coerceIn(0.65, 2.2)
        if (peak * gain > 31200.0) {
            gain = 31200.0 / peak.toDouble()
        }
        if (kotlin.math.abs(gain - 1.0) < 0.04) return pcm
        val out = ByteArray(pcm.size)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            val scaled = (buf.getShort(i * 2).toDouble() * gain).toInt().coerceIn(-32767, 32767)
            outBuf.putShort(i * 2, scaled.toShort())
        }
        return out
    }

    fun concatenateWavFiles(
        inputs: List<File>,
        outputFile: File,
        gapMs: Int = 700
    ): Double {
        val valid = inputs.filter { it.exists() && it.length() > 44 }
        require(valid.isNotEmpty()) { "فایل صوتی معتبری برای اتصال یافت نشد." }

        val parsed = valid.map { readWavPcm(it) }
        val sampleRate = parsed.first().sampleRate
        val channels = parsed.first().channels.coerceAtLeast(1)
        val bytesPerSample = 2 * channels
        val gapBytes = ((sampleRate.toLong() * gapMs.toLong()) / 1000L).toInt() * bytesPerSample

        val totalDataBytes = parsed.sumOf { it.pcm16Bytes.size } + max(0, parsed.size - 1) * gapBytes
        outputFile.parentFile?.mkdirs()

        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
        hdr.putInt(36 + totalDataBytes)
        hdr.put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        hdr.putInt(16)
        hdr.putShort(1)
        hdr.putShort(channels.toShort())
        hdr.putInt(sampleRate)
        hdr.putInt(sampleRate * bytesPerSample)
        hdr.putShort(bytesPerSample.toShort())
        hdr.putShort(16)
        hdr.put("data".toByteArray(Charsets.US_ASCII))
        hdr.putInt(totalDataBytes)

        val silence = if (gapBytes > 0) ByteArray(gapBytes) else ByteArray(0)
        FileOutputStream(outputFile).use { fos ->
            fos.write(hdr.array())
            parsed.forEachIndexed { idx, w ->
                fos.write(normalizePcm16(w.pcm16Bytes))
                if (idx < parsed.lastIndex && silence.isNotEmpty()) {
                    fos.write(silence)
                }
            }
        }
        return totalDataBytes.toDouble() / (sampleRate.toDouble() * bytesPerSample.toDouble())
    }

    fun saveToPublicDownloads(
        context: Context,
        sourceFile: File,
        displayName: String,
        mimeType: String = "audio/wav"
    ): String {
        val safeName = displayName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "audiobook.wav" }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/PocketTTS")
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("خطا در ایجاد فایل در پوشه Downloads")
            resolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { inp -> inp.copyTo(out) }
            }
            return "Download/PocketTTS/$safeName"
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "PocketTTS")
            dir.mkdirs()
            val target = File(dir, safeName)
            sourceFile.copyTo(target, overwrite = true)
            return target.absolutePath
        }
    }
}
