// SPDX-License-Identifier: GPL-3.0-only

package io.github.kalgeo.quietpdf

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.Os
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.Inflater

/**
 * Gives PDFs the fonts they ask for but do not contain.
 *
 * A PDF may name a font (say Arial) without including it, trusting the reader to have it.
 * Android's renderer then draws the text with its own built-in font, which only has the basic
 * Latin letters: Greek, Cyrillic and letters such as ł or ș come out as empty space. Greek
 * public-service certificates (gov.gr, ΑΜΚΑ) are made this way.
 *
 * For such a PDF a copy is written, in the app's private cache, with a font included where one
 * is missing: a sans-serif font with the widths of Arial and Helvetica, or a serif one with
 * those of Times (subsets of the Liberation fonts, see tools/make_fonts.py). The copy is an
 * incremental update: the original bytes, unchanged, followed by the added objects. The user's
 * file itself is never changed.
 *
 * Only what can be done safely is attempted: unencrypted files up to [MAX_BYTES], whose fonts
 * name their characters (an /Encoding with /Differences, the way that tells which letters they
 * are). Anything else opens exactly as before.
 */
object FontFix {
    private const val MAX_BYTES = 8L * 1024 * 1024

    private enum class Style(val asset: String) {
        Sans("fonts/sans.ttf"), SansBold("fonts/sans-bold.ttf"),
        Serif("fonts/serif.ttf"), SerifBold("fonts/serif-bold.ttf"),
    }

    private class Names(val basic: Set<String>, val extra: Set<String>, val ranges: List<IntRange>)

    @Volatile private var names: Names? = null

    private fun names(context: Context): Names = names ?: run {
        fun lines(asset: String) = context.assets.open(asset).bufferedReader().readLines().filter { it.isNotBlank() }
        Names(
            basic = lines("fonts/names-basic.txt").toHashSet(),
            extra = lines("fonts/names-extra.txt").toHashSet(),
            ranges = lines("fonts/covered.txt").map { line ->
                val (a, b) = line.split('-').map { it.toInt(16) }
                a..b
            },
        ).also { names = it }
    }

    /**
     * Writes a copy of the PDF in [pfd], with the fonts it lacks, to [out]. Returns false, and
     * writes nothing, when the PDF needs no fonts or cannot be fixed this way. Reads at explicit
     * offsets, leaving the descriptor's position untouched.
     */
    fun fix(context: Context, pfd: ParcelFileDescriptor, out: File): Boolean = try {
        val bytes = read(pfd)
        bytes != null && fix(context, bytes, out)
    } catch (e: Exception) {
        out.delete()
        false
    }

    private fun read(pfd: ParcelFileDescriptor): ByteArray? {
        val size = pfd.statSize
        if (size <= 0 || size > MAX_BYTES) return null
        val bytes = ByteArray(size.toInt())
        var filled = 0
        while (filled < bytes.size) {
            val n = Os.pread(pfd.fileDescriptor, bytes, filled, bytes.size - filled, filled.toLong())
            if (n <= 0) return null
            filled += n
        }
        return bytes
    }

    private fun fix(context: Context, bytes: ByteArray, out: File): Boolean {
        // Cheap test first: fonts that name their characters say so with /Differences, either
        // in plain text or inside a compressed object stream.
        if (indexOf(bytes, "/Differences".toByteArray()) < 0 && indexOf(bytes, "/ObjStm".toByteArray()) < 0) return false
        val pdf = Pdf(String(bytes, Charsets.ISO_8859_1))
        val trailer = pdf.trailer() ?: return false
        if ("/Encrypt" in trailer) return false
        val names = names(context)

        val update = Update(pdf, trailer)
        for ((num, obj) in pdf.objects) {
            val dict = obj.body
            // A plain search first: tens of thousands of objects are common, and regular
            // expressions are slow on Android.
            if ("/Differences" !in dict && "/Encoding" !in dict) continue
            if (!FONT.containsMatchIn(dict) || !SIMPLE_FONT.containsMatchIn(dict)) continue
            val differences = pdf.differences(dict) ?: continue
            if (differences.none { it !in names.basic && covers(names, it) }) continue

            val descriptorRef = DESCRIPTOR.find(dict)?.groupValues?.get(1)?.toInt()
            val descriptor = descriptorRef?.let { pdf.objects[it] }
            if (descriptor != null && FONT_FILE.containsMatchIn(descriptor.body)) continue // included
            val baseFont = BASE_FONT.find(dict)?.groupValues?.get(1)?.substringAfter('+') ?: ""
            val style = style(baseFont, descriptor?.body)
            update.addFont(num, obj, descriptorRef, descriptor, baseFont, style)
        }
        if (update.isEmpty) return false
        out.outputStream().buffered().use { update.write(bytes, it) { style -> context.assets.open(style.asset).use { s -> s.readBytes() } } }
        return true
    }

