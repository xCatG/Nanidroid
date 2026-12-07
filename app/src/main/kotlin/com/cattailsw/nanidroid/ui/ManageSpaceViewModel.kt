package com.cattailsw.nanidroid.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cattailsw.nanidroid.install.ImportAttemptStore
import com.cattailsw.nanidroid.install.ImportCoordinator
import com.cattailsw.nanidroid.install.ImportOrigin
import com.cattailsw.nanidroid.install.ImportPickerController
import com.cattailsw.nanidroid.space.ClearAllDataPort
import com.cattailsw.nanidroid.space.GhostSpaceCoordinator
import com.cattailsw.nanidroid.space.ImportPickerPort
import com.cattailsw.nanidroid.space.ManageSpaceAction
import com.cattailsw.nanidroid.space.ManageSpaceState
import com.cattailsw.nanidroid.space.ManageSpaceStore
import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow

class ManageSpaceViewModel(
    ghostSpaceCoordinator: GhostSpaceCoordinator,
    importCoordinator: ImportCoordinator,
    applicationScope: CoroutineScope,
    clearAllData: ClearAllDataPort,
    saved: SavedStateHandle = SavedStateHandle(),
    attempts: ImportAttemptStore? = null
) : ViewModel() {
    private val pickerRequests = Channel<Unit>(Channel.BUFFERED)
    val pickerEvents: Flow<Unit> = pickerRequests.receiveAsFlow()

    private val picker = ImportPickerController(
        origin = ImportOrigin.MANAGE_SPACE,
        coordinator = importCoordinator,
        saved = saved,
        attempts = attempts,
        scope = viewModelScope
    )

    private val store = ManageSpaceStore(
        coordinator = ghostSpaceCoordinator,
        importCoordinator = importCoordinator,
        applicationScope = applicationScope,
        importPicker = ImportPickerPort { pickerRequests.trySend(Unit) },
        clearAllDataPort = clearAllData,
        observationScope = viewModelScope,
        ownsAttempt = picker::ownsAttempt,
        ownedAttempt = picker.ownedAttempt
    )

    val state: StateFlow<ManageSpaceState> = store.state
    val importInterrupted: StateFlow<Boolean> = picker.interrupted

    fun dispatch(action: ManageSpaceAction): Boolean = store.dispatch(action)
    fun onImportActivityStart(host: Any) = picker.onActivityStart(host)
    fun setImportActivityStarted(host: Any, started: Boolean) = picker.setActivityStarted(host, started)
    fun beginPicking(): String? = picker.beginPicking()
    fun launchImport(launchPicker: () -> Unit) = picker.launchImport(launchPicker)
    fun submitPickerResult(openSource: (() -> InputStream)?) = picker.submitPickerResult(openSource)
    fun cancelRunningOnStop() = picker.cancelRunningOnStop()
    fun dismissInterrupted() = picker.dismissInterrupted()

    override fun onCleared() {
        picker.discardOwnedAttempt()
        super.onCleared()
    }
}
