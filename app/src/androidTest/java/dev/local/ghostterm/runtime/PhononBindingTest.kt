package dev.local.ghostterm.runtime

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test

class PhononBindingTest {
    // A missing model and a null handle exercise JNI resolution without downloading weights.
    private val missingModel = File(
        InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
        "absent-phonon-model",
    ).absolutePath

    @Test fun baselineBindingsResolve() {
        assertEquals(0L, Native.openPhononBaseline(missingModel))
        assertNull(Native.transcribePcmBaseline(0L, shortArrayOf(), 16_000, true))
        Native.closePhononBaseline(0L)
    }

    @Test fun dotprodBindingsResolve() {
        assumeTrue(Native.supportsPhononDotprod())
        System.loadLibrary("phonon25_dotprod")
        assertEquals(0L, Native.openPhononDotprod(missingModel))
        assertNull(Native.transcribePcmDotprod(0L, shortArrayOf(), 16_000, false))
        Native.closePhononDotprod(0L)
    }
}