    /** Whether one of the added fonts has the character named [name]. */
    private fun covers(names: Names, name: String): Boolean {
        if (name in names.extra) return true
        val hex = UNI.matchEntire(name)?.groupValues?.get(1) ?: return false
        val code = hex.toIntOrNull(16) ?: return false
        return names.ranges.any { code in it }
    }

    private fun style(baseFont: String, descriptor: String?): Style {
        val serif = SERIF.containsMatchIn(baseFont)
        val flags = descriptor?.let { FLAGS.find(it)?.groupValues?.get(1)?.toLongOrNull() } ?: 0
        val weight = descriptor?.let { WEIGHT.find(it)?.groupValues?.get(1)?.toFloatOrNull() } ?: 0f
        val bold = BOLD.containsMatchIn(baseFont) || flags and FORCE_BOLD != 0L || weight >= 600f
        return when {
            serif && bold -> Style.SerifBold
            serif -> Style.Serif
            bold -> Style.SansBold
            else -> Style.Sans
        }
    }

    /**
     * An object: its generation, its dictionary (the text before any stream data) and where
     * its "stream" keyword is (-1 if none; always -1 inside an object stream).
     */
    private class Obj(val gen: Int, val body: String, val streamAt: Int = -1)

    /**
     * Just enough of a PDF parser for fonts: the objects in plain text and in object streams,
     * and the trailer. An object found several times (an updated file) counts as its last copy.
     */
    private class Pdf(val text: String) {
        val objects = LinkedHashMap<Int, Obj>()

        init {
            val compressed = mutableListOf<Int>()
            for (m in headers(text)) {
                val start = m.end
                val end = text.indexOf("endobj", start).takeIf { it >= 0 } ?: continue
                // Within the object only: searching on could cross the whole file, every time.
                val stream = text.indexOf("stream", start).takeIf { it in start until end } ?: -1
                val body = text.substring(start, if (stream >= 0) stream else end)
                objects[m.num] = Obj(m.gen, body, stream)
                if (OBJ_STM.containsMatchIn(body)) compressed += m.num
            }
            for (num in compressed) {
                val data = try {
                    streamData(num)
                } catch (e: Exception) {
                    null
                } ?: continue
                unpack(objects[num]!!.body, data)
            }
        }

        /** The decoded data of stream object [num]; null if it is not plain Flate. */
        private fun streamData(num: Int): String? {
            val obj = objects[num] ?: return null
            val dict = obj.body
            if (obj.streamAt < 0 || DECODE_PARMS.containsMatchIn(dict) || !FLATE.containsMatchIn(dict)) return null
            var start = obj.streamAt + "stream".length
            if (text.startsWith("\r\n", start)) start += 2 else if (text[start] == '\n' || text[start] == '\r') start++
            val length = LENGTH.find(dict)?.let { m ->
                m.groupValues[1].toIntOrNull()?.let { ref -> objects[ref]?.body?.trim()?.toIntOrNull() }
                    ?: m.groupValues[2].toIntOrNull()
            } ?: return null
            if (start + length > text.length) return null
            val input = ByteArray(length) { text[start + it].code.toByte() }
            val inflater = Inflater()
            try {
                inflater.setInput(input)
                val out = ByteArrayOutputStream(length * 4)
                val buffer = ByteArray(64 * 1024)
                while (!inflater.finished()) {
                    val n = inflater.inflate(buffer)
                    if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                    out.write(buffer, 0, n)
                    if (out.size() > MAX_BYTES) return null
                }
                return String(out.toByteArray(), Charsets.ISO_8859_1)
            } finally {
                inflater.end()
            }
        }

