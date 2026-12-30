package dev.local.ghostterm.launcher

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LazyVisibilityTest {
    @Test
    fun visibilityTransitionsBeforeFirstReadDoNotInitializeDependency() {
        var creations = 0
        val events = mutableListOf<Boolean>()
        val gate = LazyVisibility<Any>(
            applyVisible = { _, visible -> events.add(visible) },
            create = {
                creations++
                Any()
            },
        )

        gate.setVisible(true)
        gate.setVisible(false)
        gate.setVisible(true)

        assertFalse(gate.isInitialized)
        assertEquals(0, creations)
        assertTrue(events.isEmpty())

        val instance = gate.get()
        assertTrue(gate.isInitialized)
        assertEquals(1, creations)
        assertEquals(listOf(true), events)
        assertSame(instance, gate.get())

        // Duplicate visibility is ignored; flips forward directly.
        gate.setVisible(true)
        gate.setVisible(false)
        gate.setVisible(false)
        gate.setVisible(true)
        assertEquals(listOf(true, false, true), events)
    }

    @Test
    fun hiddenAtFirstReadDoesNotEmitSpuriousVisibleTransition() {
        val events = mutableListOf<Boolean>()
        val gate = LazyVisibility<String>(
            applyVisible = { _, visible -> events.add(visible) },
            create = { "engines" },
        )

        gate.setVisible(true)
        gate.setVisible(false)
        assertFalse(gate.isInitialized)

        assertEquals("engines", gate.get())
        assertTrue(gate.isInitialized)
        assertTrue(events.isEmpty())

        gate.setVisible(true)
        assertEquals(listOf(true), events)
    }

    @Test
    fun concurrentVisibilityToggleDuringConstructionConvergesToFinalState() {
        val createStarted = CountDownLatch(1)
        val allowFinishCreate = CountDownLatch(1)
        val creations = AtomicInteger(0)
        val applied = mutableListOf<Boolean>()
        val appliedLock = Any()

        val gate = LazyVisibility<String>(
            applyVisible = { _, visible ->
                synchronized(appliedLock) { applied.add(visible) }
            },
            create = {
                creations.incrementAndGet()
                createStarted.countDown()
                assertTrue(allowFinishCreate.await(5, TimeUnit.SECONDS))
                "engines"
            },
        )

        val executor = Executors.newFixedThreadPool(2)
        try {
            val reader = executor.submit<String> { gate.get() }
            assertTrue(createStarted.await(5, TimeUnit.SECONDS))
            assertFalse(gate.isInitialized)

            // Visibility flips while create() is in flight: must be applied once construction finishes.
            gate.setVisible(true)
            allowFinishCreate.countDown()
            assertEquals("engines", reader.get(5, TimeUnit.SECONDS))

            synchronized(appliedLock) {
                assertEquals(listOf(true), applied)
            }
            assertEquals(1, creations.get())

            gate.setVisible(false)
            synchronized(appliedLock) {
                assertEquals(listOf(true, false), applied)
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
