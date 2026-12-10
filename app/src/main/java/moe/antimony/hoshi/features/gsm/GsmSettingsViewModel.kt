package moe.antimony.hoshi.features.gsm

import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.features.settings.SettingsLoadState
import moe.antimony.hoshi.features.settings.map
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.withErrorDetails

internal data class GsmSettingsValues(
    val settings: GsmSettings,
    val status: GsmStatus,
)

internal data class GsmSettingsUiState(
    val preferences: SettingsLoadState<GsmSettings> = SettingsLoadState.Loading,
    val statusState: SettingsLoadState<GsmStatus> = SettingsLoadState.Loading,
    val urlInput: String = "",
    val urlInputDirty: Boolean = false,
    val urlError: UiText? = null,
    val connectionMessage: UiText? = null,
    val connectionSucceeded: Boolean? = null,
    val syncMessage: UiText? = null,
    val isTesting: Boolean = false,
    val isSyncing: Boolean = false,
    val isExporting: Boolean = false,
    val rereadWorkingFolder: String? = null,
    val error: UiText? = null,
) {
    val loadState: SettingsLoadState<GsmSettingsValues>
        get() {
            val currentPreferences = preferences
            val currentStatus = statusState
            return when {
                currentPreferences is SettingsLoadState.Failed -> currentPreferences
                currentStatus is SettingsLoadState.Failed -> currentStatus
                currentPreferences is SettingsLoadState.Loaded -> currentStatus.map { status ->
                    GsmSettingsValues(
                        settings = currentPreferences.value,
                        status = status,
                    )
                }
                else -> SettingsLoadState.Loading
            }
        }
}

