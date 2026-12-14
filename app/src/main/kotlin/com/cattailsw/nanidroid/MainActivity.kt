package com.cattailsw.nanidroid

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.lifecycleScope
import com.cattailsw.nanidroid.runtime.StageState
import com.cattailsw.nanidroid.ui.ActivityImportPicker
import com.cattailsw.nanidroid.ui.BalloonLinks
import com.cattailsw.nanidroid.ui.GhostStage
import com.cattailsw.nanidroid.ui.NanidroidTheme
import com.cattailsw.nanidroid.ui.Notice
import com.cattailsw.nanidroid.ui.NoticeCatalog
import com.cattailsw.nanidroid.ui.StageViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val characterInteractionActive = mutableStateOf(false)
    private val importPicker = ActivityImportPicker(
        activity = this,
        onStartHost = { viewModel.onImportActivityStart(it) },
        onSetStarted = { host, started -> viewModel.setImportActivityStarted(host, started) },
        onStopNotChangingConfig = { viewModel.cancelImport() },
        onSubmitResult = { viewModel.submitPickerResult(it) }
    )
    private val viewModel: StageViewModel by viewModels {
        val app = application as NanidroidApplication
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(
                modelClass: Class<T>,
                extras: androidx.lifecycle.viewmodel.CreationExtras
            ): T =
                StageViewModel(
                    app.runtime, app.importCoordinator, extras.createSavedStateHandle(),
                    app.importAttemptStore, app.ghostLlmBackend
                ) as T
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val installedVersionName = packageManager.getPackageInfo(packageName, 0).versionName ?: "Unknown"
        val loadedNotices = mutableStateOf<List<Notice>>(emptyList())
        lifecycleScope.launch {
            loadedNotices.value = withContext(Dispatchers.IO) {
                runCatching { NoticeCatalog.load(assets) }.getOrElse { error ->
                    listOf(Notice("Notices unavailable", error.message ?: "Unable to read bundled notices"))
                }
            }
        }
        enableEdgeToEdge()
        lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> {
                        viewModel.setResumed(true)
                        characterInteractionActive.value = true
                    }
                    Lifecycle.Event.ON_PAUSE -> {
                        characterInteractionActive.value = false
                        viewModel.setResumed(false)
                    }
                    else -> Unit
                }
            }
        )
        lifecycleScope.launch { viewModel.start(resources.configuration.locales[0].toLanguageTag()) }
        setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()
            val importState by viewModel.importState.collectAsStateWithLifecycle()
            val interrupted by viewModel.importInterrupted.collectAsStateWithLifecycle()
            val importForeignBusy by viewModel.importForeignBusy.collectAsStateWithLifecycle()
            var linkError by remember { mutableStateOf<String?>(null) }
            BackHandler(state !is StageState.Finished) { viewModel.close() }
            LaunchedEffect(state) { if (state is StageState.Finished) finish() }
            LaunchedEffect((state as? StageState.Ready)?.dialogueToken) { linkError = null }
            NanidroidTheme {
                GhostStage(
                    state = state, imageLoader = imageLoader,
                    chat = viewModel.chat,
                    onClaimHostUiRequest = viewModel::claimHostUiRequest,
                    versionName = installedVersionName,
                    notices = loadedNotices.value,
                    interactionActive = characterInteractionActive.value,
                    onSelectGhost = viewModel::selectGhost,
                    onConfirmSwitch = viewModel::confirmSwitch,
                    onDismissSwitch = viewModel::dismissSwitch,
                    onCharacterMoveCancel = viewModel::cancelMove,
                    onCharacterClickResolved = viewModel::click,
                    onCharacterDoubleClickResolved = viewModel::doubleClick,
                    onCharacterMoveResolved = viewModel::move,
                    importState = importState,
                    onImport = { viewModel.launchImport { importPicker.launch() } },
                    onCancelImport = viewModel::cancelImport,
                    onClose = viewModel::close,
                    onAcknowledgeImport = viewModel::acknowledgeImport,
                    importInterrupted = interrupted,
                    onDismissInterrupted = viewModel::dismissInterrupted,
                    onChoose = viewModel::choose,
                    onSubmitInput = viewModel::submitInput,
                    onCancelInput = viewModel::cancelInput,
                    isFarewellInput = viewModel::isFarewellInput,
                    onOpenLink = { token, url ->
                        linkError = BalloonLinks.open(token, url, viewModel::isCurrentDialogue) { safeUrl ->
                            val uri = Uri.parse(safeUrl)
                            val action = if (uri.scheme.equals("mailto", ignoreCase = true))
                                Intent.ACTION_SENDTO else Intent.ACTION_VIEW
                            startActivity(Intent(action, uri))
                        }
                    },
                    linkError = linkError,
                    importForeignBusy = importForeignBusy
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        importPicker.onStart()
    }

    override fun onStop() {
        if (!isChangingConfigurations) viewModel.onHostStop()
        importPicker.onStop(isChangingConfigurations)
        super.onStop()
    }

    private val imageLoader get() = (application as NanidroidApplication).surfaceImageLoader
}
