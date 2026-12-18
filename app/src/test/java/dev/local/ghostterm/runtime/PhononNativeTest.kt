package dev.local.ghostterm.runtime

import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhononNativeTest {
    @Test
    fun compiledNamesAndSignaturesMatchPhononJni() {
        // A class literal lets the host JVM inspect the ABI without loading Android libraries.
        val bridge = Native::class.java
        assertEquals("dev.local.ghostterm.runtime.Native", bridge.name)
        fun binding(name: String, result: Class<*>, vararg parameters: Class<*>) {
            val method = bridge.getDeclaredMethod(name, *parameters)
            assertTrue(name, Modifier.isNative(method.modifiers))
            assertEquals(name, result, method.returnType)
        }

        binding("supportsPhononDotprod", Boolean::class.java)
        for (variant in listOf("Baseline", "Dotprod")) {
            binding("openPhonon$variant", Long::class.java, String::class.java)
            binding(
                "transcribePcm$variant", ByteArray::class.java,
                Long::class.java, ShortArray::class.java, Int::class.java, Boolean::class.java,
            )
            binding("closePhonon$variant", Void.TYPE, Long::class.java)
        }
    }
}
