// SPDX-License-Identifier: GPL-3.0-only

package io.github.kalgeo.quietpdf

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface Screen {
    data object Home : Screen
    data object Loading : Screen
    /** A protected PDF waits for its password; [wrong] after a password that did not open it. */
    class Password(val uri: Uri, val name: String, val external: Boolean, val wrong: Boolean) : Screen
    class Reader(
        val doc: PdfDoc,
        val uri: Uri,
        val name: String,
        /** Where reading stopped last time. */
        val start: Position,
        /** Opened from another app: Back returns there instead of to our home screen. */
        val external: Boolean,
    ) : Screen
}

class ReaderViewModel(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {
    private val store = Store(app)
    private val resolver get() = getApplication<Application>().contentResolver

    private var current: Screen by mutableStateOf(Screen.Home)
    var screen: Screen
        get() = current
        private set(value) {
            current = value
            // Android may stop the app in the background to free memory. The open document is
            // remembered across that, so coming back opens it again instead of the home screen.
            when (value) {
                is Screen.Reader -> keepOpen(value.uri, value.external)
                is Screen.Password -> keepOpen(value.uri, value.external)
                Screen.Home -> saved.remove<Uri>(KEY_URI)
                Screen.Loading -> {}
            }
        }
    var recents by mutableStateOf(store.recents())
        private set
    var nightMode by mutableStateOf(store.nightMode)
        private set
    var defaultCardDismissed by mutableStateOf(store.defaultCardDismissed)
        private set
    /** String resource of an error to show once, or null. */
    var error by mutableStateOf<Int?>(null)
        private set

    private var loadJob: Job? = null

    init {
        // Back after Android stopped the app: reopen what was open (at the saved position; a
        // protected PDF asks for its password again, since that is never kept).
        saved.get<Uri>(KEY_URI)?.let { open(it, saved[KEY_EXTERNAL] ?: false, restoring = true) }
    }

    private fun keepOpen(uri: Uri, external: Boolean) {
        saved[KEY_URI] = uri
        saved[KEY_EXTERNAL] = external
    }

    /** [restoring]: reopening after the app was stopped; if that fails, go home quietly. */
    fun open(uri: Uri, external: Boolean = false, password: String? = null, restoring: Boolean = false) {
        if ((screen as? Screen.Reader)?.uri == uri) return
        closeDocument()
        screen = Screen.Loading
        loadJob = viewModelScope.launch {
            // Files picked with the system picker (and some shared from other apps) can be kept
            // readable across restarts; only those go into the recent list.
            val persisted = try {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                true
            } catch (e: SecurityException) {
                false
            }
            val name = withContext(Dispatchers.IO) { displayName(uri) }
            try {
                // A load can be cancelled (another file opened meanwhile). Let the open finish
                // regardless, so its document is never dropped unclosed, then close it here.
                val doc = withContext(NonCancellable) { PdfDoc.open(getApplication(), uri, password) }
                if (!isActive) {
                    doc.close()
                    return@launch
                }
                if (persisted) {
                    store.addRecent(Recent(uri, name)).forEach { release(it.uri) }
                    recents = store.recents()
                }
                val saved = store.position(doc.fileId) ?: Position(store.takeLegacyPage(uri) ?: 0, 0f)
                val start = saved.copy(page = saved.page.coerceIn(0, doc.pageCount - 1))
                doc.loadSizesFrom(start.page)
                screen = Screen.Reader(doc, uri, name, start, external)
            } catch (e: PdfOpenException) {
                if (e.reason == PdfOpenException.Reason.Protected && PdfDoc.canOpenProtected) {
                    screen = Screen.Password(uri, name, external, wrong = password != null)
                    return@launch
                }
                screen = Screen.Home
                if (!restoring) error = when (e.reason) {
                    PdfOpenException.Reason.NoAccess -> R.string.error_access
                    PdfOpenException.Reason.Protected -> R.string.error_protected
                    PdfOpenException.Reason.Invalid -> R.string.error_open
                }
            }
        }
    }

    fun cancelPassword() {
        if (screen is Screen.Password) screen = Screen.Home
    }

    fun closeDocument() {
        loadJob?.cancel()
        (screen as? Screen.Reader)?.doc?.close()
        screen = Screen.Home
    }

    fun savePosition(doc: PdfDoc, position: Position) = store.savePosition(doc.fileId, position)

    fun toggleNightMode() {
        nightMode = !nightMode
        store.nightMode = nightMode
    }

    fun dismissDefaultCard() {
        defaultCardDismissed = true
        store.defaultCardDismissed = true
    }

    fun removeRecent(uri: Uri) {
        store.removeRecent(uri)
        recents = store.recents()
        release(uri)
    }

    fun clearError() {
        error = null
    }

    override fun onCleared() {
        (screen as? Screen.Reader)?.doc?.close()
    }

    private fun release(uri: Uri) {
        try {
            resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: SecurityException) {
            // Already gone.
        }
    }

    private fun displayName(uri: Uri): String {
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.let { return it }
            }
        } catch (e: Exception) {
            // Fall through to the URI's last segment.
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "PDF"
    }

    private companion object {
        const val KEY_URI = "open_uri"
        const val KEY_EXTERNAL = "open_external"
    }
}
