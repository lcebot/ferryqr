@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.ferryqr.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.lcebot.ferryqr.HistoryDialog
import io.github.lcebot.ferryqr.HistoryViewModel
import io.github.lcebot.ferryqr.R
import io.github.lcebot.ferryqr.history.ImportFile
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The name an exported history file is offered under. */
private const val EXPORT_NAME = "ferryqr-history.json"

/**
 * The types an imported history file is picked from. File managers label a .json file as any of
 * them, so offering only JSON would hide some.
 */
private val IMPORT_TYPES = arrayOf("application/json", "text/plain", "application/octet-stream")

/**
 * Exports a history file: asks where to save it under [EXPORT_NAME], then writes it there through
 * [write] off the main thread, and [done] hears whether it was written. Call the returned function
 * to start.
 */
@Composable
private fun rememberHistoryExport(write: suspend (OutputStream) -> Boolean, done: (Boolean) -> Unit): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val written = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openOutputStream(uri)?.use { write(it) } }.getOrNull() == true
            }
            done(written)
        }
    }
    return { launcher.launch(EXPORT_NAME) }
}

/**
 * Offers to export a history file that could not be read in full, once [show] says the history is
 * read, so what it held can be recovered by hand; letting it go removes it. Closed without either,
 * it comes back the next time history opens. [message] tells how an export went.
 */
@Composable
internal fun DamagedHistoryDialog(vm: HistoryViewModel, show: Boolean, message: (Int) -> Unit) {
    val haptics = rememberHaptics()
    val damaged by vm.damaged.collectAsStateWithLifecycle()
    var closed by rememberSaveable { mutableStateOf(false) }
    val export = rememberHistoryExport(write = { vm.exportDamaged(it) }) { done ->
        if (done) vm.forgetDamaged()
        message(if (done) R.string.history_damaged_exported else R.string.history_damaged_export_failed)
    }
    if (!damaged || closed || !show) return
    TonedAlertDialog(
        onDismissRequest = { closed = true },
        icon = R.drawable.ic_warning,
        title = { Text(stringResource(R.string.history_damaged_title)) },
        text = { Text(stringResource(R.string.history_damaged_body)) },
        confirmButton = {
            TextButton(
                onClick = {
                    haptics.tap()
                    closed = true
                    export()
                },
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.history_export)) }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    haptics.tap()
                    closed = true
                    vm.forgetDamaged()
                },
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.history_damaged_discard)) }
        },
    )
}

/**
 * The menu of the top bar's more button, in the grouped expressive style of an entry's menu, opening
 * below the button while [expanded]: importing and exporting, then clearing the history while it is
 * [clearable], apart as the one that destroys. Importing and exporting go to DocumentsUI at once. A
 * file picked for importing is read first, and the history changes only once the dialog that then
 * shows how many entries it holds is confirmed; [messages] tell how the rest went. Composed while the
 * menu is closed too, as a file picked arrives once it has closed.
 */
@Composable
internal fun HistoryMenu(
    vm: HistoryViewModel,
    messages: HistoryMessages,
    expanded: Boolean,
    clearable: Boolean,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    val export = rememberHistoryExport(write = { vm.export(it) }) { done ->
        messages.show(if (done) R.string.history_exported else R.string.history_export_failed)
    }
    val importFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val input = withContext(Dispatchers.IO) { runCatching { context.contentResolver.openInputStream(uri) }.getOrNull() }
            when (val file = input?.let { vm.readImport(it) } ?: ImportFile.Unreadable) {
                is ImportFile.Ready -> vm.show(HistoryDialog.Import(file))
                ImportFile.Unreadable -> messages.show(R.string.history_import_failed)
                ImportFile.Empty -> messages.show(R.string.history_import_empty)
            }
        }
    }
    MenuPopup(expanded = expanded, onDismissRequest = onDismiss) {
        val items = listOf(
            MenuEntry(R.string.history_import, R.drawable.ic_file_open) {
                haptics.tap()
                importFile.launch(IMPORT_TYPES)
            },
            MenuEntry(R.string.history_export, R.drawable.ic_file_export) {
                haptics.tap()
                export()
            },
        )
        val groups = if (clearable) 2 else 1
        DropdownMenuGroup(shapes = MenuDefaults.groupShape(0, groups)) {
            items.forEachIndexed { index, item ->
                MenuRow(item, MenuDefaults.itemShape(index, items.size).shape, onDismiss)
            }
        }
        if (clearable) {
            Spacer(Modifier.height(MenuDefaults.GroupSpacing))
            DropdownMenuGroup(shapes = MenuDefaults.groupShape(1, groups)) {
                MenuRow(
                    MenuEntry(R.string.history_clear, R.drawable.ic_delete_sweep) {
                        haptics.tap()
                        vm.show(HistoryDialog.Clear)
                    },
                    MenuDefaults.itemShape(0, 1).shape,
                    onDismiss,
                    destructive = true,
                )
            }
        }
    }
}

