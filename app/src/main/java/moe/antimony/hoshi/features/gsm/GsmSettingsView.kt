package moe.antimony.hoshi.features.gsm

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.DateFormat
import java.util.Date
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.settings.SettingsDetailScaffold
import moe.antimony.hoshi.features.statistics.StatisticsLifecycleReloader
import moe.antimony.hoshi.ui.ErrorDetailsText
import moe.antimony.hoshi.ui.HoshiAlertDialog as AlertDialog
import moe.antimony.hoshi.ui.HoshiButton
import moe.antimony.hoshi.ui.asString
import moe.antimony.hoshi.ui.hoshiOutlinedTextFieldColors
import moe.antimony.hoshi.ui.theme.hoshiContainerBorder
import moe.antimony.hoshi.ui.theme.hoshiSurfaces

@Composable
internal fun GsmSettingsView(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: GsmSettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner, viewModel) {
        val observer = StatisticsLifecycleReloader(viewModel::reloadStatus)
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val exportCsvLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv"),
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.exportCsv(uri)
        }
    }

    SettingsDetailScaffold(
        state = state.loadState,
        title = stringResource(R.string.gsm_title),
        onClose = onClose,
        modifier = modifier,
        onRetry = viewModel::retryLoad,
    ) { innerPadding, values ->
        GsmSettingsContent(
            settings = values.settings,
            status = values.status,
            state = state,
            onToggleEnabled = viewModel::setEnabled,
            onToggleAutoSyncOnClose = viewModel::setAutoSyncOnClose,
            onToggleAutoSyncOnStartup = viewModel::setAutoSyncOnStartup,
            onUrlChanged = viewModel::onUrlChanged,
            onSaveUrl = viewModel::saveUrl,
            onTestConnection = viewModel::testConnection,
            onSyncNow = viewModel::syncNow,
            onExportCsv = { exportCsvLauncher.launch(GSM_EXPORT_DEFAULT_FILENAME) },
            onStartReread = viewModel::startReread,
            contentPadding = innerPadding,
        )
    }

    state.error?.let { error ->
        AlertDialog(
            onDismissRequest = viewModel::dismissError,
            title = { Text(stringResource(R.string.dialog_error_title)) },
            text = { ErrorDetailsText(error.asString()) },
            confirmButton = {
                TextButton(onClick = viewModel::dismissError) {
                    Text(stringResource(R.string.action_ok))
                }
            },
        )
    }
}

