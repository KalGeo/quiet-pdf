// SPDX-License-Identifier: GPL-3.0-only

package io.github.kalgeo.quietpdf

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/** Which app opens PDFs when another app (Files, Gmail, Viber, ...) hands one over. */
sealed interface PdfDefault {
    /** Quiet PDF. */
    data object Us : PdfDefault
    /** None chosen: Android asks every time ("Open with"). */
    data object None : PdfDefault
    /** Another app, whose defaults must be cleared before Android asks again. */
    class Other(val packageName: String) : PdfDefault
}

/**
 * Helps the user make Quiet PDF the app that opens PDFs. Android lets no app make itself the
 * default for a file type: the user picks it, with "Always", in the system's "Open with"
 * dialog. That dialog only appears while no default is set, so if another app is the default,
 * its defaults are cleared first, in its own settings page.
 *
 * The check needs no permission; only the `<queries>` entry in the manifest, which lets the
 * app see which installed apps open PDFs. Nothing about them leaves the device.
 */
object DefaultApp {
    private const val SAMPLE_DIR = "sample"

    private fun authority(context: Context) = "${context.packageName}.sample"

    private fun viewIntent(uri: Uri) = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf")

    @Suppress("DEPRECATION") // the flag-object overloads need Android 13
    fun current(context: Context): PdfDefault {
        val pm = context.packageManager
        // Any content URI does: only its scheme and the type decide which app opens it.
        val intent = viewIntent(Uri.parse("content://${authority(context)}/check.pdf"))
        val resolved = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName ?: return PdfDefault.None
        if (resolved == context.packageName) return PdfDefault.Us
        // With no default, the answer is Android's own "Open with" dialog, not a PDF app.
        val handlers = pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            .map { it.activityInfo.packageName }
        return if (resolved in handlers) PdfDefault.Other(resolved) else PdfDefault.None
    }

    /**
     * Opens the settings page of [packageName] where its defaults are cleared ("Open by
     * default"), with a short reminder of what to tap. False if no such page could be opened.
     */
    fun openDefaultsSettings(context: Context, packageName: String): Boolean {
        val app = Uri.fromParts("package", packageName, null)
        val pages = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Intent(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, app))
            }
            add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app))
        }
        for (page in pages) {
            try {
                context.startActivity(page)
                Toast.makeText(context, R.string.clear_defaults_hint, Toast.LENGTH_LONG).show()
                return true
            } catch (e: ActivityNotFoundException) {
                // Try the next, more general page.
            }
        }
        return false
    }

    /** Whether [intent] opens the page [askToChoose] uses, rather than a PDF of the user's. */
    fun isSample(context: Context, intent: Intent?): Boolean =
        intent?.action == Intent.ACTION_VIEW && intent.data?.authority == authority(context)

    /**
     * After Quiet PDF was picked in the "Open with" dialog: tells the user whether it is now the
     * default ("Always") or was only used this once.
     */
    fun confirmChoice(context: Context) {
        val message = if (current(context) == PdfDefault.Us) R.string.default_done else R.string.default_once
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    /**
     * Shows Android's "Open with" dialog, by opening a one-page PDF of our own. Picking Quiet
     * PDF there does not show the page (see [isSample]); only another app picked would.
     */
    fun askToChoose(context: Context) {
        val file = try {
            writeSample(context)
        } catch (e: Exception) {
            return
        }
        val uri = FileProvider.getUriForFile(context, authority(context), file)
        try {
            context.startActivity(viewIntent(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: ActivityNotFoundException) {
            // No app at all opens PDFs: cannot happen while this one is installed.
        }
    }

    /** A small page (A5) with a title and a line of text, in the app's language. */
    private fun writeSample(context: Context): File {
        val dir = File(context.cacheDir, SAMPLE_DIR).apply { mkdirs() }
        val file = File(dir, "Quiet PDF.pdf")
        val pdf = PdfDocument()
        try {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(420, 595, 1).create())
            val canvas = page.canvas
            val title = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 26f
                typeface = Typeface.DEFAULT_BOLD
            }
            canvas.drawText(context.getString(R.string.app_name), 40f, 90f, title)
            val body = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.DKGRAY
                textSize = 15f
            }
            val text = context.getString(R.string.sample_text)
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, body, 340)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(4f, 1f)
                .build()
            canvas.save()
            canvas.translate(40f, 120f)
            layout.draw(canvas)
            canvas.restore()
            pdf.finishPage(page)
            file.outputStream().use { pdf.writeTo(it) }
        } finally {
            pdf.close()
        }
        return file
    }
}