/** The dialog the page shows over its list, if any; [messages] tell how an action went. */
@Composable
internal fun HistoryDialogs(vm: HistoryViewModel, dialog: HistoryDialog?, messages: HistoryMessages) {
    val context = LocalContext.current
    val haptics = rememberHaptics()
    when (val shown = dialog) {
        HistoryDialog.Clear -> TonedAlertDialog(
            onDismissRequest = { vm.show(null) },
            icon = R.drawable.ic_delete_sweep,
            title = { Text(stringResource(R.string.history_clear_title)) },
            text = { Text(stringResource(R.string.history_clear_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        haptics.confirm()
                        vm.clear()
                        messages.show(R.string.history_cleared)
                    },
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.clear)) }
            },
            dismissButton = {
                TextButton(onClick = { haptics.tap(); vm.show(null) }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
        is HistoryDialog.Import -> ImportDialog(
            file = shown.file,
            onDismiss = { vm.show(null) },
            onImport = { replace -> messages.import(shown.file, replace) },
        )
        HistoryDialog.SuggestTiles -> TonedAlertDialog(
            onDismissRequest = { vm.show(null) },
            icon = R.drawable.ic_view_quilt,
            title = { Text(stringResource(R.string.tiles_suggest_title)) },
            text = { Text(stringResource(R.string.tiles_suggest_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        haptics.confirm()
                        vm.useTiles()
                    },
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.tiles_suggest_use)) }
            },
            dismissButton = {
                TextButton(onClick = { haptics.tap(); vm.show(null) }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.tiles_suggest_keep))
                }
            },
        )
        is HistoryDialog.Rename -> RenameDialog(
            current = shown.entry.content.names(context, shown.entry.label).shortTitle,
            onDismiss = { vm.show(null) },
            onRename = { name -> vm.rename(shown.entry, name) },
        )
        is HistoryDialog.NameFavorite -> FavoriteNamingDialog(shown.naming)
        null -> Unit
    }
}

/**
 * Asks how to import [file], read already, telling how many entries it holds: merged into the
 * history or in its place. Nothing changes until [onImport].
 */
@Composable
private fun ImportDialog(file: ImportFile.Ready, onDismiss: () -> Unit, onImport: (replace: Boolean) -> Unit) {
    val haptics = rememberHaptics()
    var replace by rememberSaveable { mutableStateOf(false) }
    val count = file.entries.size
    TonedAlertDialog(
        onDismissRequest = onDismiss,
        icon = R.drawable.ic_file_open,
        title = { Text(stringResource(R.string.history_import_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(pluralStringResource(R.plurals.history_import_body, count, count))
                ConnectedChoice(
                    options = listOf(false, true),
                    selected = replace,
                    label = { if (it) R.string.history_import_replace else R.string.history_import_merge },
                    onSelect = { replace = it },
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    haptics.confirm()
                    onImport(replace)
                },
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.history_import)) }
        },
        dismissButton = {
            TextButton(onClick = { haptics.tap(); onDismiss() }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
