package com.cattailsw.nanidroid.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.cattailsw.nanidroid.R
import com.cattailsw.nanidroid.runtime.InteractionToken
import com.cattailsw.nanidroid.runtime.MAX_CHAT_LENGTH
import com.cattailsw.nanidroid.runtime.PresentedInput
import com.cattailsw.nanidroid.runtime.StageState
import com.cattailsw.nanidroid.runtime.isValidChatMessage

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GhostChatDialog(stage: StageState.Ready, chat: GhostChatUiState, controller: GhostChatController) {
    val sessionId = chat.sessionId ?: return
    val title = stringResource(R.string.chat_title)
    if (chat.isOpen) {
        GhostInputDialog(
            input = PresentedInput(InteractionToken(sessionId, 0, 0), stringResource(R.string.chat_message)),
            draft = chat.draft,
            onDraftChange = controller::edit,
            onSubmit = controller::submit,
            onCancel = controller::dismiss,
            title = title,
            submitLabel = stringResource(R.string.chat_send),
            submitEnabled = isValidChatMessage(chat.draft),
            speakerOptions = {
                Text(stringResource(R.string.chat_hint), style = MaterialTheme.typography.bodySmall)
                if (chat.profile?.hasKero == true && stage.bothVisible) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !chat.partner,
                            onClick = { controller.selectPartner(false) },
                            label = { Text(stage.sakuraName) },
                            modifier = Modifier.testTag("chat-sakura")
                        )
                        FilterChip(
                            selected = chat.partner,
                            onClick = { controller.selectPartner(true) },
                            label = { Text(stage.keroName) },
                            modifier = Modifier.testTag("chat-kero")
                        )
                    }
                }
                if (chat.draft.length > MAX_CHAT_LENGTH) {
                    Text(
                        stringResource(R.string.chat_too_long, MAX_CHAT_LENGTH),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        )
        return
    }

    val message = when (val status = chat.status) {
        is GhostChatStatus.Downloading -> status.percent?.let {
            stringResource(R.string.chat_downloading_percent, it)
        } ?: stringResource(R.string.chat_downloading)
        GhostChatStatus.Busy -> stringResource(R.string.chat_busy)
        GhostChatStatus.TimedOut -> stringResource(R.string.chat_timed_out)
        GhostChatStatus.Unavailable -> stringResource(R.string.chat_unavailable)
        GhostChatStatus.GenerationFailed -> stringResource(R.string.chat_failed)
        null -> if (chat.isGenerating) stringResource(R.string.chat_generating) else return
    }
    AlertDialog(
        onDismissRequest = controller::dismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = controller::dismiss) {
                Text(stringResource(if (chat.isGenerating) android.R.string.cancel else R.string.action_close))
            }
        }
    )
}
