package dev.local.ghostterm.ui.terminal

import org.junit.Assert.*
import org.junit.Test

class InputFocusTest {
    private class FakeFocusHost(
        override var isAttachedToWindow: Boolean = false,
        override var hasWindowFocus: Boolean = false,
        var allowFocus: Boolean = true,
    ) : FocusHost {
        var focusRequests = 0
        var showCalls = 0
        var hideCalls = 0
        val posted = ArrayDeque<Runnable>()

        override fun requestFocus(): Boolean {
            focusRequests++
            return allowFocus
        }

        override fun post(action: Runnable) {
            posted.addLast(action)
        }

        override fun removeCallbacks(action: Runnable) {
            posted.removeAll { it === action }
        }

        override fun showSoftKeyboard() {
            showCalls++
        }

        override fun hideSoftKeyboard() {
            hideCalls++
        }

        fun drainPosted() {
            while (posted.isNotEmpty()) posted.removeFirst().run()
        }
    }

    @Test fun staleFocusAndBlurCannotRedirectInput() {
        val focus = InputFocus<Any>()
        val old = Any()
        val next = Any()
        focus.bind(old)
        assertSame(old, focus.bound)
        assertNull(focus.target)
        focus.focus(old)
        assertTrue(focus.blur(old))
        assertSame(old, focus.reset())
        assertNull(focus.bound)
        focus.bind(next)
        focus.focus(old)
        assertNull(focus.target)
        focus.focus(next)
        assertFalse(focus.blur(old))
        assertSame(next, focus.target)
        assertSame(next, focus.close())
        assertTrue(focus.closed)
        assertNull(focus.bound)
        assertNull(focus.reset())
        assertThrows(IllegalStateException::class.java) { focus.bind(old) }
    }

    @Test fun requestHardwareFocusDoesNotDowngradePendingSoftKeyboard() {
        val host = FakeFocusHost(isAttachedToWindow = false, hasWindowFocus = false)
        val inputFocus = TerminalInputFocus(host)

        inputFocus.requestKeyboardOnWindowFocus()
        inputFocus.requestHardwareFocus()
        assertTrue(host.posted.isEmpty())

        host.isAttachedToWindow = true
        host.hasWindowFocus = true
        inputFocus.onAttachedToWindow()
        assertEquals(1, host.posted.size)

        host.drainPosted()
        assertEquals(1, host.focusRequests)
        assertEquals(1, host.showCalls)

        // Subsequent window focus change does not re-show once satisfied.
        inputFocus.onWindowFocusChanged(true)
        assertTrue(host.posted.isEmpty())
    }

    @Test fun hardwareFocusRestoresWithoutShowingSoftKeyboardAndCanBeCancelled() {
        val host = FakeFocusHost(isAttachedToWindow = true, hasWindowFocus = false)
        val inputFocus = TerminalInputFocus(host)

        inputFocus.requestHardwareFocus()
        assertEquals(0, host.focusRequests)

        inputFocus.cancelHardwareFocus()
        host.hasWindowFocus = true
        inputFocus.onWindowFocusChanged(true)
        host.drainPosted()
        assertEquals(0, host.focusRequests)
        assertEquals(0, host.showCalls)

        // When requestFocus fails once while ready, it retries via posted runnable.
        host.allowFocus = false
        inputFocus.requestHardwareFocus()
        assertEquals(1, host.focusRequests)
        assertEquals(1, host.posted.size)

        host.allowFocus = true
        host.drainPosted()
        assertEquals(2, host.focusRequests)
        assertEquals(0, host.showCalls)
    }

    @Test fun hideKeyboardAndDetachClearPendingFocusAndCallbacks() {
        val host = FakeFocusHost(isAttachedToWindow = true, hasWindowFocus = true)
        val inputFocus = TerminalInputFocus(host)
        var dismissed = 0
        inputFocus.onKeyboardDismissed = { dismissed++ }

        inputFocus.requestKeyboardOnWindowFocus()
        assertEquals(1, host.posted.size)

        inputFocus.hideKeyboard(notifyDismissed = true)
        assertTrue(host.posted.isEmpty())
        assertEquals(1, host.hideCalls)
        assertEquals(1, dismissed)
        assertEquals(0, host.showCalls)

        inputFocus.requestKeyboardOnWindowFocus()
        assertEquals(1, host.posted.size)

        inputFocus.onDetachedFromWindow()
        assertTrue(host.posted.isEmpty())

        // Re-attaching must not replay a pre-detach request.
        inputFocus.onAttachedToWindow()
        inputFocus.onWindowFocusChanged(true)
        host.drainPosted()
        assertEquals(0, host.showCalls)
    }
}