        /** Adds the objects of an object stream, unless a later plain copy of them exists. */
        private fun unpack(dict: String, data: String) {
            val n = Regex("""/N\s+(\d+)""").find(dict)?.groupValues?.get(1)?.toInt() ?: return
            val first = Regex("""/First\s+(\d+)""").find(dict)?.groupValues?.get(1)?.toInt() ?: return
            val header = data.substring(0, first.coerceAtMost(data.length)).trim().split(Regex("""\s+"""))
            if (header.size < 2 * n) return
            val entries = (0 until n).map { header[2 * it].toInt() to first + header[2 * it + 1].toInt() }
            entries.forEachIndexed { i, (num, start) ->
                val end = if (i + 1 < n) entries[i + 1].second else data.length
                if (num !in objects && start <= end && end <= data.length) {
                    objects[num] = Obj(0, data.substring(start, end))
                }
            }
        }

        /**
         * The trailer dictionary (for a cross-reference stream, its dictionary) where the last
         * cross-reference section starts, and whether that is a stream. Null if not found.
         */
        fun trailer(): Trailer? {
            val at = text.lastIndexOf("startxref").takeIf { it >= 0 } ?: return null
            val offset = Regex("""startxref\s+(\d+)""").find(text, at)?.groupValues?.get(1)?.toIntOrNull() ?: return null
            if (offset >= text.length) return null
            return if (text.startsWith("xref", offset)) {
                val t = text.indexOf("trailer", offset).takeIf { it >= 0 } ?: return null
                Trailer(dictAt(text, text.indexOf("<<", t)) ?: return null, offset, stream = false)
            } else {
                val m = OBJ.matchAt(text, offset) ?: return null
                Trailer(dictAt(text, text.indexOf("<<", m.range.last)) ?: return null, offset, stream = true)
            }
        }

        /** The glyph names in the /Differences of font [dict]'s encoding; null if it has none. */
        fun differences(dict: String): List<String>? {
            val encoding = ENCODING_REF.find(dict)?.let { objects[it.groupValues[1].toInt()]?.body }
                ?: ENCODING_DICT.find(dict)?.let { dictAt(dict, it.range.last - 1) }
                ?: return null
            val array = DIFFERENCES.find(encoding)?.groupValues?.get(1) ?: return null
            return NAME.findAll(array).map { decodeName(it.groupValues[1]) }.toList()
        }
    }

    private class Trailer(val dict: String, val offset: Int, val stream: Boolean) {
        operator fun contains(key: String) = Regex(Regex.escape(key) + """\b""").containsMatchIn(dict)
        fun ref(key: String) = Regex(Regex.escape(key) + """\s+(\d+\s+\d+\s+R)""").find(dict)?.groupValues?.get(1)
        val id = Regex("""/ID\s*(\[[^\]]*\])""").find(dict)?.groupValues?.get(1)
        val size = Regex("""/Size\s+(\d+)""").find(dict)?.groupValues?.get(1)?.toInt() ?: 0
    }

    /** The objects added to, or replaced in, the PDF. */
    private class Update(private val pdf: Pdf, private val trailer: Trailer) {
        private var next = maxOf(trailer.size, (pdf.objects.keys.maxOrNull() ?: 0) + 1)
        private val changed = sortedMapOf<Int, Pair<Int, String>>() // number to (generation, body)
        private val fontFiles = mutableMapOf<Style, Int>()

        val isEmpty get() = changed.isEmpty()

        fun addFont(num: Int, font: Obj, descriptorRef: Int?, descriptor: Obj?, baseFont: String, style: Style) {
            val file = fontFiles.getOrPut(style) { next++ }
            var fontDict = changed[num]?.second ?: font.body
            if (descriptor != null && descriptorRef != null) {
                if (descriptorRef !in changed) {
                    changed[descriptorRef] = descriptor.gen to insert(nonSymbolic(descriptor.body), "/FontFile2 $file 0 R")
                }
            } else {
                val ref = next++
                val name = baseFont.ifEmpty { "Font$num" }.replace(Regex("""[^A-Za-z0-9,_.-]"""), "")
                changed[ref] = 0 to "<< /Type /FontDescriptor /FontName /$name /Flags 32 " +
                    "/FontBBox [-600 -300 2000 1000] /ItalicAngle 0 /Ascent 905 /Descent -212 " +
                    "/CapHeight 716 /StemV 80 /FontFile2 $file 0 R >>"
                fontDict = insert(fontDict, "/FontDescriptor $ref 0 R")
            }
            // The included font is TrueType, whatever the PDF called the font it wanted.
            val asTrueType = TYPE1.replace(fontDict, "/Subtype /TrueType")
            if (asTrueType != font.body || num in changed) changed[num] = font.gen to asTrueType
        }

