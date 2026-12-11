// SPDX-License-Identifier: GPL-3.0-only

package io.github.kalgeo.quietpdf

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

/** Hands out the copies [sharePdf] makes. Its own class, so it is not the sample's provider. */
class ShareProvider : FileProvider()

private const val SHARE_DIR = "share"

/**
 * Opens Android's share sheet with the PDF attached, under its own name, for Viber, Gmail,
 * Bluetooth and the like. The app needs no permission for this: the app the user picks sends it.
 *
 * The file is shared exactly as it came: a protected PDF stays protected, and fonts added for
 * display ([FontFix]) are not part of it unless the original can no longer be read. A copy is
 * made in the app's cache, since the access this app was given to the original may not reach
 * the app it goes to; the previous one is deleted on the next share.
 */
suspend fun sharePdf(context: Context, doc: PdfDoc, uri: Uri, name: String) {
    val app = context.applicationContext
    val file = withContext(Dispatchers.IO) {
        try {
            val dir = File(app.cacheDir, SHARE_DIR)
            dir.deleteRecursively()
            dir.mkdirs()
            val file = File(dir, fileName(name))
            original(app, doc, uri).use { input -> file.outputStream().use { input.copyTo(it) } }
            file
        } catch (e: Exception) {
            null
        }
    }
    if (file == null) {
        Toast.makeText(context, R.string.share_failed, Toast.LENGTH_LONG).show()
        return
    }
    val shared = FileProvider.getUriForFile(app, "${app.packageName}.share", file)
    val send = Intent(Intent.ACTION_SEND)
        .setType("application/pdf")
        .putExtra(Intent.EXTRA_STREAM, shared)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    send.clipData = ClipData.newRawUri(file.name, shared)
    try {
        context.startActivity(Intent.createChooser(send, null))
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, R.string.share_failed, Toast.LENGTH_LONG).show()
    }
}

/** The PDF's own bytes: the copy of a stream that came in, else the original, else any copy. */
private fun original(context: Context, doc: PdfDoc, uri: Uri): InputStream =
    doc.streamCopy?.inputStream()
        ?: try {
            context.contentResolver.openInputStream(uri)
        } catch (e: Exception) {
            null
        }
        ?: doc.copy?.inputStream()
        ?: throw java.io.IOException("No data")

/**
 * [name] as a file name: no path separators, ending in .pdf, and short enough for the file
 * system (255 bytes; a Greek letter takes two).
 */
private fun fileName(name: String): String {
    var clean = name.replace(Regex("""[/\\\u0000-\u001f]"""), "_").trim()
    if (clean.endsWith(".pdf", ignoreCase = true)) clean = clean.dropLast(4)
    return clean.take(100).trim().ifEmpty { "document" } + ".pdf"
}
