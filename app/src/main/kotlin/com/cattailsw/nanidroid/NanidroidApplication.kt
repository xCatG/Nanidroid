package com.cattailsw.nanidroid

import android.app.Application
import android.content.pm.ApplicationInfo
import android.util.Log
import com.cattailsw.nanidroid.data.PreferencesBootStateStore
import com.cattailsw.nanidroid.data.PreferencesLastGhostStore
import com.cattailsw.nanidroid.engine.BuiltInShiori
import com.cattailsw.nanidroid.engine.NativeShioriHost
import com.cattailsw.nanidroid.ghost.BundledGhostInstall
import com.cattailsw.nanidroid.ghost.BundledGhostRepository
import com.cattailsw.nanidroid.ghost.CachedSurfaceImageLoader
import com.cattailsw.nanidroid.ghost.InstalledGhostRepository
import com.cattailsw.nanidroid.install.GhostImporter
import com.cattailsw.nanidroid.install.ImportAttemptStore
import com.cattailsw.nanidroid.install.ImportCoordinator
import com.cattailsw.nanidroid.install.PrivateFiles
import com.cattailsw.nanidroid.runtime.GhostRuntime
import com.cattailsw.nanidroid.runtime.HostNativePort
import com.cattailsw.nanidroid.space.GhostSpaceCoordinator
import com.cattailsw.nanidroid.space.GhostStorageManager
import com.cattailsw.nanidroid.space.GhostStorageNamespace
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext

class NanidroidApplication : Application() {
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val recovered = CompletableDeferred<Unit>()
    private val namespace = GhostStorageNamespace()
    val bundledGhostRepository: BundledGhostRepository by lazy {
        BundledGhostRepository(
            openAsset = { assets.open("nanidroid.zip") },
            ghostRoot = File(filesDir, "ghost")
        )
    }
    private val bundledInstall by lazy {
        BundledGhostInstall(applicationScope + Dispatchers.IO) {
            recovered.await()
            val privateFiles = PrivateFiles(filesDir)
            privateFiles.validateRoot()
            privateFiles.ensureDirectory(privateFiles.path.resolve("ghost"))
            bundledGhostRepository.ensureInstalled()
        }
    }
    val installedGhostRepository: InstalledGhostRepository by lazy {
        InstalledGhostRepository(File(filesDir, "ghost"))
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
            surfaceImageLoader::evictDirectory, namespace, awaitRecovery = { recovered.await() }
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
            try {
                recover("abandoned ghost imports") { ghostImporter.recoverAbandonedAttempts() }
                recover("interrupted ghost removals") { ghostStorageManager.recoverInterruptedRemovals() }
            } finally {
                recovered.complete(Unit)
            }
            recover("selected ghost") { runtime.refreshSelectedGhost() }
        }
    }

    private suspend fun recover(description: String, action: suspend () -> Unit) {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e("NanidroidApplication", "Unable to recover $description", error)
        }
    }

    val runtime: GhostRuntime by lazy {
        GhostRuntime(
            loadGhost = {
                withContext(Dispatchers.IO) {
                    bundledGhostRepository.load(bundledInstall.await(), resources.configuration.locales[0])
                }
            },
            engineFactory = { BuiltInShiori(it.content) },
            bundledEngineFactory = {
                BuiltInShiori.bundled(
                    it.content,
                    applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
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
