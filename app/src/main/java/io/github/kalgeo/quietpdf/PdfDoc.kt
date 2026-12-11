// SPDX-License-Identifier: GPL-3.0-only

package io.github.kalgeo.quietpdf

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.graphics.pdf.models.selection.PageSelection
import android.graphics.pdf.models.selection.SelectionBoundary
import android.graphics.pdf.LoadParams
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.PdfRendererPreV
import android.graphics.pdf.RenderParams
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.ext.SdkExtensions
import android.system.Os
import android.util.LruCache
import androidx.compose.ui.unit.IntSize
import androidx.compose.runtime.mutableStateOf
import androidx.annotation.RequiresExtension
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

class PdfOpenException(val reason: Reason) : Exception(reason.name) {
    enum class Reason { NoAccess, Protected, Invalid }
}

/**
 * The platform's PDF renderer. From Android 15 that is [PdfRenderer], which can also search,
 * select text and open password-protected files. On Android 12 to 14 the same renderer, with
 * the same abilities, comes with Google Play system updates (S extensions 13) as
 * [PdfRendererPreV]; it is used there when the phone has it. Otherwise [PdfRenderer] only
 * renders. (A user on a phone he thought was Android 15 found no search, 2026-12-11.)
 */
private interface Engine : AutoCloseable {
    val pageCount: Int
    /** Whether this engine can search, select text and open protected PDFs. */
    val hasText: Boolean
    fun openPage(index: Int): EnginePage
    /** Needs [Engine.hasText]. */
    fun writeUnprotected(fd: ParcelFileDescriptor)
}

private interface EnginePage : AutoCloseable {
    val width: Int
    val height: Int
    fun render(bitmap: Bitmap)
    /** Needs [Engine.hasText]: each match's rectangles. */
    fun search(query: String): List<List<RectF>>
    /** Needs [Engine.hasText]. */
    fun select(start: SelectionBoundary, stop: SelectionBoundary): PageSelection?
}

/** Its text methods are called only from Android 15 ([hasText] on this engine). */
@SuppressLint("NewApi")
private class PlatformEngine(private val r: PdfRenderer) : Engine {
    override val pageCount get() = r.pageCount
    override val hasText get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM
    override fun openPage(index: Int): EnginePage = r.openPage(index).let { p ->
        object : EnginePage {
            override val width get() = p.width
            override val height get() = p.height
            override fun render(bitmap: Bitmap) = p.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            override fun search(query: String) = p.searchText(query).map { it.bounds }
            override fun select(start: SelectionBoundary, stop: SelectionBoundary) = p.selectContent(start, stop)
            override fun close() = p.close()
        }
    }
    override fun writeUnprotected(fd: ParcelFileDescriptor) = r.write(fd, true)
    override fun close() = r.close()
}

@RequiresExtension(extension = Build.VERSION_CODES.S, version = 13)
private class PreVEngine(private val r: PdfRendererPreV) : Engine {
    override val pageCount get() = r.pageCount
    override val hasText get() = true
    override fun openPage(index: Int): EnginePage = r.openPage(index).let { p ->
        object : EnginePage {
            override val width get() = p.width
            override val height get() = p.height
            override fun render(bitmap: Bitmap) = p.render(bitmap, null, null, RenderParams.Builder(RenderParams.RENDER_MODE_FOR_DISPLAY).build())
            override fun search(query: String) = p.searchText(query).map { it.bounds }
            override fun select(start: SelectionBoundary, stop: SelectionBoundary) = p.selectContent(start, stop)
            override fun close() = p.close()
        }
    }
    override fun writeUnprotected(fd: ParcelFileDescriptor) = r.write(fd, true)
    override fun close() = r.close()
}

/**
 * An open PDF, rendered with the platform's renderer ([Engine]).
 *
 * PdfRenderer is not thread-safe and allows only one open page at a time, so every call into it
 * (open, render, close) runs on one shared single-thread dispatcher.
 */
