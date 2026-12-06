package com.cattailsw.nanidroid

import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cattailsw.nanidroid.data.PreferencesBootStateStore
import com.cattailsw.nanidroid.data.PreferencesLastGhostStore
import com.cattailsw.nanidroid.runtime.BUNDLED_GHOST_ID
import com.cattailsw.nanidroid.runtime.StageState
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ManageSpaceActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun manifestDeclaresNonExportedManageSpaceActivity() {
        val context = ApplicationProvider.getApplicationContext<NanidroidApplication>()
        val pm = context.packageManager
        val appInfo = pm.getApplicationInfo(context.packageName, 0)
        assertEquals(ManageSpaceActivity::class.java.name, appInfo.manageSpaceActivityName)

        val activityInfo = pm.getActivityInfo(
            ComponentName(context, ManageSpaceActivity::class.java),
            0
        )
        assertFalse(activityInfo.exported)
        assertEquals(ActivityInfo.LAUNCH_MULTIPLE, activityInfo.launchMode)
        assertTrue(activityInfo.taskAffinity.isNullOrEmpty())
    }

    @Test fun coldLaunchShowsBundledWithoutRemoveAndCancelsImportedRemoval() {
        val app = ApplicationProvider.getApplicationContext<NanidroidApplication>()
        val previousSelection = PreferencesLastGhostStore(lastGhostPreferences(app)).read()
        val suffix = System.nanoTime().toString()
        val id = "cancel-ghost-$suffix"
        val ghostDir = createSyntheticGhost(app, id, "Cancel Ghost")
        try {
            ensureColdSelection(app, BUNDLED_GHOST_ID)
            ActivityScenario.launch(ManageSpaceActivity::class.java).use {
                scrollToGhost(BUNDLED_GHOST_ID)
                compose.onNodeWithTag("manage-space-remove-$BUNDLED_GHOST_ID").assertDoesNotExist()
                scrollToGhost(id)
                compose.onNodeWithTag("manage-space-remove-$id").assertIsDisplayed().performClick()
                compose.onNodeWithTag("manage-space-confirm-dialog").assertIsDisplayed()
                compose.onNodeWithTag("manage-space-cancel-remove").performClick()
                compose.onNodeWithTag("manage-space-confirm-dialog").assertDoesNotExist()
                compose.onNodeWithTag("manage-space-row-$id").assertIsDisplayed()
                assertTrue(ghostDir.isDirectory)
            }
        } finally {
            ghostDir.deleteRecursively()
            restoreSelection(app, previousSelection)
        }
    }

    @Test fun removingNonSelectedGhostDeletesFilesAndPreservesOtherInstalls() {
        val app = ApplicationProvider.getApplicationContext<NanidroidApplication>()
        val previousSelection = PreferencesLastGhostStore(lastGhostPreferences(app)).read()
        val suffix = System.nanoTime().toString()
        val alphaId = "alpha-$suffix"
        val betaId = "beta-$suffix"
        val alphaDir = createSyntheticGhost(app, alphaId, "Alpha Ghost")
        val betaDir = createSyntheticGhost(app, betaId, "Beta Ghost")
        File(alphaDir, "ghost/master/save.dat").writeText("saved-state")
        try {
            ensureColdSelection(app, BUNDLED_GHOST_ID)
            ActivityScenario.launch(ManageSpaceActivity::class.java).use {
                scrollToGhost(alphaId)
                compose.onNodeWithTag("manage-space-remove-$alphaId").performClick()
                compose.onNodeWithTag("manage-space-confirm-remove").performClick()
                waitForRemoval(app, alphaId, alphaDir)
                scrollToGhost(betaId)
                compose.onNodeWithTag("manage-space-row-$betaId").assertIsDisplayed()
                assertFalse(alphaDir.exists())
                assertTrue(betaDir.isDirectory)
                assertTrue(File(app.filesDir, "ghost/$BUNDLED_GHOST_ID").isDirectory)
            }
        } finally {
            alphaDir.deleteRecursively()
            betaDir.deleteRecursively()
            restoreSelection(app, previousSelection)
        }
    }

    @Test fun removingSelectedGhostFallsBackToBundledAndPreservesOtherInstalls() {
        val app = ApplicationProvider.getApplicationContext<NanidroidApplication>()
        val suffix = System.nanoTime().toString()
        val selectedId = "selected-$suffix"
        val otherId = "other-$suffix"
        val selectedDir = createSyntheticGhost(app, selectedId, "Selected Ghost")
        val otherDir = createSyntheticGhost(app, otherId, "Other Ghost")
        val bootPrefs = app.getSharedPreferences("boot_state", Context.MODE_PRIVATE)
        val bootStore = PreferencesBootStateStore(bootPrefs)
        val lastStore = PreferencesLastGhostStore(lastGhostPreferences(app))
        val previousSelection = lastStore.read()
        try {
            runBlocking { bootStore.recordActivation(selectedId) }
            ensureColdSelection(app, selectedId)
            ActivityScenario.launch(ManageSpaceActivity::class.java).use {
                scrollToGhost(selectedId)
                waitForTag("manage-space-badge-selected-$selectedId")
                compose.onNodeWithTag("manage-space-remove-$selectedId").performClick()
                compose.onNodeWithTag("manage-space-confirm-dialog").assertIsDisplayed()
                compose.onNodeWithText(
                    app.getString(R.string.manage_space_confirm_remove_selected_note)
                ).assertIsDisplayed()
                compose.onNodeWithTag("manage-space-confirm-remove").performClick()

                waitForRemoval(app, selectedId, selectedDir)
                scrollToGhost(BUNDLED_GHOST_ID)
                waitForTag("manage-space-badge-selected-$BUNDLED_GHOST_ID")
                assertFalse(selectedDir.exists())
                assertTrue(otherDir.isDirectory)
                assertEquals(BUNDLED_GHOST_ID, lastStore.read())
                assertFalse(bootPrefs.contains("activated_$selectedId"))
                scrollToGhost(otherId)
                compose.onNodeWithTag("manage-space-row-$otherId").assertIsDisplayed()
            }
        } finally {
            selectedDir.deleteRecursively()
            otherDir.deleteRecursively()
            bootPrefs.edit().remove("activated_$selectedId").commit()
            restoreSelection(app, previousSelection)
        }
    }

    private fun createSyntheticGhost(app: NanidroidApplication, id: String, displayName: String): File {
        val dir = File(app.filesDir, "ghost/$id")
        val master = File(dir, "ghost/master")
        val shell = File(dir, "shell/master")
        assertTrue(master.mkdirs())
        assertTrue(shell.mkdirs())
        File(master, "descript.txt").writeText("name,$displayName\nsakura.name,Sakura\nkero.name,Kero\n")
        return dir
    }

    private fun ensureColdSelection(app: NanidroidApplication, id: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (app.runtime.state.value is StageState.Ready) {
            instrumentation.runOnMainSync { app.runtime.close() }
            compose.waitUntil(10_000) { app.runtime.state.value == StageState.Finished }
        }
        PreferencesLastGhostStore(lastGhostPreferences(app)).write(id)
        refreshRuntime(app)
    }

    private fun lastGhostPreferences(app: NanidroidApplication) =
        app.getSharedPreferences("last_ghost", Context.MODE_PRIVATE)

    private fun restoreSelection(app: NanidroidApplication, previousSelection: String?) {
        val preferences = lastGhostPreferences(app)
        if (previousSelection == null) {
            assertTrue(preferences.edit().remove("last_ghost").commit())
        } else {
            PreferencesLastGhostStore(preferences).write(previousSelection)
        }
        refreshRuntime(app)
    }

    private fun refreshRuntime(app: NanidroidApplication) {
        runBlocking {
            app.runtime.refreshSelectedGhost()
            app.runtime.refreshInstalledChoices()
        }
    }

    private fun waitForRemoval(app: NanidroidApplication, id: String, directory: File) {
        scrollToListItem("message")
        compose.waitUntil(10_000) {
            !directory.exists() && hasTag("manage-space-message") &&
                !hasTag("manage-space-row-$id") && !listHasKey("ghost:$id")
        }
        compose.onNodeWithText(app.getString(R.string.manage_space_msg_removed, id)).assertIsDisplayed()
    }

    private fun scrollToGhost(id: String) = scrollToListItem("ghost:$id")

    private fun scrollToListItem(key: String) {
        compose.waitUntil(10_000) { listHasKey(key) }
        compose.onNodeWithTag("manage-space-list").performScrollToKey(key)
    }

    private fun listHasKey(key: String): Boolean = compose.onAllNodes(hasTestTag("manage-space-list"))
        .fetchSemanticsNodes().singleOrNull()?.config?.getOrNull(SemanticsProperties.IndexForKey)
        ?.invoke(key)?.let { it >= 0 } == true

    private fun waitForTag(tag: String) {
        compose.waitUntil(10_000) { hasTag(tag) }
    }

    private fun hasTag(tag: String): Boolean =
        compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
}
