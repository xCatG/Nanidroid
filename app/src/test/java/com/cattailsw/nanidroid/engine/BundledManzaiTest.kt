package com.cattailsw.nanidroid.engine

import com.cattailsw.nanidroid.runtime.ScriptPlayer
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BundledManzaiTest {
    private val dictionaries = buildMap {
        ZipInputStream(BundledManzaiTest::class.java.getResourceAsStream("/nanidroid.zip")!!).use { zip ->
            while (true) {
                val name = zip.nextEntry?.name ?: break
                if (name.startsWith("ghost/master/") && name.endsWith(".txt")) {
                    put(name, zip.readBytes().decodeToString())
                }
            }
        }
    }

    @Test fun idleTalkUsesLocalizedSketchesWithoutChoicesAndResetsToSelectedOutfit() = runBlocking {
        val tick = ShioriEvent("OnSecondChange", listOf("0", "0"))
        for (language in listOf("en", "ja", "zh-TW")) {
            val folder = "ghost/master/$language"
            val scripts = dictionaries.getValue("$folder/manzai.txt")
            val wardrobe = BuiltInShiori.Wardrobe(scripts, "Winter") {}
            val engine = BuiltInShiori.bundled(dictionaries.getValue("$folder/content.txt"), false, wardrobe = wardrobe)
            val pool = (1..26).map {
                engine.request(ShioriEvent("OnNanidroidManzai$it")).value!!.substringBefore("\\q[")
            }
            var last = pool.last()
            repeat(10) {
                repeat(59) { assertEquals(204, engine.request(tick).status) }
                assertEquals(204, engine.request(ShioriEvent("OnSecondChange", listOf("0", "1"))).status)
                var script: String? = null
                for (second in 1..120) {
                    script = engine.request(tick).value
                    if (script != null) {
                        assertTrue(second >= 60)
                        break
                    }
                }
                val value = requireNotNull(script)
                val selected = pool.single { value.startsWith(it) }
                assertTrue(selected != last)
                last = selected
                assertTrue("\\q[" !in value)
                val frame = ScriptPlayer(value, sakuraSurface = wardrobe.outfit::surface).advanceBy(90_000)
                assertTrue(frame.ended && !frame.sakura.balloonVisible && !frame.kero.balloonVisible)
                assertEquals(300, frame.sakura.surfaceId)
            }
        }
    }

    @Test fun allLocalizedMenusPlayEverySketchAndFaceInEachOutfit() = runBlocking {
        for (language in listOf("en", "ja", "zh-TW")) {
            val folder = "ghost/master/$language"
            val scripts = dictionaries.getValue("$folder/manzai.txt")
            var saved = "unknown"
            val wardrobe = BuiltInShiori.Wardrobe(scripts, saved) { saved = it }
            val engine = BuiltInShiori.bundled(dictionaries.getValue("$folder/content.txt"), false, wardrobe = wardrobe)
            assertEquals(0, wardrobe.outfit.base)

            suspend fun play(id: String): Pair<Int, List<String>> {
                val reply = engine.request(ShioriEvent(id, listOf("0", "0", "0", "0")))
                val player = ScriptPlayer(requireNotNull(reply.value) { id }, sakuraSurface = wardrobe.outfit::surface)
                val voices = mutableSetOf<Int>()
                repeat(1200) {
                    val frame = player.advanceBy(50)
                    assertTrue(frame.hostCommands.isEmpty())
                    assertEquals(10, frame.kero.surfaceId)
                    voices += frame.textAdvanceSpeakers
                    if (frame.ended) {
                        if (id.startsWith("OnNanidroidManzai")) assertEquals(id, setOf(0, 1), voices)
                        return frame.sakura.surfaceId to (frame.sakura.choices + frame.kero.choices).map { it.choiceId }
                    }
                }
                error("Unfinished $language $id")
            }

            val help = play("OnMouseClick").second
            assertTrue("OnNanidroidWardrobe" in help && "OnNanidroidSketches1" in help)
            val menu = play("OnNanidroidWardrobe").second
            val sketches = mutableSetOf<String>()
            for (page in 1..6) {
                val choices = play("OnNanidroidSketches$page").second
                if (page < 6) assertTrue("OnNanidroidSketches${page + 1}" in choices)
                sketches += choices.filter { it.startsWith("OnNanidroidManzai") }
            }
            assertEquals((1..26).map { "OnNanidroidManzai$it" }.toSet(), sketches)
            for (outfit in BuiltInShiori.Wardrobe.Outfit.entries) {
                assertTrue(outfit.event in menu)
                assertEquals(outfit.base, play(outfit.event).first)
                assertEquals(outfit, BuiltInShiori.Wardrobe(scripts, saved) {}.outfit)
                val faces = (1..27).map { play("OnNanidroidFace$it").first }.toSet()
                val start = if (outfit.base == 0) 200 else outfit.base
                assertEquals((1..28).filter { it != 3 && it != 5 }.map { start + it }.toSet() + outfit.base, faces)
                for (id in sketches) assertTrue(play(id).first in faces)
            }
        }
    }
}
