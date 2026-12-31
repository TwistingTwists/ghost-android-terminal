package dev.local.ghostterm.runtime

import dev.local.ghostterm.runtime.dictation.DictationEngineCatalog
import dev.local.ghostterm.runtime.dictation.canSelectDictationEngine
import java.lang.reflect.Modifier
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TinyAsrTest {
    @Test fun downloadRequiresExplicitOptIn() {
        val info = DictationEngineCatalog.tinyAsr
        assertTrue(info.optional)
        assertFalse(info.supportsLocalFile)
        assertEquals("Download 35.3 MB", info.downloadAction)
        assertFalse(canSelectDictationEngine(info, installed = false))
        assertTrue(canSelectDictationEngine(info, installed = true))
    }

    @Test fun successivePartialsReviseOnlyTheOpenSentence() {
        val preview = TinyAsrPreview()
        fun events(json: String) = preview.update(json.encodeToByteArray())
        assertNull(events("[]"))
        assertEquals("Run it", events("""[{"type":"partial","open":[{"text":"Run"}],"tail":[{"text":"it"}]}]"""))
        assertEquals("Run git.", events("""[{"type":"commit","words":[{"text":"Run"},{"text":"git."}]}]"""))
        assertNull(events("""[{"type":"eou","p":1}]"""))
        val next = """[{"type":"partial","open":[],"tail":[{"text":"Then"}]}]"""
        assertEquals("Run git. Then", events(next))
        assertNull(events(next))
        assertEquals("Run git.", events("""[{"type":"partial","open":[],"tail":[]}]"""))
        assertEquals("", events("""[{"type":"replace","words":[]}]"""))
        assertEquals("A répo.", tinyAsrText("""[{"text":"A"},{"text":"répo"},{"text":".","join":true}]""".encodeToByteArray()))
        assertEquals("", tinyAsrText("[]".encodeToByteArray()))
    }

    @Test fun unequalFrameBoundariesProduceTheSameAudioForBothPasses() {
        for (rate in listOf(16_000, 44_100, 48_000)) {
            val pcm = ShortArray(rate) { (it * 7).toShort() }
            val expected = TinyAsrAudio().convert(pcm, rate)
            assertEquals(16_000, expected.size)
            val audio = TinyAsrAudio()
            var offset = 0
            for (start in pcm.indices step 317) {
                val frame = audio.append(pcm.copyOfRange(start, minOf(pcm.size, start + 317)), rate)
                assertArrayEquals(expected.copyOfRange(offset, offset + frame.size), frame, 0f)
                offset += frame.size
            }
            assertArrayEquals(expected, audio.recording(), 0f)
            val fullScale = TinyAsrAudio().convert(ShortArray(rate / 10) { Short.MIN_VALUE }, rate)
            assertArrayEquals(FloatArray(1600) { -1f }, fullScale, 0f)
        }
    }

    @Test fun jniMethodsMatchTheNativeBridge() {
        val bridge = TinyAsrNative::class.java
        assertEquals("dev.local.ghostterm.runtime.TinyAsrNative", bridge.name)
        fun binding(name: String, result: Class<*>, vararg arguments: Class<*>) {
            val method = bridge.getDeclaredMethod(name, *arguments)
            assertTrue(name, Modifier.isNative(method.modifiers))
            assertEquals(name, result, method.returnType)
        }
        val handle = Long::class.java
        binding("open", handle, String::class.java, String::class.java)
        binding("start", handle, handle)
        binding("push", ByteArray::class.java, handle, FloatArray::class.java)
        binding("finalPass", ByteArray::class.java, handle, FloatArray::class.java)
        binding("stop", Void.TYPE, handle)
        binding("close", Void.TYPE, handle)
    }
}
