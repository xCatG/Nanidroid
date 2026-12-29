package com.cattailsw.nanidroid

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import com.cattailsw.nanidroid.data.PreferencesBootStateStore
import com.cattailsw.nanidroid.data.PreferencesLastGhostStore
import com.cattailsw.nanidroid.engine.BuiltInShiori
import com.cattailsw.nanidroid.engine.NativeShioriHost
import com.cattailsw.nanidroid.ghost.BuiltInDictionaryLocale
import com.cattailsw.nanidroid.ghost.BundledGhostInstall
import com.cattailsw.nanidroid.ghost.BundledGhostRepository
import com.cattailsw.nanidroid.ghost.CachedSurfaceImageLoader
import com.cattailsw.nanidroid.ghost.GhostLayout
import com.cattailsw.nanidroid.ghost.InstalledGhostRepository
import com.cattailsw.nanidroid.install.GhostImporter
import com.cattailsw.nanidroid.install.ImportAttemptStore
import com.cattailsw.nanidroid.install.ImportCoordinator
import com.cattailsw.nanidroid.install.PrivateFiles
import com.cattailsw.nanidroid.llm.GhostHelpClassifier
import com.cattailsw.nanidroid.llm.GhostLlmBackend
import com.cattailsw.nanidroid.llm.NanoGhostLlmBackend
import com.cattailsw.nanidroid.runtime.GhostRuntime
import com.cattailsw.nanidroid.runtime.HostNativePort
import com.cattailsw.nanidroid.space.GhostSpaceCoordinator
import com.cattailsw.nanidroid.space.GhostStorageManager
import com.cattailsw.nanidroid.space.GhostStorageNamespace
import com.cattailsw.nanidroid.util.bestEffort
import java.nio.file.Path
import java.util.Locale
import java.util.logging.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext

class NanidroidApplication : Application() {
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val ghostLlmBackend: GhostLlmBackend by lazy { NanoGhostLlmBackend() }
    private val helpClassifier by lazy { GhostHelpClassifier(ghostLlmBackend) }
    private val recovered = CompletableDeferred<Unit>()
    private val namespace = GhostStorageNamespace()
    private val logger = Logger.getLogger(NanidroidApplication::class.java.name)
    val bundledGhostRepository: BundledGhostRepository by lazy {
        BundledGhostRepository(
            openAsset = { assets.open("nanidroid.zip") },
            ghostRoot = GhostLayout.ghostRoot(filesDir)
        )
    }
    private val bundledInstall by lazy {
        BundledGhostInstall(applicationScope + Dispatchers.IO) {
            recovered.await()
            val privateFiles = PrivateFiles(filesDir)
            privateFiles.validateRoot()
            privateFiles.ensureDirectory(privateFiles.ghostRoot)
            bundledGhostRepository.ensureInstalled()
        }
    }
    val installedGhostRepository: InstalledGhostRepository by lazy {
        InstalledGhostRepository(GhostLayout.ghostRoot(filesDir))
    }
    val surfaceImageLoader by lazy { CachedSurfaceImageLoader() }
    private val bootState by lazy {
        PreferencesBootStateStore(getSharedPreferences("boot_state", MODE_PRIVATE))
    }
    private val lastGhostStore by lazy {
        PreferencesLastGhostStore(getSharedPreferences("last_ghost", MODE_PRIVATE))
    }
    val ghostStorageManager by lazy {
        GhostStorageManager(
            filesDir, installedGhostRepository, { bundledInstall.await() }, lastGhostStore, bootState,
            surfaceImageLoader::evictDirectory, namespace, awaitRecovery = { recovered.await() },
            cleanupScope = applicationScope + Dispatchers.IO
        )
    }
    val ghostSpaceCoordinator by lazy { GhostSpaceCoordinator(ghostStorageManager, runtime, importCoordinator) }
    val ghostImporter by lazy {
        GhostImporter(filesDir, namespace = namespace, awaitRecovery = { recovered.await() })
    }
    val importCoordinator by lazy { ImportCoordinator(ghostImporter, runtime, applicationScope) }
    val importAttemptStore by lazy {
        ImportAttemptStore.fromPreferences(getSharedPreferences("import_attempt", MODE_PRIVATE))
    }
    override fun onCreate() {
        super.onCreate()
        applicationScope.launch {
            var toSweep = emptyList<Path>()
            try {
                bestEffort(logger, "Unable to recover abandoned ghost imports") {
                    ghostImporter.recoverAbandonedAttempts()
                }
                bestEffort(logger, "Unable to reconcile interrupted ghost removals") {
                    toSweep = ghostStorageManager.reconcileInterruptedRemovals()
                }
            } finally {
                recovered.complete(Unit)
            }
            bestEffort(logger, "Unable to recover selected ghost") {
                runtime.refreshSelectedGhost()
            }
            if (toSweep.isNotEmpty()) {
                launch(Dispatchers.IO) {
                    bestEffort(logger, "Unable to sweep interrupted ghost removals") {
                        ghostStorageManager.sweepReconciledRemovals(toSweep)
                    }
                }
            }
        }
    }

    private fun bundledHelpPrompt(): BuiltInShiori.HelpPrompt {
        // These choices appear inside the dialogue, which defaults to Japanese for unsupported locales.
        val language = BuiltInDictionaryLocale.bundledFolder(resources.configuration.locales[0])
        val dialogue = createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(language)) })
        return BuiltInShiori.HelpPrompt(
            askLabel = dialogue.getString(R.string.ghost_help_ask),
            openGhostsLabel = dialogue.getString(R.string.ghost_help_open_ghosts),
            classify = { helpClassifier.classify(it) }
        )
    }

    val runtime: GhostRuntime by lazy {
        GhostRuntime(
            loadGhost = {
                withContext(Dispatchers.IO) {
                    val root = bundledInstall.await()
                    val locale = resources.configuration.locales[0]
                    bundledGhostRepository.load(root, locale).copy(
                        wardrobeScripts = bundledGhostRepository.wardrobeScripts(root, locale)
                    )
                }
            },
            engineFactory = { BuiltInShiori(it.content) },
            bundledEngineFactory = { ghost ->
                val wardrobe = ghost.wardrobeScripts?.let { scripts ->
                    val prefs = getSharedPreferences("bundled_outfit", MODE_PRIVATE)
                    BuiltInShiori.Wardrobe(scripts, prefs.getString("outfit", null)) { outfit ->
                        prefs.edit().putString("outfit", outfit).apply()
                    }
                }
                BuiltInShiori.bundled(
                    ghost.content,
                    debugToolsEnabled = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
                    helpPrompt = bundledHelpPrompt(),
                    wardrobe = wardrobe
                )
            },
            bootState = bootState,
            scope = applicationScope,
            installedGhosts = installedGhostRepository,
            lastGhostStore = lastGhostStore,
            nativeHost = HostNativePort(NativeShioriHost.process)
        )
    }
}