        fun write(original: ByteArray, out: java.io.OutputStream, fontData: (Style) -> ByteArray) {
            val offsets = sortedMapOf<Int, Pair<Int, Long>>() // number to (generation, offset)
            var pos = original.size.toLong()
            fun put(b: ByteArray) {
                out.write(b)
                pos += b.size
            }
            fun put(s: String) = put(s.toByteArray(Charsets.ISO_8859_1))
            out.write(original)
            put("\n")
            for ((style, num) in fontFiles) {
                val data = fontData(style)
                offsets[num] = 0 to pos
                put("$num 0 obj\n<< /Length ${data.size} /Length1 ${data.size} >>\nstream\n")
                put(data)
                put("\nendstream\nendobj\n")
            }
            for ((num, entry) in changed) {
                offsets[num] = entry.first to pos
                put("$num ${entry.first} obj\n${entry.second.trim()}\nendobj\n")
            }
            val keys = buildString {
                trailer.ref("/Root")?.let { append(" /Root $it") }
                trailer.ref("/Info")?.let { append(" /Info $it") }
                trailer.id?.let { append(" /ID $it") }
            }
            if (!trailer.stream) {
                val xref = pos
                put("xref\n0 1\n0000000000 65535 f \n")
                for ((num, entry) in offsets) {
                    put("$num 1\n%010d %05d n \n".format(entry.second, entry.first))
                }
                put("trailer\n<< /Size $next$keys /Prev ${trailer.offset} >>\nstartxref\n$xref\n%%EOF\n")
            } else {
                // The file's cross-references are a stream, so the update's must be one too.
                val self = next++
                offsets[self] = 0 to pos
                val rows = ByteArrayOutputStream()
                for ((_, entry) in offsets) {
                    val (gen, offset) = entry
                    rows.write(1)
                    for (shift in intArrayOf(24, 16, 8, 0)) rows.write((offset shr shift).toInt() and 0xFF)
                    rows.write(gen shr 8 and 0xFF)
                    rows.write(gen and 0xFF)
                }
                val index = offsets.keys.joinToString(" ") { "$it 1" }
                val data = rows.toByteArray()
                put("$self 0 obj\n<< /Type /XRef /Size $next /W [1 4 2] /Index [$index]$keys " +
                    "/Prev ${trailer.offset} /Length ${data.size} >>\nstream\n")
                put(data)
                put("\nendstream\nendobj\nstartxref\n${offsets[self]!!.second}\n%%EOF\n")
            }
        }

        /** [dict] with [entry] added as its first key. */
        private fun insert(dict: String, entry: String): String {
            val at = dict.indexOf("<<")
            return dict.substring(0, at + 2) + " " + entry + dict.substring(at + 2)
        }

        /** A symbolic font ignores the names of its characters: declare it a plain-text one. */
        private fun nonSymbolic(descriptor: String): String = FLAGS.replace(descriptor) { m ->
            val flags = m.groupValues[1].toLongOrNull() ?: return@replace m.value
            "/Flags ${(flags and SYMBOLIC.inv()) or NON_SYMBOLIC}"
        }
    }

    private class Header(val num: Int, val gen: Int, val end: Int)

    /**
     * The "12 0 obj" headers in [text], with the index just after each. Found by looking for
     * "obj" and checking what precedes it: a regular expression tried at every position of a
     * file of megabytes takes seconds on Android.
     */
    private fun headers(text: String): Sequence<Header> = sequence {
        var i = text.indexOf("obj")
        while (i >= 0) {
            val end = i + 3
            if (end == text.length || !text[end].isLetterOrDigit()) {
                // Backwards: spaces, the generation, spaces, the number, then no digit.
                val a = skipSpaceBefore(text, i - 1)
                val gen = if (a < i - 1) digitsBefore(text, a) else null
                val b = if (gen != null) skipSpaceBefore(text, a - gen.length) else -1
                val num = if (gen != null && b < a - gen.length) digitsBefore(text, b) else null
                if (num != null && (b - num.length < 0 || !text[b - num.length].isDigit())) {
                    val n = num.toIntOrNull()
                    val g = gen?.toIntOrNull()
                    if (n != null && g != null) yield(Header(n, g, end))
                }
            }
            i = text.indexOf("obj", end)
        }
    }

