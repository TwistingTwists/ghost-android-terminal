package dev.local.ghostterm.ui.components

import org.junit.Assert.*
import org.junit.Test

class OperationStateTest {
    @Test fun clearErrorOnlyResetsFailedOperations() {
        assertEquals(OperationState.Idle, OperationState.Failed("boom").clear())
        assertEquals(OperationState.Running, OperationState.Running.clear())
        assertEquals(OperationState.Idle, OperationState.Idle.clear())
    }
}
