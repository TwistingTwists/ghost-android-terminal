package dev.local.ghostterm.ui.terminal

import org.junit.Assert.*
import org.junit.Test

class InputFocusTest {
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
}
