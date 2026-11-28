package com.cattailsw.nanidroid

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.cattailsw.nanidroid.ai.DialogueBeat
import com.cattailsw.nanidroid.ai.GhostPersonaExtractor
import com.cattailsw.nanidroid.ai.GhostPersonaProfile
import com.cattailsw.nanidroid.ai.GhostReplyTurn
import com.cattailsw.nanidroid.ai.buildReplyPrompt
import com.cattailsw.nanidroid.ai.compileConversationToSakuraScript
import com.cattailsw.nanidroid.ai.parseDuoReply
import com.cattailsw.nanidroid.runtime.GhostRuntime
import com.cattailsw.nanidroid.runtime.InteractionToken
import com.cattailsw.nanidroid.runtime.PresentedInput
import com.cattailsw.nanidroid.runtime.StageState
import com.cattailsw.nanidroid.ui.GhostInputDialog
import com.google.mlkit.genai.prompt.PromptPrefix
import com.google.mlkit.genai.prompt.SystemInstruction
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private val sentenceBoundary = Regex("(?<=[。！？])(?=\\S)|(?<=[.!?。！？])\\s+")

internal fun nanoRequest(system: String, prefix: String, message: String, tokens: Int) =
    generateContentRequest(SystemInstruction(system), TextPart(message)) {
        enableThinking = false
        temperature = 0f
        maxOutputTokens = tokens
        promptPrefix = if (prefix.isEmpty()) PromptPrefix(true, false) else PromptPrefix(prefix, true, false)
    }

private suspend fun generateGhostReply(
    persona: GhostPersonaProfile,
    user: String,
    speaker: String,
    companion: String?,
    history: List<GhostReplyTurn>
): NanoCallResult<GhostReplyTurn> = withSharedNanoFastModel { model ->
    suspend fun generate(examples: Int): GhostReplyTurn {
        val prompt = persona.buildReplyPrompt(
            "Use the visitor's language unless they request another.", user, speaker,
            history = history, voiceExampleLimit = examples, allowReaction = companion != null
        )
        val request = nanoRequest(prompt.systemInstruction, "", prompt.userMessage, 96)
        val raw = model.generateContent(request).candidates.firstOrNull()?.text.orEmpty().trim()
        val (answer, reaction) = if (companion == null) raw to null else parseDuoReply(raw, speaker, companion)
        return GhostReplyTurn(user, speaker, answer, reaction)
    }

    fun copied(line: String) = persona.samples.any { sample -> sample.beats.any { it.text.trim() == line } }
    fun valid(turn: GhostReplyTurn) = turn.reply.isNotBlank() && !copied(turn.reply) &&
        turn.reaction?.let { !copied(it.text) } != false

    val first = generate(2)
    val turn = if (valid(first)) first else generate(0)
    check(valid(turn)) { "Nano could not produce an original reply for the selected character." }
    turn
}

@Composable
internal fun ghostChatAction(state: StageState, runtime: GhostRuntime): (() -> Unit)? {
    val ready = state as? StageState.Ready ?: return null
    val session = ready.dialogueToken?.sessionId ?: return null
    if (ready.switchPrompt != null) return null
    return key(session) {
        var profile by remember { mutableStateOf<GhostPersonaProfile?>(null) }
        val extraction = remember { Mutex() }
        suspend fun activeProfile(): GhostPersonaProfile = extraction.withLock {
            profile ?: withContext(Dispatchers.IO) {
                GhostPersonaExtractor.extractFromDirectory(checkNotNull(runtime.activeGhostRoot(session)))
            }.also { profile = it }
        }
        var partner by remember { mutableStateOf(false) }
        val speaker = if (partner) ready.keroName else ready.sakuraName
        var editing by remember { mutableStateOf(false) }
        var draft by remember { mutableStateOf("") }
        var submitted by remember { mutableStateOf<String?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        val history = remember { mutableListOf<GhostReplyTurn>() }
        if (editing || submitted != null) {
            LaunchedEffect(session) {
                if (profile == null) {
                    try {
                        activeProfile()
                        // Resolve and warm the local model while the visitor types.
                        withSharedNanoFastModel { }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        android.util.Log.w("GhostChat", "Chat preparation failed", failure)
                    }
                }
            }
        }
        if (editing) {
            GhostInputDialog(
                PresentedInput(InteractionToken(session, 0, 0), "Chat with Ghost"),
                draft, { draft = it },
                onSubmit = {
                    editing = false
                    if (it.isNotBlank()) submitted = it
                },
                onCancel = { editing = false },
                speakerOptions = {
                    if (profile?.hasKero == true) {
                        Row {
                            FilterChip(!partner, { partner = false }, { Text(ready.sakuraName) })
                            FilterChip(partner, { partner = true }, { Text(ready.keroName) })
                        }
                    }
                }
            )
        }
        submitted?.let { user ->
            AlertDialog(
                onDismissRequest = { submitted = null },
                title = { Text(speaker) },
                text = { CircularProgressIndicator() },
                confirmButton = { TextButton(onClick = { submitted = null }) { Text("Cancel") } }
            )
            LaunchedEffect(user) {
                try {
                    val persona = activeProfile()
                    val bothVisible = ready.frame.sakura.visible && ready.frame.kero.visible
                    val companion = if (partner) ready.sakuraName else ready.keroName
                    val other = companion.takeIf { bothVisible && persona.hasKero && it != speaker }
                    val response = generateGhostReply(persona, user, speaker, other, history)
                    when (response) {
                        is NanoCallResult.Ready -> {
                            val turn = response.value
                            val beats = sentenceBoundary.split(turn.reply, limit = 2).map { sentence ->
                                val expression = persona.sakuraSurfaces.firstOrNull { hint ->
                                    hint.sampleText?.lastOrNull() == sentence.lastOrNull()
                                }?.id
                                DialogueBeat(if (partner) "kero" else "sakura", sentence, expression)
                            }
                            val reaction = turn.reaction?.let {
                                DialogueBeat(if (partner) "sakura" else "kero", it.text)
                            }
                            val script = compileConversationToSakuraScript(
                                beats + listOfNotNull(reaction), persona, preserveStageSurfaces = persona.hasKero
                            )
                            if (runtime.playConversation(session, script)) {
                                history += turn
                                if (history.size > 3) history.removeAt(0)
                            }
                        }
                        is NanoCallResult.Downloading -> error = "Gemini Nano is downloading. Try again when ready."
                        NanoCallResult.Unavailable -> error = "Gemini Nano is unavailable on this device."
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.localizedMessage ?: "Could not generate a reply."
                } finally {
                    submitted = null
                }
            }
        }
        error?.let {
            AlertDialog(
                onDismissRequest = { error = null }, text = { Text(it) },
                confirmButton = { TextButton(onClick = { error = null }) { Text("Close") } }
            )
        }
        val open: () -> Unit = {
            partner = profile?.hasKero == true && history.lastOrNull()?.speaker == ready.sakuraName
            draft = ""
            editing = true
        }
        open
    }
}
