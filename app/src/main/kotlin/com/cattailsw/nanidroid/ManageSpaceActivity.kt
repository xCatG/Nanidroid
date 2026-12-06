package com.cattailsw.nanidroid

import android.app.ActivityManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.CreationExtras
import com.cattailsw.nanidroid.space.ClearAllDataPort
import com.cattailsw.nanidroid.space.ManageSpaceAction
import com.cattailsw.nanidroid.ui.ManageSpaceScreen
import com.cattailsw.nanidroid.ui.ManageSpaceViewModel
import com.cattailsw.nanidroid.ui.NanidroidTheme
import java.io.IOException
import kotlinx.coroutines.launch

class ManageSpaceActivity : ComponentActivity() {
    private val importHost = Any()
    private var stoppedOnce = false

    private val documentPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val resolver = application.contentResolver
        viewModel.submitPickerResult(
            uri?.let { selected ->
                {
                    if (selected.scheme != "content") throw IOException("Unsupported document URI")
                    resolver.openInputStream(selected) ?: throw IOException("Unable to read document")
                }
            }
        )
    }

    private val viewModel: ManageSpaceViewModel by viewModels {
        val app = application as NanidroidApplication
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(
                modelClass: Class<T>,
                extras: CreationExtras
            ): T = ManageSpaceViewModel(
                ghostSpaceCoordinator = app.ghostSpaceCoordinator,
                importCoordinator = app.importCoordinator,
                applicationScope = app.applicationScope,
                clearAllData = ClearAllDataPort {
                    app.getSystemService(ActivityManager::class.java)?.clearApplicationUserData() == true
                },
                saved = extras.createSavedStateHandle(),
                attempts = app.importAttemptStore
            ) as T
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.pickerEvents.collect {
                    viewModel.launchImport { documentPicker.launch(arrayOf("*/*")) }
                }
            }
        }
        setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()
            val importInterrupted by viewModel.importInterrupted.collectAsStateWithLifecycle()
            NanidroidTheme {
                ManageSpaceScreen(
                    state = state,
                    importInterrupted = importInterrupted,
                    onAction = viewModel::dispatch,
                    onDismissInterrupted = viewModel::dismissInterrupted,
                    onNavigateUp = { finish() }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.onImportActivityStart(importHost)
        if (stoppedOnce) {
            stoppedOnce = false
            viewModel.dispatch(ManageSpaceAction.Refresh)
        }
    }

    override fun onStop() {
        stoppedOnce = !isChangingConfigurations
        viewModel.setImportActivityStarted(importHost, false)
        if (!isChangingConfigurations) viewModel.cancelRunningOnStop()
        super.onStop()
    }
}