class PdfDoc private constructor(
    private val renderer: Engine,
    val pageCount: Int,
    firstPageSize: IntSize,
    /** Identifies this file by its content, so it is recognised however it was opened. */
    val fileId: String,
    /**
     * The local copy, when the PDF arrived as a stream that cannot be read a second time, or
     * when fonts were added to it ([FontFix]). Printing uses it too.
     */
    val copy: File?,
    /** Opened with a password. The password itself is not kept. */
    val isProtected: Boolean,
) {
    /** The copy of a PDF that arrived as a stream: its exact bytes, unlike a [FontFix] copy. */
    val streamCopy: File? get() = copy?.takeIf { it.name == STREAM_COPY }

    @Volatile private var closed = false

    /*
     * Page sizes. Reading them all means opening every page, which takes seconds in a book of
     * a thousand pages, so a document opens with only the first page's size known. The others
     * start as that size and are read in the background (see [loadSizesFrom]), and at once for
     * any page that is rendered, searched or asked for with [loadPageSize]. Each is Compose
     * state, so a page whose size turns out different is laid out again.
     *
     * A damaged page can make opening it throw. Its size then stays the estimate, and it is
     * shown blank, rather than the whole app crashing.
     */
    private val sizes = List(pageCount) { mutableStateOf(firstPageSize) }
    private val known = BooleanArray(pageCount).also { it[0] = true }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, _ -> })

    /**
     * Reads the remaining page sizes in the background, starting where reading starts: first
     * the pages above [page] (nearest first), whose size changes would move what is on screen,
     * then the rest.
     */
    fun loadSizesFrom(page: Int) {
        scope.launch {
            val order = (page - 1 downTo 0) + (page until pageCount)
            for (i in order) {
                if (closed) break
                if (!known[i]) openPage(i)?.close()
                yield() // let renders queued meanwhile go first
            }
        }
    }

    /** Page [index]'s size in PDF points (1/72 inch); an estimate until it has been read. */
    fun pageSize(index: Int): IntSize = sizes[index].value

    /** Reads page [index]'s size now if it is not known yet, and returns it. */
    suspend fun loadPageSize(index: Int): IntSize = withContext(dispatcher) {
        if (!known[index] && !closed) openPage(index)?.close()
        sizes[index].value
    }

    /**
     * Opens page [index] and records its size; null if the page cannot be read. Only on
     * [dispatcher], and never after [close].
     */
    private fun openPage(index: Int): EnginePage? {
        val page = try {
            renderer.openPage(index)
        } catch (e: Exception) {
            known[index] = true
            return null
        }
        if (!known[index]) {
            known[index] = true
            val size = IntSize(page.width.coerceAtLeast(1), page.height.coerceAtLeast(1))
            if (size != sizes[index].value) sizes[index].value = size
        }
        return page
    }

    private val cache = object : LruCache<Long, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: Long, value: Bitmap) = value.byteCount
    }

    /**
     * Renders page [index] [widthPx] pixels wide (height follows the page's aspect ratio), or
     * narrower if that would exceed [MAX_PAGE_PIXELS]; null if the page cannot be rendered.
     */
    suspend fun render(index: Int, widthPx: Int): Bitmap? = withContext(dispatcher) {
        val key = (index.toLong() shl 32) or widthPx.toLong()
        cache.get(key)?.let { return@withContext it }
        if (closed) return@withContext null
        val page = openPage(index) ?: return@withContext null
        try {
            page.use {
                // The real size is known now that the page is open, so the cap is exact.
                val size = sizes[index].value
                val aspect = size.height.toFloat() / size.width
                val w = min(widthPx, sqrt(MAX_PAGE_PIXELS / aspect).toInt()).coerceAtLeast(1)
                val h = (w * aspect).roundToInt().coerceAtLeast(1)
                val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.WHITE) // PDF pages are transparent where nothing is drawn
                page.render(bitmap)
                cache.put(key, bitmap)
                bitmap
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Text search and selection in this document. Usually [hasText], but not when the renderer
     * from Google Play failed to open it and the older one took over ([engine]).
     */
    val canSearch: Boolean get() = renderer.hasText

    /** Finds [query] on page [index]. Needs [canSearch]; returns nothing without. */
    suspend fun search(index: Int, query: String): List<SearchMatch> = withContext(dispatcher) {
        if (closed || !canSearch) return@withContext emptyList()
        try {
            (openPage(index) ?: return@withContext emptyList()).use { page ->
                page.search(query).map { SearchMatch(index, it) }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Selects the text on page [index] from [start] to [stop] (PDF points, top-left origin).
     * When both are the same point, the word under it is selected. Needs [canSearch].
     */
    suspend fun selectText(index: Int, start: SelectionBoundary, stop: SelectionBoundary): TextSelection? = withContext(dispatcher) {
        if (closed || !canSearch) return@withContext null
        try {
            (openPage(index) ?: return@withContext null).use { page ->
                val selection = page.select(start, stop) ?: return@use null
                textSelection(index, selection)
            }
        } catch (e: Exception) {
            null
        }
    }

    @SuppressLint("NewApi") // only with hasText
    private fun textSelection(index: Int, selection: PageSelection): TextSelection? {
        val contents = selection.selectedTextContents
        val text = contents.joinToString("\n") { it.text }.trim()
        val rects = contents.flatMap { it.bounds }.filter { it.width() > 0f && it.height() > 0f }
        if (text.isEmpty() || rects.isEmpty()) return null
        return TextSelection(index, text, rects, selection.start.point, selection.stop.point)
    }

    /**
     * Writes the document without its password protection to [file], for the print service,
     * which cannot open a protected PDF itself. Only for a document opened with a password,
     * which needs [canOpenProtected].
     */
    suspend fun writeUnprotected(file: File) = withContext(dispatcher) {
        check(!closed) { "closed" }
        val mode = ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or
            ParcelFileDescriptor.MODE_TRUNCATE
        ParcelFileDescriptor.open(file, mode).use { renderer.writeUnprotected(it) }
    }

    /** Closes after any render already queued; later renders return null. */
    fun close() {
        closed = true
        scope.cancel()
        dispatcher.executor.execute {
            cache.evictAll()
            renderer.close() // also closes the file descriptor it owns
            // A copy made only to add fonts is not kept once the document is closed.
            if (copy?.name == FONTS_COPY) copy.delete()
        }
    }

    companion object {
        /** On Android 12 to 14: the phone has the renderer with text, from Google Play ([Engine]). */
        private val preV: Boolean by lazy {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM &&
                SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 13
        }

        /** Search, text selection and passwords ([Engine]). */
        private val hasText: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM || preV

        /** Opening a password-protected PDF. */
        val canOpenProtected: Boolean get() = hasText

        /** The renderer for [pfd], which it takes over; with [password] only when [hasText]. */
        @SuppressLint("NewApi")
        private fun engine(pfd: ParcelFileDescriptor, password: String?): Engine {
            val params = password?.let { LoadParams.Builder().setPassword(it).build() }
            return when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM ->
                    PlatformEngine(if (params != null) PdfRenderer(pfd, params) else PdfRenderer(pfd))
                preV && params != null -> PreVEngine(PdfRendererPreV(pfd, params))
                preV -> preVOrOlder(pfd)
                else -> PlatformEngine(PdfRenderer(pfd))
            }
        }

        /**
         * The renderer from Google Play if it opens [pfd] and its first page, otherwise the older
         * platform one, without text: a PDF this app opened before 1.0.6 must still open, even if
         * that renderer fails on some phone. A protected PDF (SecurityException) fails as before.
         */
        @SuppressLint("NewApi") // only when preV
        private fun preVOrOlder(pfd: ParcelFileDescriptor): Engine {
            val spare = pfd.dup()
            val preV = try {
                PreVEngine(PdfRendererPreV(pfd)).also { engine ->
                    try {
                        check(engine.pageCount > 0)
                        engine.openPage(0).close()
                    } catch (e: Exception) {
                        engine.close()
                        throw e
                    }
                }
            } catch (e: SecurityException) {
                spare.close()
                throw e
            } catch (e: Exception) {
                try {
                    pfd.close()
                } catch (ignored: Exception) {
                    // Already closed by the failed renderer.
                }
                return try {
                    PlatformEngine(PdfRenderer(spare))
                } catch (e2: Exception) {
                    spare.close()
                    throw e2
                }
            }
            spare.close()
            return preV
        }

        private const val CACHE_BYTES = 64 * 1024 * 1024

        /** Upper bound for one rendered page bitmap (~48 MB), whatever the zoom. */
        private const val MAX_PAGE_PIXELS = 12_000_000f

        private const val FINGERPRINT_CHUNK = 16 * 1024

        private const val FONTS_COPY = "with-fonts.pdf"

        private const val STREAM_COPY = "shared.pdf"

        private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

        /**
         * Opens [uri]. A protected PDF throws [PdfOpenException.Reason.Protected], both without a
         * [password] and with a wrong one; [password] is used only with [canOpenProtected].
         */
        suspend fun open(context: Context, uri: Uri, password: String? = null): PdfDoc = withContext(dispatcher) {
            var pfd = try {
                context.contentResolver.openFileDescriptor(uri, "r")
            } catch (e: Exception) {
                null
            } ?: throw PdfOpenException(PdfOpenException.Reason.NoAccess)

            // PdfRenderer needs a seekable file. Some apps share PDFs as a stream (a pipe);
            // statSize is -1 then, so copy it to a cache file first.
            var copy: File? = null
            if (pfd.statSize < 0) {
                pfd.close()
                val file = File(context.cacheDir, STREAM_COPY)
                try {
                    context.contentResolver.openInputStream(uri)!!.use { input ->
                        file.outputStream().use { input.copyTo(it) }
                    }
                } catch (e: Exception) {
                    throw PdfOpenException(PdfOpenException.Reason.NoAccess)
                }
                pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                copy = file
            }

            // Before the renderer takes over the descriptor.
            val fileId = fingerprint(pfd) ?: "uri:$uri"

            // A PDF that names fonts it does not include is shown from a copy that includes
            // them (see FontFix), unless that copy fails to open.
            val withFonts = File(context.cacheDir, FONTS_COPY)
            val fixed = if (password == null && FontFix.fix(context, pfd, withFonts)) {
                val fixedPfd = ParcelFileDescriptor.open(withFonts, ParcelFileDescriptor.MODE_READ_ONLY)
                try {
                    engine(fixedPfd, null).let { if (it.pageCount > 0) it else null.also { _ -> it.close() } }
                } catch (e: Exception) {
                    fixedPfd.close()
                    null
                }
            } else null
            if (fixed != null) {
                pfd.close()
                copy?.delete()
                copy = withFonts
            } else {
                withFonts.delete()
            }

            val withPassword = password != null && canOpenProtected
            val renderer = fixed ?: try {
                engine(pfd, if (withPassword) password else null)
            } catch (e: SecurityException) {
                pfd.close()
                throw PdfOpenException(PdfOpenException.Reason.Protected)
            } catch (e: Exception) {
                pfd.close()
                throw PdfOpenException(PdfOpenException.Reason.Invalid)
            }

            try {
                if (renderer.pageCount == 0) throw PdfOpenException(PdfOpenException.Reason.Invalid)
                val first = renderer.openPage(0).use { IntSize(it.width.coerceAtLeast(1), it.height.coerceAtLeast(1)) }
                PdfDoc(renderer, renderer.pageCount, first, fileId, copy, withPassword)
            } catch (e: Exception) {
                renderer.close()
                throw e as? PdfOpenException ?: PdfOpenException(PdfOpenException.Reason.Invalid)
            }
        }

        /**
         * A hash of the file's size and its first and last 16 KB. The same file gets the same
         * id whichever app or URI it is opened through, which a content URI does not guarantee.
         * Reads at explicit offsets, leaving the descriptor's own position untouched.
         */
        private fun fingerprint(pfd: ParcelFileDescriptor): String? = try {
            val size = pfd.statSize
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(size.toString().toByteArray())
            val chunk = ByteArray(FINGERPRINT_CHUNK)
            for (start in setOf(0L, (size - chunk.size).coerceAtLeast(0L))) {
                var filled = 0
                while (filled < chunk.size) {
                    val n = Os.pread(pfd.fileDescriptor, chunk, filled, chunk.size - filled, start + filled)
                    if (n <= 0) break
                    filled += n
                }
                digest.update(chunk, 0, filled)
            }
            digest.digest().take(16).joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            null
        }
    }
}
