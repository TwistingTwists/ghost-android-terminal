package dev.local.ghostterm.ui.components

import dev.local.ghostterm.ui.theme.GlassRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RowStatusTest {
    @Test
    fun namesEveryStatusInTheSharedVocabulary() {
        // One vocabulary for every row: no screen invents "Installed" or "On" again, and both
        // "Stopped" and "Exited" are first-class states.
        assertEquals(
            listOf("Ready", "Running", "Active", "Installing", "Failed", "Stopped", "Off", "Exited", "Reconnecting"),
            RowStatus.entries.map { it.label() },
        )
    }

    @Test
    fun treatsReadyRunningAndActiveAsHealthy() {
        assertTrue(RowStatus.Ready.isHealthy())
        assertTrue(RowStatus.Running.isHealthy())
        assertTrue(RowStatus.Active.isHealthy())
    }

    @Test
    fun treatsInstallingAsWarmRatherThanHealthy() {
        assertFalse(RowStatus.Installing.isHealthy())
    }

    @Test
    fun treatsFailedAsWarmRatherThanHealthy() {
        assertFalse(RowStatus.Failed.isHealthy())
    }

    @Test
    fun drawsStoppedOffAndExitedAsAHollowRing() {
        assertFalse(RowStatus.Stopped.isHealthy())
        assertFalse(RowStatus.Off.isHealthy())
        assertFalse(RowStatus.Exited.isHealthy())
    }

    @Test
    fun takesAReconnectingRowOutOfTheHealthyStates() {
        // The shell is not there yet, so the row must not claim it is running, but it is on its
        // way back and earns the warm dot rather than the hollow ring.
        assertFalse(RowStatus.Reconnecting.isHealthy())
        assertTrue(RowStatus.Reconnecting.isWarm())
    }

    @Test
    fun keepsOnlyWorkUnderWayHardAndWarm() {
        assertEquals(
            listOf(RowStatus.Installing, RowStatus.Failed, RowStatus.Reconnecting),
            RowStatus.entries.filter { it.isWarm() },
        )
    }

    @Test
    fun mapsFailureToTheErrorGlassAndWarmStatesToRaised() {
        assertEquals(GlassRole.Error, RowStatus.Failed.glassRole())
        assertEquals(GlassRole.Raised, RowStatus.Installing.glassRole())
        assertEquals(GlassRole.Raised, RowStatus.Reconnecting.glassRole())
        for (status in listOf(RowStatus.Ready, RowStatus.Running, RowStatus.Active, RowStatus.Stopped, RowStatus.Off, RowStatus.Exited)) {
            assertEquals(GlassRole.Panel, status.glassRole())
        }
    }

    @Test
    fun keepsTheStatusWordWhenTheCallerGivesNoOverride() {
        assertEquals("Active · Alpine", statusLine(RowStatus.Active, null, "Alpine"))
        assertEquals("Installing · 1.2 GB of 1.9 GB", statusLine(RowStatus.Installing, null, "1.2 GB of 1.9 GB"))
    }

    @Test
    fun letsTheCallerReplaceTheStatusWord() {
        // A stopped shell prints its exit code once, not "Stopped · Exited (0)".
        assertEquals("Exited (0) · Ubuntu LTS", statusLine(RowStatus.Exited, "Exited (0)", "Ubuntu LTS"))
    }

    @Test
    fun dropsTheSeparatorWhenThereIsNoDetail() {
        assertEquals("Running", statusLine(RowStatus.Running, null, ""))
        assertEquals("Exited (0)", statusLine(RowStatus.Exited, "Exited (0)", ""))
    }

    @Test
    fun printsThePlainHealthyStatusLine() {
        assertEquals("Ready · 2 shells", statusLine(RowStatus.Ready, null, "2 shells"))
    }

    @Test
    fun reportsTheAmountAgainstAKnownTotal() {
        // 1.18 GB of 1.9 GB is 62%.
        assertEquals("1.2 GB of 1.9 GB · 62%", progressLabel(1_180_000_000L, 1_900_000_000L))
    }

    @Test
    fun reportsTheAmountAloneWhenTheTotalIsUnknown() {
        // Indeterminate download: no denominator, so no percentage to print.
        assertEquals("1.2 GB", progressLabel(1_180_000_000L, null))
    }

    @Test
    fun reportsTheAmountAloneWhenTheTotalIsZero() {
        assertEquals("1.2 GB", progressLabel(1_180_000_000L, 0L))
    }

    @Test
    fun completesAtOneHundredPercentWhenTheTotalIsReached() {
        assertEquals("1.9 GB of 1.9 GB · 100%", progressLabel(1_900_000_000L, 1_900_000_000L))
    }

    @Test
    fun clampsThePercentageWhenMoreArrivedThanExpected() {
        assertEquals("2.4 GB of 1.9 GB · 100%", progressLabel(2_400_000_000L, 1_900_000_000L))
    }

    @Test
    fun neverReportsANegativePercentage() {
        assertEquals("0.0 GB of 1.9 GB · 0%", progressLabel(0L, 1_900_000_000L))
    }

    @Test
    fun drawsABarWhenTheProgressIsIndeterminate() {
        // A download whose total is unknown still shows that something is running.
        assertTrue(showsProgressBar(progress = null, indeterminate = true))
        assertTrue(showsProgressBar(progress = 0f, indeterminate = true))
    }

    @Test
    fun drawsNoBarWithoutProgressOrAnIndeterminateFlag() {
        assertFalse(showsProgressBar(progress = null, indeterminate = false))
    }

    @Test
    fun drawsADeterminateBarFromAKnownProgress() {
        assertTrue(showsProgressBar(progress = 0.62f, indeterminate = false))
    }

    @Test
    fun letsIndeterminateWinOverAKnownProgress() {
        // Both are set: the row must not pretend to know the total.
        assertTrue(showsProgressBar(progress = 0.62f, indeterminate = true))
    }

    @Test
    fun dropsAStageThatRepeatsTheStatusWord() {
        // The bootstrap stage already says "Installing"; the row prints the word once.
        assertEquals("mise", stageDetail(RowStatus.Installing, "Installing mise"))
        assertEquals("Alpine tools", stageDetail(RowStatus.Installing, "Installing Alpine tools"))
    }

    @Test
    fun leavesAStageThatDoesNotRepeatTheStatusWordUntouched() {
        assertEquals("Downloading", stageDetail(RowStatus.Installing, "Downloading"))
        assertEquals("Extracting", stageDetail(RowStatus.Installing, "Extracting"))
        // Same letters, different word: only a whole leading word is the duplication.
        assertEquals("Installer ready", stageDetail(RowStatus.Installing, "Installer ready"))
    }

    @Test
    fun returnsAnEmptyStageAsAnEmptyString() {
        assertEquals("", stageDetail(RowStatus.Installing, ""))
    }

    @Test
    fun matchesTheStatusWordCaseInsensitively() {
        assertEquals("mise", stageDetail(RowStatus.Installing, "installing mise"))
        assertEquals("mise", stageDetail(RowStatus.Installing, "INSTALLING mise"))
    }

    @Test
    fun showsThePercentageDerivedFromTheProgress() {
        assertEquals("62%", progressFooter(progress = 0.62f, footerLabel = null))
        assertEquals("100%", progressFooter(progress = 1f, footerLabel = null))
        assertEquals("0%", progressFooter(progress = 0f, footerLabel = null))
    }

    @Test
    fun neverShowsAFooterWithoutProgressOrALabel() {
        assertNull(progressFooter(progress = null, footerLabel = null))
    }

    @Test
    fun letsTheCallersFooterLabelReplaceThePercentage() {
        assertEquals("1.2 GB of 1.9 GB · 62%", progressFooter(progress = 0.62f, footerLabel = "1.2 GB of 1.9 GB · 62%"))
        assertEquals("1.2 GB", progressFooter(progress = null, footerLabel = "1.2 GB"))
    }
}