    /** The index of the last non-space character at or before [from]. */
    private fun skipSpaceBefore(text: String, from: Int): Int {
        var j = from
        while (j >= 0 && (text[j] == ' ' || text[j] == '\n' || text[j] == '\r' || text[j] == '\t' || text[j] == '\u000c' || text[j] == '\u0000')) j--
        return j
    }

    /** The run of digits ending at [last] (at most 10), or null if there is none. */
    private fun digitsBefore(text: String, last: Int): String? {
        var j = last
        while (j >= 0 && last - j < 10 && text[j] in '0'..'9') j--
        return if (j == last) null else text.substring(j + 1, last + 1)
    }

    /** The dictionary that starts at [start] ("<<"), up to its matching ">>". */
    private fun dictAt(text: String, start: Int): String? {
        if (start < 0 || !text.startsWith("<<", start)) return null
        var depth = 0
        var i = start
        while (i < text.length - 1) {
            when {
                text.startsWith("<<", i) -> { depth++; i += 2 }
                text.startsWith(">>", i) -> {
                    depth--
                    i += 2
                    if (depth == 0) return text.substring(start, i)
                }
                text[i] == '(' -> i = skipString(text, i)
                else -> i++
            }
        }
        return null
    }

    /** The index after the literal string that starts at [start] ("("). */
    private fun skipString(text: String, start: Int): Int {
        var depth = 0
        var i = start
        while (i < text.length) {
            when (text[i]) {
                '\\' -> i++
                '(' -> depth++
                ')' -> if (--depth == 0) return i + 1
            }
            i++
        }
        return i
    }

    /** A PDF name with its #xx escapes decoded. */
    private fun decodeName(name: String): String =
        if ('#' !in name) name else Regex("""#([0-9A-Fa-f]{2})""").replace(name) { it.groupValues[1].toInt(16).toChar().toString() }

    private fun indexOf(data: ByteArray, pattern: ByteArray): Int {
        outer@ for (i in 0..data.size - pattern.size) {
            for (j in pattern.indices) if (data[i + j] != pattern[j]) continue@outer
            return i
        }
        return -1
    }

    private const val FORCE_BOLD = 1L shl 18
    private const val SYMBOLIC = 1L shl 2
    private const val NON_SYMBOLIC = 1L shl 5

    private val OBJ = Regex("""(?<![0-9])(\d+)\s+(\d+)\s+obj\b""")
    private val OBJ_STM = Regex("""/Type\s*/ObjStm\b""")
    private val FONT = Regex("""/Type\s*/Font\b""")
    private val SIMPLE_FONT = Regex("""/Subtype\s*/(TrueType|Type1|MMType1)\b""")
    private val TYPE1 = Regex("""/Subtype\s*/(Type1|MMType1)\b""")
    private val DESCRIPTOR = Regex("""/FontDescriptor\s+(\d+)\s+\d+\s+R""")
    private val FONT_FILE = Regex("""/FontFile[23]?\b""")
    private val BASE_FONT = Regex("""/BaseFont\s*/([^\s/\[\]<>()]+)""")
    private val ENCODING_REF = Regex("""/Encoding\s+(\d+)\s+\d+\s+R""")
    private val ENCODING_DICT = Regex("""/Encoding\s*<<""")
    private val DIFFERENCES = Regex("""/Differences\s*\[([^\]]*)\]""")
    private val NAME = Regex("""/([^\s/\[\]()<>{}%]+)""")
    private val UNI = Regex("""(?:uni|u)([0-9A-F]{4,6})""")
    private val FLAGS = Regex("""/Flags\s+(\d+)""")
    private val WEIGHT = Regex("""/FontWeight\s+([\d.]+)""")
    private val LENGTH = Regex("""/Length\s+(?:(\d+)\s+\d+\s+R|(\d+))""")
    private val FLATE = Regex("""/Filter\s*(?:\[\s*)?/FlateDecode\s*\]?""")
    private val DECODE_PARMS = Regex("""/DecodeParms\b""")
    private val SERIF = Regex("""(?i)times|serif|roman|georgia|garamond|cambria|palatino|bookman|century""")
    private val BOLD = Regex("""(?i)bold|black|heavy|demi""")
}