@Composable
private fun GsmSettingsContent(
    settings: GsmSettings,
    status: GsmStatus,
    state: GsmSettingsUiState,
    onToggleEnabled: (Boolean) -> Unit,
    onToggleAutoSyncOnClose: (Boolean) -> Unit,
    onToggleAutoSyncOnStartup: (Boolean) -> Unit,
    onUrlChanged: (String) -> Unit,
    onSaveUrl: () -> Unit,
    onTestConnection: () -> Unit,
    onSyncNow: () -> Unit,
    onExportCsv: () -> Unit,
    onStartReread: (GsmBookSummary) -> Unit,
    contentPadding: PaddingValues,
) {
    val locale = LocalConfiguration.current.locales[0]
    val lastSyncedText = remember(status.lastSyncedAt, locale) {
        status.lastSyncedAt?.let { secs ->
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale)
                .format(Date(secs * 1000L))
        }
    }
    var pendingRereadBook by remember { mutableStateOf<GsmBookSummary?>(null) }
    val colorScheme = MaterialTheme.colorScheme

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .consumeWindowInsets(contentPadding)
            .imePadding(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        item(key = "tracking") {
            GsmSettingsSection(
                title = stringResource(R.string.gsm_section_tracking),
                footer = stringResource(R.string.gsm_enable_tracking_hint),
            ) {
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = { Text(stringResource(R.string.gsm_enable_tracking)) },
                    trailingContent = {
                        Switch(
                            checked = settings.enabled,
                            onCheckedChange = onToggleEnabled,
                        )
                    },
                )
            }
        }

        item(key = "connection") {
            GsmSettingsSection(
                title = stringResource(R.string.gsm_section_connection),
                footer = stringResource(R.string.gsm_server_url_hint),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedTextField(
                        value = state.urlInput,
                        onValueChange = onUrlChanged,
                        label = { Text(stringResource(R.string.gsm_server_url_label)) },
                        placeholder = { Text(stringResource(R.string.gsm_server_url_placeholder)) },
                        isError = state.urlError != null,
                        supportingText = state.urlError?.let { error ->
                            { Text(error.asString()) }
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(onDone = { onSaveUrl() }),
                        colors = hoshiOutlinedTextFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        HoshiButton(
                            onClick = onSaveUrl,
                            enabled = state.urlInputDirty && !state.isTesting && !state.isSyncing,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.action_save))
                        }
                        OutlinedButton(
                            onClick = onTestConnection,
                            enabled = !state.isTesting && !state.isSyncing,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.gsm_test_connection))
                        }
                    }
                    state.connectionMessage?.let { message ->
                        Text(
                            text = message.asString(),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (state.connectionSucceeded == false) {
                                colorScheme.error
                            } else {
                                colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
                GsmSettingsDivider()
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = { Text(stringResource(R.string.gsm_auto_sync_on_close)) },
                    trailingContent = {
                        Switch(
                            checked = settings.autoSyncOnClose,
                            onCheckedChange = onToggleAutoSyncOnClose,
                        )
                    },
                )
                GsmSettingsDivider()
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = { Text(stringResource(R.string.gsm_auto_sync_on_startup)) },
                    trailingContent = {
                        Switch(
                            checked = settings.autoSyncOnStartup,
                            onCheckedChange = onToggleAutoSyncOnStartup,
                        )
                    },
                )
            }
        }

        item(key = "queue") {
            GsmSettingsSection(title = stringResource(R.string.gsm_section_queue)) {
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = {
                        Text(
                            stringResource(
                                R.string.gsm_queue_summary,
                                status.pendingCount,
                                status.syncedCount,
                            ),
                        )
                    },
                    supportingContent = lastSyncedText?.let { formatted ->
                        { Text(stringResource(R.string.gsm_last_synced, formatted)) }
                    },
                )
                GsmSettingsDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        HoshiButton(
                            onClick = onSyncNow,
                            enabled = !state.isSyncing && !state.isTesting,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.sync_now))
                        }
                        OutlinedButton(
                            onClick = onExportCsv,
                            enabled = !state.isExporting && (status.pendingCount + status.syncedCount > 0),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.gsm_export_csv))
                        }
                    }
                    state.syncMessage?.let { message ->
                        Text(
                            text = message.asString(),
                            style = MaterialTheme.typography.bodySmall,
                            color = colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        if (status.books.isNotEmpty()) {
            item(key = "books") {
                GsmSettingsSection(title = stringResource(R.string.gsm_section_books)) {
                    status.books.forEachIndexed { index, book ->
                        if (index > 0) GsmSettingsDivider()
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            headlineContent = {
                                Text(
                                    text = book.bookTitle,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            supportingContent = {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        stringResource(
                                            R.string.gsm_book_summary,
                                            book.rereadCycle,
                                            book.pendingCount,
                                            book.syncedCount,
                                        ),
                                    )
                                    val syncedName = book.syncedTitle
                                    if (syncedName != null && syncedName != book.bookTitle) {
                                        Text(
                                            text = stringResource(R.string.gsm_book_synced_name, syncedName),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            },
                            trailingContent = {
                                TextButton(
                                    onClick = { pendingRereadBook = book },
                                    enabled = state.rereadWorkingFolder == null,
                                ) {
                                    Text(stringResource(R.string.gsm_reread_action))
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    pendingRereadBook?.let { book ->
        AlertDialog(
            onDismissRequest = { pendingRereadBook = null },
            title = { Text(stringResource(R.string.gsm_reread_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.gsm_reread_confirm_message,
                        book.rereadCycle + 1,
                        book.bookTitle,
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingRereadBook = null
                        onStartReread(book)
                    },
                ) {
                    Text(stringResource(R.string.action_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRereadBook = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun GsmSettingsSection(
    title: String? = null,
    footer: String? = null,
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        title?.let {
            Text(
                text = it,
                modifier = Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = hoshiSurfaces.group,
            border = hoshiContainerBorder(),
            tonalElevation = 0.dp,
        ) {
            Column(content = { content() })
        }
        footer?.let {
            Text(
                text = it,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
    }
}

@Composable
private fun GsmSettingsDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}

private const val GSM_EXPORT_DEFAULT_FILENAME = "hoshi-gsm-export.csv"
