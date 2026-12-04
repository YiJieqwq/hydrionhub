package io.hydrion.hub.ui.settings

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Only SAF URIs cross this boundary. The codec receives a bounded, app-owned file. */
@Composable
private fun threadDocumentResult(vm: HubViewModel, importing: Boolean): (Uri, String?) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by rememberSaveable { mutableStateOf(0) }
    if (busy || message != 0) {
        AlertDialog(onDismissRequest = { if (!busy) message = 0 },
            title = { Text(stringResource(if (importing) R.string.thread_import else R.string.thread_export_current)) },
            text = {
                if (busy) CircularProgressIndicator()
                else if (message != 0) Text(stringResource(message))
            },
            confirmButton = { if (!busy) TextButton(onClick = { message = 0 }) { Text(stringResource(android.R.string.ok)) } })
    }
    return { uri, id ->
        if (!busy) {
            busy = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val authority = uri.authority?.substringAfterLast('@')
                        require(uri.scheme == ContentResolver.SCHEME_CONTENT &&
                            !authority.isNullOrBlank() && authority != context.packageName + ".images")
                        val dir = Files.createTempDirectory(context.cacheDir.toPath(), "thread-document-").toFile()
                        try {
                            val file = File(dir, "thread.zip")
                            if (importing) {
                                requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                                    file.outputStream().use { input.copyLimited(it, ThreadPackage.MAX_FILE_BYTES) }
                                }
                                vm.importThread(file)
                            } else {
                                vm.exportThread(requireNotNull(id), file)
                                requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { output ->
                                    file.inputStream().use { it.copyLimited(output, ThreadPackage.MAX_FILE_BYTES) }
                                }
                            }
                        } finally { dir.deleteRecursively() }
                    }
                    message = if (importing) R.string.thread_import_done else R.string.thread_export_done
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: ThreadCommitUncertain) {
                    message = R.string.thread_commit_uncertain
                } catch (_: ThreadExportActive) {
                    message = R.string.thread_export_active
                } catch (_: ThreadIdConflict) {
                    message = R.string.thread_import_conflict
                } catch (_: MissingThreadAssistant) {
                    message = R.string.thread_import_missing_agent
                } catch (_: ThreadAttachmentUnavailable) {
                    message = R.string.thread_transfer_missing_asset
                } catch (_: Exception) {
                    message = if (importing) R.string.thread_import_failed else R.string.thread_export_failed
                } finally { busy = false }
            }
        }
    }
}

@Composable
internal fun rememberThreadExport(vm: HubViewModel): (String) -> Unit {
    var id by rememberSaveable { mutableStateOf<String?>(null) }
    var pickerMissing by remember { mutableStateOf(false) }
    val finish = threadDocumentResult(vm, importing = false)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val requested = id
        id = null
        if (uri != null && requested != null) finish(uri, requested)
    }
    if (pickerMissing) PickerUnavailable { pickerMissing = false }
    return { requested ->
        if (id == null) {
            id = requested
            try { picker.launch("HydrionHub-thread.zip") }
            catch (_: ActivityNotFoundException) { id = null; pickerMissing = true }
        }
    }
}

@Composable
internal fun ThreadImportButton(vm: HubViewModel, enabled: Boolean) {
    if (vm.threadStore == null) return
    val finish = threadDocumentResult(vm, importing = true)
    var choosing by rememberSaveable { mutableStateOf(false) }
    var pickerMissing by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        choosing = false
        if (uri != null) finish(uri, null)
    }
    if (pickerMissing) PickerUnavailable { pickerMissing = false }
    OutlinedButton(enabled = enabled && !choosing, onClick = {
        choosing = true
        try { picker.launch(arrayOf("application/zip", "application/octet-stream")) }
        catch (_: ActivityNotFoundException) { choosing = false; pickerMissing = true }
    }) { Text(stringResource(R.string.thread_import)) }
}

@Composable
private fun PickerUnavailable(close: () -> Unit) {
    AlertDialog(onDismissRequest = close, text = { Text(stringResource(R.string.thread_transfer_no_picker)) },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(android.R.string.ok)) } })
}
