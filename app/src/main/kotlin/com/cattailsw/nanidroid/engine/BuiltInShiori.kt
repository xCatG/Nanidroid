package com.cattailsw.nanidroid.engine

import com.cattailsw.nanidroid.runtime.SakuraScriptText
import kotlin.random.Random

class BuiltInShiori private constructor(
    content: String,
    private val bundledMode: Boolean,
    internal val developerCommandsEnabled: Boolean,
    private val helpPrompt: HelpPrompt? = null,
    internal val wardrobe: Wardrobe? = null
) : ShioriEngine {
    constructor(content: String) : this(content, false, false)

    class Wardrobe(val scripts: String, saved: String?, private val save: (String) -> Unit) {
        enum class Outfit(val base: Int, val event: String) {
            Summer(0, "OnNanidroidWearSummer"),
            Winter(300, "OnNanidroidWearWinter"),
            Blazer(400, "OnNanidroidWearBlazer");

            // The archive authors all dialogue against the summer surface numbers.
            fun surface(id: Int): Int = when {
                id == 0 -> base
                base != 0 && id in 201..228 && id != 203 && id != 205 -> base + (id - 200)
                else -> id
            }
        }

        var outfit = Outfit.entries.firstOrNull { it.name == saved } ?: Outfit.Summer
            private set

        internal fun select(event: String) {
            val next = Outfit.entries.firstOrNull { it.event == event } ?: return
            if (outfit != next) {
                outfit = next
                save(next.name)
            }
        }
    }

    class HelpPrompt(
        val askLabel: String,
        val openGhostsLabel: String,
        val classify: suspend (String) -> HelpClassification
    )

    private data class Selector(val event: String, val reference3: Int?, val debug: Boolean)
    private val variants = mutableMapOf<Selector, String>()
    private val scripts: Map<String, String> = buildMap {
        dictionaryEntries(content).forEach { (key, script) ->
            val selector = selector(key)
            if (selector != null) variants[selector] = script else put(key, script)
        }
    }
    private val idleTalk = if (bundledMode && "OnSecondChange" !in scripts) IdleTalk.from(scripts) else null

    /** The ghost supplies the interval, numbered event family, and non-interactive ending. */
    private class IdleTalk(
        private val minimum: Int,
        private val maximum: Int,
        private val pool: Map<String, String>,
        private val ending: String
    ) {
        private var remaining = 0
        private var last: String? = null

        fun onEvent(event: ShioriEvent): ShioriReply? {
            if (event.id in MOUSE_EVENTS || event.id == "OnCommunicate" || event.id in pool) {
                remaining = 0
                if (event.id in pool) last = event.id
            }
            if (event.id != "OnSecondChange") return null
            if (event.references.getOrNull(1) != "0") {
                remaining = 0
                return ShioriReply(204)
            }
            if (remaining == 0) remaining = Random.nextInt(minimum, maximum + 1)
            if (--remaining > 0) return ShioriReply(204)
            val next = pool.keys.filter { it != last }.random()
            last = next
            return ShioriReply(200, pool.getValue(next) + ending)
        }

        companion object {
            fun from(scripts: Map<String, String>): IdleTalk? {
                val fields = scripts["OnSecondChange@idle"]?.split(',', limit = 4) ?: return null
                if (fields.size != 4 || fields[2].isBlank() || fields[3].isBlank()) return null
                val minimum = fields[0].toIntOrNull() ?: return null
                val maximum = fields[1].toIntOrNull() ?: return null
                if (minimum < 1 || maximum !in minimum until Int.MAX_VALUE) return null
                val family = Regex(Regex.escape(fields[2]) + "[0-9]+")
                val pool = scripts.filterKeys { family.matches(it) }
                    .mapValues { (_, script) -> script.substringBefore("\\q[").removeSuffix("\\e") }
                    .filterValues { it.isNotBlank() }
                return if (pool.size < 2) null else IdleTalk(minimum, maximum, pool, fields[3])
            }
        }
    }

    override suspend fun request(event: ShioriEvent): ShioriReply {
        if (bundledMode && event.id == "OnSecondChange@idle") return ShioriReply(204)
        idleTalk?.onEvent(event)?.let { return it }
        val prompt = helpPrompt ?: return authoredReply(event)
        if (event.id == ASK_HELP_EVENT) {
            return ShioriReply(200, "\\![open,inputbox,$ASK_HELP_INPUT]\\e")
        }
        if (event.id != "OnUserInput" || event.references.firstOrNull() != ASK_HELP_INPUT) {
            return authoredReply(event)
        }

        val topic = prompt.classify(event.references.getOrNull(1).orEmpty())
        val answer = when (topic) {
            HelpClassification.INTRO -> scripts["OnNanidroidIntro"]
            HelpClassification.IMPORT -> scripts["OnNanidroidImportHelp"]
            HelpClassification.CONTROLS -> scripts["OnNanidroidInteractionHelp"]
            HelpClassification.UNKNOWN -> null
        } ?: return authoredReply(ShioriEvent(HELP_EVENT))
        val value = if (topic == HelpClassification.IMPORT && OPEN_GHOSTS_EVENT in scripts) {
            withChoice(answer, prompt.openGhostsLabel, OPEN_GHOSTS_EVENT)
        } else answer
        return ShioriReply(200, value)
    }

    private fun authoredReply(event: ShioriEvent): ShioriReply {
        if ('@' in event.id && selector(event.id) != null) return ShioriReply(204)
        val reference3 = event.references.getOrNull(3)?.let(::canonicalInt)
        val mouseEligible = event.id !in MOUSE_EVENTS ||
            (event.references.size >= 3 && (0..2).all { event.references[it].toIntOrNull() != null })
        val script = (
            if (mouseEligible) {
                reference3?.let { if (developerCommandsEnabled) variants[Selector(event.id, it, true)] else null }
                    ?: reference3?.let { variants[Selector(event.id, it, false)] }
                    ?: if (developerCommandsEnabled) variants[Selector(event.id, null, true)] else null
            } else null
            ) ?: scripts[event.id] ?: if (event.id == "OnClose" && !bundledMode) {
            "\\0\\s0Thank you.\\e"
        } else {
            return ShioriReply(204)
        }
        // The dictionary decides which tap opens help, including in customized installations.
        val opensHelp = event.id == HELP_EVENT ||
            (event.id == "OnMouseClick" && mouseEligible && script == scripts[HELP_EVENT])
        wardrobe?.select(event.id)
        val value = when {
            helpPrompt != null && opensHelp -> withChoice(script, helpPrompt.askLabel, ASK_HELP_EVENT)
            event.id == "OnGhostChanging" || event.id == "OnGhostChanged" ->
                script.replace("%1\$s", SakuraScriptText.escape(event.references.firstOrNull().orEmpty()))
            else -> script
        }
        return ShioriReply(200, value)
    }

    private fun withChoice(script: String, label: String, event: String): String =
        script.removeSuffix("\\e") + "\\n\\q[${SakuraScriptText.escape(label)},$event]\\e"

    companion object {
        private const val HELP_EVENT = "OnNanidroidHelp"
        private const val ASK_HELP_EVENT = "OnNanidroidAsk"
        private const val ASK_HELP_INPUT = "nanidroid-ask-help"
        private const val OPEN_GHOSTS_EVENT = "OnNanidroidOpenGhosts"

        internal fun dictionaryEntries(content: String): Map<String, String> = buildMap {
            content.removePrefix("\uFEFF").split(Regex("\r\n|\n")).forEach { line ->
                if (line.isEmpty() || line.startsWith(';')) return@forEach
                val comma = line.indexOf(',')
                if (comma > 0) put(line.substring(0, comma), line.substring(comma + 1))
            }
        }
        private val MOUSE_EVENTS = setOf("OnMouseClick", "OnMouseDoubleClick", "OnMouseMove")
        private val SELECTOR = Regex("^([^@]+)(?:@r3=(0|[1-9][0-9]*))?(@debug)?$")
        private fun canonicalInt(value: String): Int? = value.toIntOrNull()
            ?.takeIf { it >= 0 && it.toString() == value }
        private fun selector(key: String): Selector? {
            val match = SELECTOR.matchEntire(key) ?: return null
            if (match.groupValues[2].isEmpty() && match.groupValues[3].isEmpty()) return null
            val reference = match.groupValues[2].takeIf { it.isNotEmpty() }
            return Selector(
                match.groupValues[1], reference?.let { canonicalInt(it) ?: return null },
                match.groupValues[3].isNotEmpty()
            )
        }
        fun bundled(
            content: String,
            debugToolsEnabled: Boolean,
            helpPrompt: HelpPrompt? = null,
            wardrobe: Wardrobe? = null
        ): BuiltInShiori = BuiltInShiori(
            if (wardrobe == null) content else content + "\n" + wardrobe.scripts,
            true, debugToolsEnabled, helpPrompt.takeIf { debugToolsEnabled }, wardrobe
        )
    }
}
