package com.cattailsw.nanidroid.ui

import android.content.res.Configuration
import android.os.LocaleList
import android.text.format.Formatter
import android.view.View
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.cattailsw.nanidroid.NanidroidApplication
import com.cattailsw.nanidroid.R
import com.cattailsw.nanidroid.space.BUNDLED_GHOST_ID
import com.cattailsw.nanidroid.space.InstalledGhostSpace
import com.cattailsw.nanidroid.space.ManageSpaceAction
import com.cattailsw.nanidroid.space.ManageSpaceState
import com.cattailsw.nanidroid.space.SpaceOperation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ManageSpaceUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun listRendersFormattedSizesAndBadges() {
        val context = ApplicationProvider.getApplicationContext<NanidroidApplication>()
        val bundled = InstalledGhostSpace(
            directoryId = BUNDLED_GHOST_ID,
            displayName = "Nanidroid",
            bytes = 2048L,
            isBundled = true,
            isCorrupted = false,
            partialMeasurement = false,
            incarnation = 1L
        )
        val visitor = InstalledGhostSpace(
            directoryId = "visitor",
            displayName = "Visitor",
            bytes = 4096L,
            isBundled = false,
            isCorrupted = false,
            partialMeasurement = false,
            incarnation = 2L
        )
        val corrupt = InstalledGhostSpace(
            directoryId = "broken_dir",
            displayName = "broken_dir",
            bytes = 1024L,
            isBundled = false,
            isCorrupted = true,
            partialMeasurement = true,
            incarnation = 3L
        )
        val actions = mutableListOf<ManageSpaceAction>()
        compose.setContent {
            NanidroidTheme {
                ManageSpaceScreen(
                    state = ManageSpaceState(
                        ghosts = listOf(bundled, visitor, corrupt),
                        selectedGhostId = BUNDLED_GHOST_ID,
                        isLoading = false,
                        operation = SpaceOperation.Idle
                    ),
                    onAction = { actions.add(it); true }
                )
            }
        }

        val bundledSize = Formatter.formatShortFileSize(context, 2048L)
        val visitorSize = Formatter.formatShortFileSize(context, 4096L)
        val corruptSize = Formatter.formatShortFileSize(context, 1024L)
        val totalSize = Formatter.formatShortFileSize(context, 7168L)

        val partialTotal = context.getString(R.string.manage_space_partial_size, totalSize)
        compose.onNodeWithTag("manage-space-total-usage").assertIsDisplayed()
        compose.onNodeWithText(
            context.getString(R.string.manage_space_total_usage, partialTotal)
        ).assertIsDisplayed()

        compose.onNodeWithTag("manage-space-row-$BUNDLED_GHOST_ID").assertIsDisplayed()
        compose.onNodeWithTag("manage-space-badge-bundled-$BUNDLED_GHOST_ID").assertIsDisplayed()
        compose.onNodeWithTag("manage-space-badge-selected-$BUNDLED_GHOST_ID").assertIsDisplayed()
        compose.onNodeWithTag("manage-space-remove-$BUNDLED_GHOST_ID").assertDoesNotExist()
        compose.onNodeWithText(bundledSize).assertIsDisplayed()

        compose.onNodeWithTag("manage-space-row-visitor").assertIsDisplayed()
        compose.onNodeWithText(visitorSize).assertIsDisplayed()
        compose.onNodeWithTag("manage-space-remove-visitor").assertIsDisplayed()

        compose.onNodeWithTag("manage-space-row-broken_dir").assertIsDisplayed()
        compose.onNodeWithTag("manage-space-badge-unreadable-broken_dir").assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.manage_space_partial_size, corruptSize)).assertIsDisplayed()
        compose.onNodeWithTag("manage-space-remove-broken_dir").assertIsDisplayed().performClick()

        assertEquals(listOf(ManageSpaceAction.RequestRemove("broken_dir")), actions)
    }

    @Test fun confirmationDialogShowsSavesPreservationAndCancelAndConfirm() {
        val context = ApplicationProvider.getApplicationContext<NanidroidApplication>()
        val target = InstalledGhostSpace(
            directoryId = "visitor",
            displayName = "Visitor",
            bytes = 8192L,
            isBundled = false,
            isCorrupted = false,
            partialMeasurement = false,
            incarnation = 5L
        )
        val actions = mutableListOf<ManageSpaceAction>()
        compose.setContent {
            NanidroidTheme {
                ManageSpaceScreen(
                    state = ManageSpaceState(
                        ghosts = listOf(target),
                        selectedGhostId = "visitor",
                        isLoading = false,
                        operation = SpaceOperation.Idle,
                        confirmingRemoval = target
                    ),
                    onAction = { actions.add(it); true }
                )
            }
        }

        val targetSize = Formatter.formatShortFileSize(context, 8192L)
        compose.onNodeWithTag("manage-space-confirm-dialog").assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.manage_space_confirm_remove_title, "Visitor"))
            .assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.manage_space_confirm_remove_body, targetSize))
            .assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.manage_space_confirm_remove_selected_note))
            .assertIsDisplayed()

        compose.onNodeWithTag("manage-space-cancel-remove").performClick()
        compose.onNodeWithTag("manage-space-confirm-remove").performClick()
        assertEquals(
            listOf(ManageSpaceAction.CancelRemove, ManageSpaceAction.ConfirmRemove),
            actions
        )
    }

    @Test fun keepScreenOnEnabledOnlyDuringImporting() {
        val state = mutableStateOf(
            ManageSpaceState(
                ghosts = emptyList(),
                selectedGhostId = BUNDLED_GHOST_ID,
                isLoading = false,
                operation = SpaceOperation.Idle
            )
        )
        val actions = mutableListOf<ManageSpaceAction>()
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            NanidroidTheme {
                ManageSpaceScreen(
                    state = state.value,
                    onAction = { actions.add(it); true }
                )
            }
        }

        compose.runOnIdle {
            assertFalse(view.keepScreenOn)
            state.value = state.value.copy(operation = SpaceOperation.Importing)
        }
        compose.runOnIdle {
            assertTrue(view.keepScreenOn)
        }
        compose.onNodeWithTag("manage-space-cancel-import").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf(ManageSpaceAction.CancelImport), actions)
            state.value = state.value.copy(operation = SpaceOperation.Idle)
        }
        compose.runOnIdle { assertFalse(view.keepScreenOn) }
    }

    @Test fun localizedResourcesLoadForEnglishJapaneseAndTraditionalChinese() {
        val app = ApplicationProvider.getApplicationContext<NanidroidApplication>()
        fun resourcesFor(tag: String) = app.createConfigurationContext(
            Configuration(app.resources.configuration).apply {
                setLocales(LocaleList.forLanguageTags(tag))
            }
        ).resources

        val en = resourcesFor("en")
        assertEquals("Manage space", en.getString(R.string.manage_space_title))
        assertEquals("Import .nar", en.getString(R.string.manage_space_import_nar))
        assertEquals("Bundled", en.getString(R.string.manage_space_badge_bundled))
        assertEquals("Selected", en.getString(R.string.manage_space_badge_selected))
        assertEquals("Unreadable", en.getString(R.string.manage_space_badge_unreadable))
        assertEquals("Remove", en.getString(R.string.manage_space_remove_action))

        val ja = resourcesFor("ja")
        assertEquals("ストレージを管理", ja.getString(R.string.manage_space_title))
        assertEquals(".nar をインポート", ja.getString(R.string.manage_space_import_nar))
        assertEquals("同梱", ja.getString(R.string.manage_space_badge_bundled))
        assertEquals("選択中", ja.getString(R.string.manage_space_badge_selected))
        assertEquals("読み込み不可", ja.getString(R.string.manage_space_badge_unreadable))
        assertEquals("削除", ja.getString(R.string.manage_space_remove_action))

        for (tag in listOf("zh-TW", "zh-Hant", "zh-HK", "zh-MO")) {
            val zh = resourcesFor(tag)
            assertEquals("管理空間", zh.getString(R.string.manage_space_title))
            assertEquals("匯入 .nar", zh.getString(R.string.manage_space_import_nar))
            assertEquals("內建", zh.getString(R.string.manage_space_badge_bundled))
            assertEquals("已選取", zh.getString(R.string.manage_space_badge_selected))
            assertEquals("無法讀取", zh.getString(R.string.manage_space_badge_unreadable))
            assertEquals("移除", zh.getString(R.string.manage_space_remove_action))
        }
    }
}
