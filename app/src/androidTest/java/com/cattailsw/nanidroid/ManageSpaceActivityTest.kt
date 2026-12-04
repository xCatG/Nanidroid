package com.cattailsw.nanidroid

import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cattailsw.nanidroid.data.PreferencesBootStateStore
import com.cattailsw.nanidroid.data.PreferencesLastGhostStore
import com.cattailsw.nanidroid.runtime.StageState
import com.cattailsw.nanidroid.space.BUNDLED_GHOST_ID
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
        val suffix = System.nanoTime().toString()
        val id = "cancel-ghost-$suffix"
        val ghostDir = createSyntheticGhost(app, id, "Cancel Ghost")
        try {
            ensureColdSelection(app, BUNDLED_GHOST_ID)
            ActivityScenario.launch(ManageSpaceActivity::class.java).use {
                waitForTag("manage-space-row-$BUNDLED_GHOST_ID")
                waitForTag("manage-space-row-$id")
                compose.onNodeWithTag("manage-space-remove-$BUNDLED_GHOST_ID").assertDoesNotExist()
                compose.onNodeWithTag("manage-space-remove-$id").assertIsDisplayed().performClick()
                compose.onNodeWithTag("manage-space-confirm-dialog").assertIsDisplayed()
                compose.onNodeWithTag("manage-space-cancel-remove").performClick()
                compose.onNodeWithTag("manage-space-confirm-dialog").assertDoesNotExist()
                compose.onNodeWithTag("manage-space-row-$id").assertIsDisplayed()
                assertTrue(ghostDir.isDirectory)
            }
        } finally {
            ghostDir.deleteRecursively()
            runBlocking {
                app.runtime.refreshSelectedGhost()
                app.runtime.refreshInstalledChoices()
            }
        }
    }

    @Test fun removingNonSelectedGhostDeletesFilesAndPreservesOtherInstalls() {
        val app = ApplicationProvider.getApplicationContext<NanidroidApplication>()
        val suffix = System.nanoTime().toString()
        val alphaId = "alpha-$suffix"
        val betaId = "beta-$suffix"
        val alphaDir = createSyntheticGhost(app, alphaId, "Alpha Ghost")
        val betaDir = createSyntheticGhost(app, betaId, "Beta Ghost")
        File(alphaDir, "ghost/master/save.dat").writeText("saved-state")
        try {
            ensureColdSelection(app, BUNDLED_GHOST_ID)
            ActivityScenario.launch(ManageSpaceActivity::class.java).use {
                waitForTag("manage-space-row-$alphaId")
                waitForTag("manage-space-row-$betaId")
                compose.onNodeWithTag("manage-space-remove-$alphaId").performClick()
                compose.onNodeWithTag("manage-space-confirm-remove").performClick()
                compose.waitUntil(10_000) {
                    !alphaDir.exists() &&
                        hasTag("manage-space-message") &&
                        !hasTag("manage-space-row-$alphaId")
                }
                compose.onNodeWithTag("manage-space-row-$alphaId").assertDoesNotExist()
                compose.onNodeWithTag("manage-space-row-$betaId").assertIsDisplayed()
                assertFalse(alphaDir.exists())
                assertTrue(betaDir.isDirectory)
                assertTrue(File(app.filesDir, "ghost/$BUNDLED_GHOST_ID").isDirectory)
            }
        } finally {
            alphaDir.deleteRecursively()
            betaDir.deleteRecursively()
            runBlocking {
                app.runtime.refreshSelectedGhost()
                app.runtime.refreshInstalledChoices()
            }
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
        val lastStore = PreferencesLastGhostStore(app.getSharedPreferences("last_ghost", Context.MODE_PRIVATE))
        try {
            runBlocking { bootStore.recordActivation(selectedId) }
            ensureColdSelection(app, selectedId)
            ActivityScenario.launch(ManageSpaceActivity::class.java).use {
                waitForTag("manage-space-badge-selected-$selectedId")
                compose.onNodeWithTag("manage-space-remove-$selectedId").performClick()
                compose.onNodeWithTag("manage-space-confirm-dialog").assertIsDisplayed()
                compose.onNodeWithText(
                    app.getString(R.string.manage_space_confirm_remove_selected_note)
                ).assertIsDisplayed()
                compose.onNodeWithTag("manage-space-confirm-remove").performClick()

                waitForTag("manage-space-badge-selected-$BUNDLED_GHOST_ID")
                assertFalse(selectedDir.exists())
                assertTrue(otherDir.isDirectory)
                assertEquals(BUNDLED_GHOST_ID, lastStore.read())
                assertFalse(bootPrefs.contains("activated_$selectedId"))
                compose.onNodeWithTag("manage-space-row-$otherId").assertIsDisplayed()
            }
        } finally {
            selectedDir.deleteRecursively()
            otherDir.deleteRecursively()
            bootPrefs.edit().remove("activated_$selectedId").commit()
            lastStore.write(BUNDLED_GHOST_ID)
            runBlocking {
                app.runtime.refreshSelectedGhost()
                app.runtime.refreshInstalledChoices()
            }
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
        PreferencesLastGhostStore(app.getSharedPreferences("last_ghost", Context.MODE_PRIVATE)).write(id)
        runBlocking {
            app.runtime.refreshSelectedGhost()
            app.runtime.refreshInstalledChoices()
        }
    }

    private fun waitForTag(tag: String) {
        compose.waitUntil(10_000) { hasTag(tag) }
    }

    private fun hasTag(tag: String): Boolean =
        compose.onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
}