@HiltViewModel
internal class GsmSettingsViewModel @Inject constructor(
    private val settingsRepository: GsmSettingsRepository,
    private val gsmRepository: GsmRepository,
    private val contentResolver: ContentResolver,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val _uiState = MutableStateFlow(GsmSettingsUiState())
    val uiState = _uiState.asStateFlow()

    private var settingsJob: Job? = null
    private var changesJob: Job? = null
    private var statusJob: Job? = null
    private var statusGeneration = 0

    init {
        retryLoad()
    }

    fun retryLoad() {
        settingsJob?.cancel()
        changesJob?.cancel()
        _uiState.update {
            it.copy(
                preferences = SettingsLoadState.Loading,
                statusState = SettingsLoadState.Loading,
            )
        }
        settingsJob = viewModelScope.launch {
            try {
                settingsRepository.settings.collect { settings ->
                    _uiState.update { current ->
                        current.copy(
                            preferences = SettingsLoadState.Loaded(settings),
                            urlInput = if (current.urlInputDirty) current.urlInput else settings.baseUrl,
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update {
                    it.copy(
                        preferences = SettingsLoadState.Failed(
                            UiText.Resource(R.string.settings_load_failed).withErrorDetails(error),
                        ),
                    )
                }
            }
        }
        reloadStatus()
        changesJob = viewModelScope.launch {
            gsmRepository.changes.drop(1).collect {
                reloadStatus()
            }
        }
    }

    fun reloadStatus() {
        val request = ++statusGeneration
        statusJob?.cancel()
        statusJob = viewModelScope.launch {
            try {
                val status = gsmRepository.status()
                if (request == statusGeneration) {
                    _uiState.update { it.copy(statusState = SettingsLoadState.Loaded(status)) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (request == statusGeneration) {
                    if (_uiState.value.statusState is SettingsLoadState.Loaded) {
                        showOperationError(R.string.gsm_operation_failed, error)
                    } else {
                        _uiState.update {
                            it.copy(
                                statusState = SettingsLoadState.Failed(
                                    UiText.Resource(R.string.settings_load_failed).withErrorDetails(error),
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        updateSettings { it.copy(enabled = enabled) }
    }

    fun setAutoSyncOnClose(enabled: Boolean) {
        updateSettings { it.copy(autoSyncOnClose = enabled) }
    }

    fun setAutoSyncOnStartup(enabled: Boolean) {
        updateSettings { it.copy(autoSyncOnStartup = enabled) }
    }

    fun onUrlChanged(raw: String) {
        _uiState.update {
            it.copy(
                urlInput = raw,
                urlInputDirty = true,
                urlError = null,
                connectionMessage = null,
                connectionSucceeded = null,
            )
        }
    }

    fun saveUrl() {
        val raw = _uiState.value.urlInput
        if (raw.trim().isEmpty()) {
            viewModelScope.launch {
                try {
                    settingsRepository.update { it.copy(baseUrl = "") }
                    _uiState.update {
                        it.copy(
                            urlInput = "",
                            urlInputDirty = false,
                            urlError = null,
                            connectionMessage = null,
                            connectionSucceeded = null,
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    showOperationError(R.string.gsm_operation_failed, error)
                }
            }
            return
        }

        when (val validation = GsmUrlValidator.validate(raw)) {
            is GsmUrlValidationResult.Invalid -> {
                _uiState.update {
                    it.copy(
                        urlError = validation.error.uiText,
                        connectionMessage = null,
                        connectionSucceeded = null,
                    )
                }
            }
            is GsmUrlValidationResult.Valid -> {
                viewModelScope.launch {
                    try {
                        settingsRepository.update { it.copy(baseUrl = validation.baseUrl) }
                        _uiState.update {
                            it.copy(
                                urlInput = validation.baseUrl,
                                urlInputDirty = false,
                                urlError = null,
                                connectionMessage = null,
                                connectionSucceeded = null,
                            )
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        showOperationError(R.string.gsm_operation_failed, error)
                    }
                }
            }
        }
    }

    fun testConnection() {
        if (_uiState.value.isTesting) return
        when (val validation = GsmUrlValidator.validate(_uiState.value.urlInput)) {
            is GsmUrlValidationResult.Invalid -> {
                _uiState.update {
                    it.copy(
                        urlError = validation.error.uiText,
                        connectionMessage = null,
                        connectionSucceeded = null,
                    )
                }
            }
            is GsmUrlValidationResult.Valid -> {
                _uiState.update {
                    it.copy(
                        isTesting = true,
                        urlError = null,
                        connectionMessage = null,
                        connectionSucceeded = null,
                    )
                }
                viewModelScope.launch {
                    try {
                        persistValidatedUrlIfNeeded(validation.baseUrl)
                        gsmRepository.ping(validation.baseUrl)
                        _uiState.update {
                            it.copy(
                                connectionSucceeded = true,
                                connectionMessage = UiText.Resource(R.string.gsm_connection_ok),
                            )
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        _uiState.update {
                            it.copy(
                                connectionSucceeded = false,
                                connectionMessage = UiText.Resource(R.string.gsm_connection_failed)
                                    .withErrorDetails(error),
                            )
                        }
                    } finally {
                        _uiState.update { it.copy(isTesting = false) }
                    }
                }
            }
        }
    }

    fun syncNow() {
        if (_uiState.value.isSyncing) return
        when (val validation = GsmUrlValidator.validate(_uiState.value.urlInput)) {
            is GsmUrlValidationResult.Invalid -> {
                _uiState.update { it.copy(urlError = validation.error.uiText) }
            }
            is GsmUrlValidationResult.Valid -> {
                _uiState.update {
                    it.copy(
                        isSyncing = true,
                        urlError = null,
                        syncMessage = null,
                    )
                }
                viewModelScope.launch {
                    try {
                        persistValidatedUrlIfNeeded(validation.baseUrl)
                        val result = gsmRepository.syncPending(validation.baseUrl)
                        val message = when {
                            result.uploaded == 0 && result.pendingRemaining == 0 ->
                                UiText.Resource(R.string.gsm_sync_none_pending)
                            result.warningCount > 0 ->
                                UiText.Joined(
                                    listOf(
                                        UiText.Resource(
                                            R.string.gsm_sync_success_with_warnings,
                                            result.importedCount,
                                            result.warningCount,
                                        ),
                                    ) + result.warnings.map(UiText::Literal),
                                )
                            else ->
                                UiText.Resource(R.string.gsm_sync_success, result.importedCount)
                        }
                        _uiState.update { it.copy(syncMessage = message) }
                        reloadStatus()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        showOperationError(R.string.gsm_sync_failed, error)
                    } finally {
                        _uiState.update { it.copy(isSyncing = false) }
                    }
                }
            }
        }
    }

    fun exportCsv(uri: Uri) {
        if (_uiState.value.isExporting) return
        _uiState.update { it.copy(isExporting = true, syncMessage = null) }
        viewModelScope.launch {
            try {
                val exportedCount = withContext(ioDispatcher) {
                    val stream = contentResolver.openOutputStream(uri)
                        ?: error("Unable to open CSV export destination.")
                    gsmRepository.exportCsv(stream, onlyUnsynced = false)
                }
                _uiState.update {
                    it.copy(syncMessage = UiText.Resource(R.string.gsm_export_success, exportedCount))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                showOperationError(R.string.gsm_export_failed, error)
            } finally {
                _uiState.update { it.copy(isExporting = false) }
            }
        }
    }

    fun startReread(book: GsmBookSummary) {
        if (_uiState.value.rereadWorkingFolder != null) return
        _uiState.update { it.copy(rereadWorkingFolder = book.bookFolder) }
        viewModelScope.launch {
            try {
                gsmRepository.startReread(
                    bookFolder = book.bookFolder,
                    bookTitle = book.bookTitle,
                    onlyIfHasLines = false,
                )
                reloadStatus()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                showOperationError(R.string.gsm_operation_failed, error)
            } finally {
                _uiState.update { it.copy(rereadWorkingFolder = null) }
            }
        }
    }

    fun dismissError() {
        _uiState.update { it.copy(error = null) }
    }

    private suspend fun persistValidatedUrlIfNeeded(validatedUrl: String) {
        val currentSaved = (_uiState.value.preferences as? SettingsLoadState.Loaded)?.value?.baseUrl
        if (currentSaved != validatedUrl) {
            settingsRepository.update { it.copy(baseUrl = validatedUrl) }
        }
        _uiState.update {
            it.copy(
                urlInput = validatedUrl,
                urlInputDirty = false,
                urlError = null,
            )
        }
    }

    private fun updateSettings(transform: (GsmSettings) -> GsmSettings) {
        if (_uiState.value.loadState !is SettingsLoadState.Loaded) return
        viewModelScope.launch {
            try {
                settingsRepository.update(transform)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                showOperationError(R.string.gsm_operation_failed, error)
            }
        }
    }

    private fun showOperationError(summaryRes: Int, error: Throwable) {
        _uiState.update { it.copy(error = UiText.Resource(summaryRes).withErrorDetails(error)) }
    }
}
