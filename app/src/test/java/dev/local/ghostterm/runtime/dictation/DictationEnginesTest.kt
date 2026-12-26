package dev.local.ghostterm.runtime.dictation

import android.net.Uri
import dev.local.ghostterm.core.dictation.DictationEngineTag
import dev.local.ghostterm.core.dictation.DictationLanguage
import dev.local.ghostterm.runtime.DictationModel
import dev.local.ghostterm.runtime.ModelInstallation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The engine choice without Android: what survives a restart, what a missing optional model does,
 * and what the settings row is allowed to select. The device flow uses the same functions.
 */
class DictationEnginesTest {
    private val phonon = DictationEngineCatalog.PhononId
    private val whistle = DictationEngineCatalog.WhistleId
    private val known = setOf(phonon, whistle)

    @Test
    fun theShippedDefaultIsPhonon() {
        assertEquals(phonon, resolveDictationEngine(preferred = null, ready = emptySet(), known = known))
    }

    @Test
    fun anUnknownSavedEngineFallsBackToPhonon() {
        assertEquals(phonon, resolveDictationEngine(preferred = "nope", ready = setOf(whistle), known = known))
    }

    @Test
    fun aSavedOptionalEngineOnlyWinsWhileItIsReady() {
        assertEquals(phonon, resolveDictationEngine(preferred = whistle, ready = emptySet(), known = known))
        assertEquals(whistle, resolveDictationEngine(preferred = whistle, ready = setOf(whistle), known = known))
    }

    @Test
    fun phononStaysSelectedBeforeItsFirstInstall() {
        assertEquals(phonon, resolveDictationEngine(preferred = phonon, ready = emptySet(), known = known))
        assertEquals(phonon, resolveDictationEngine(preferred = phonon, ready = setOf(phonon), known = known))
    }

    @Test
    fun anOptionalEngineCannotBeSelectedBeforeItIsInstalled() {
        assertFalse(canSelectDictationEngine(DictationEngineCatalog.whistle, installed = false))
        assertTrue(canSelectDictationEngine(DictationEngineCatalog.whistle, installed = true))
    }

    @Test
    fun phononCanBeSelectedEvenWhenItStillNeedsInstalling() {
        assertTrue(canSelectDictationEngine(DictationEngineCatalog.phonon, installed = false))
        assertTrue(canSelectDictationEngine(DictationEngineCatalog.phonon, installed = true))
    }

    @Test
    fun theSetupCopyNamesTheEngineItWillInstall() {
        assertTrue(DictationEngineCatalog.phonon.setupMessage.contains("Phonon 2.5"))
        assertEquals("Download 183 MB", DictationEngineCatalog.phonon.downloadAction)
        assertEquals("Set up Phonon 2.5", DictationEngineCatalog.phonon.setupTitle)
        assertEquals("Could not install Phonon 2.5", DictationEngineCatalog.phonon.installFailedTitle)
    }

    @Test
    fun anEngineStaysVisibleWhileItsTakeIsInProgress() = runBlocking {
        val phonon = FakeModel(DictationEngineCatalog.PhononId, installed = true)
        val whistle = FakeModel(DictationEngineCatalog.WhistleId, installed = false)
        val job = Job()
        val scope = CoroutineScope(job + Dispatchers.Unconfined)
        try {
            val engines = DictationEngines(
                engines = listOf(
                    DictationEngine(DictationEngineCatalog.phonon, phonon),
                    DictationEngine(DictationEngineCatalog.whistle, whistle),
                ),
                scope = scope,
                readPreference = { DictationEngineCatalog.PhononId },
                writePreference = {},
            )
            engines.setVisible(true)
            assertTrue(phonon.visible)
            assertFalse(whistle.visible)

            val take = engines.transcriber()
            assertEquals("phonon", take.transcribe(shortArrayOf(1), 16_000))

            whistle.install()
            assertTrue(engines.select(DictationEngineCatalog.WhistleId))
            // Selecting Whistle opens it, but the running take still holds Phonon open.
            assertTrue(whistle.visible)
            assertTrue(phonon.visible)
            assertEquals("phonon", take.transcribe(shortArrayOf(1), 16_000))

            engines.setVisible(false)
            assertFalse(whistle.visible)
            assertEquals("phonon", take.transcribe(shortArrayOf(1), 16_000))
            take.release()
            take.release()
            assertFalse(phonon.visible)
            engines.setVisible(true)
            assertFalse(phonon.visible)
            assertTrue(whistle.visible)

            // The next take latches the newly selected engine.
            assertEquals(
                "whistle",
                engines.transcriber().transcribe(shortArrayOf(1), 16_000),
            )
        } finally {
            job.cancel()
        }
    }

    @Test
    fun theWhistleDownloadActionShowsItsSize() {
        assertEquals("Download 16.9 MB", DictationEngineCatalog.whistle.downloadAction)
        assertEquals("Retry 16.9 MB", DictationEngineCatalog.whistle.retryAction)
    }

    @Test
    fun theOptionalSetupCopyNamesWhistleAndItsSize() {
        assertTrue(DictationEngineCatalog.whistle.setupMessage.contains("Whistle"))
        assertEquals("Download 16.9 MB", DictationEngineCatalog.whistle.downloadAction)
        assertEquals("Set up Whistle", DictationEngineCatalog.whistle.setupTitle)
        assertEquals("Could not install Whistle", DictationEngineCatalog.whistle.installFailedTitle)
    }

    @Test
    fun theDefaultEngineIsNotOptional() {
        assertFalse(DictationEngineCatalog.phonon.optional)
        assertTrue(DictationEngineCatalog.whistle.optional)
    }

    @Test
    fun reduxNeedsAnExplicitChoiceAndFallsBackIfRemoved() {
        val redux = DictationEngineCatalog.redux
        val model = FakeModel(redux.id, installed = false)
        val job = Job()
        var saved: String? = null
        fun engines() = DictationEngines(
            listOf(
                DictationEngine(DictationEngineCatalog.phonon, FakeModel(phonon, true)),
                DictationEngine(DictationEngineCatalog.whistle, FakeModel(whistle, false)),
                DictationEngine(redux, model),
            ),
            CoroutineScope(job + Dispatchers.Unconfined),
            readPreference = { saved },
            writePreference = { saved = it },
        )
        try {
            val original = engines()
            assertEquals("Download 175 MB", redux.downloadAction)
            assertFalse(original.select(redux.id))
            original.install(redux.id)
            assertEquals(phonon, original.active.value.info.id)
            assertTrue(original.select(redux.id))
            val restarted = engines()
            assertEquals(redux, restarted.active.value.info)
            model.remove()
            assertEquals(phonon, restarted.active.value.info.id)
            assertEquals(phonon, saved)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun phononBackendRequiresExplicitOptInAndSurvivesRestart() {
        val job = Job()
        var saved: String? = null
        var enabled = true
        fun engines(supported: Boolean = true) = DictationEngines(
            listOf(DictationEngine(DictationEngineCatalog.phonon, FakeModel(phonon, true))),
            CoroutineScope(job + Dispatchers.Unconfined),
            zigSupported = supported,
            savedBackend = saved,
            writeBackend = { saved = it },
            setZigEnabled = { enabled = it },
        )
        try {
            assertEquals(PhononBackend.Cpp, engines().phononBackend.value)
            assertFalse(enabled)
            saved = "unknown"
            val first = engines()
            assertEquals(PhononBackend.Cpp, first.phononBackend.value)
            assertTrue(first.selectPhononBackend(PhononBackend.Zig))
            assertTrue(enabled)
            assertEquals("zig", saved)
            val oldDevice = engines(supported = false)
            assertFalse(enabled)
            assertFalse(oldDevice.selectPhononBackend(PhononBackend.Zig))
            assertEquals(PhononBackend.Cpp, oldDevice.phononBackend.value)
            val restarted = engines()
            assertTrue(enabled)
            assertEquals(PhononBackend.Zig, restarted.phononBackend.value)
            assertTrue(restarted.selectPhononBackend(PhononBackend.Cpp))
            assertFalse(enabled)
            assertEquals("cpp", saved)
            assertEquals(PhononBackend.Cpp, engines().phononBackend.value)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun phononBackendCannotChangeUntilEveryPhononTakeReleases() {
        val job = Job()
        val writes = mutableListOf<String>()
        val applied = mutableListOf<Boolean>()
        try {
            val engines = DictationEngines(
                listOf(
                    DictationEngine(DictationEngineCatalog.phonon, FakeModel(phonon, true)),
                    DictationEngine(DictationEngineCatalog.whistle, FakeModel(whistle, true)),
                ),
                CoroutineScope(job + Dispatchers.Unconfined),
                zigSupported = true,
                writeBackend = { writes.add(it) },
                setZigEnabled = { applied.add(it) },
            )
            val first = engines.transcriber()
            val second = engines.transcriber()
            assertTrue(engines.phononHeld.value)
            assertTrue(engines.select(whistle))
            val other = engines.transcriber()
            first.release()
            first.release()
            engines.setVisible(false)
            assertFalse(engines.selectPhononBackend(PhononBackend.Zig))
            assertEquals(PhononBackend.Cpp, engines.phononBackend.value)
            assertTrue(writes.isEmpty())
            assertEquals(listOf(false), applied)
            second.release()
            assertFalse(engines.phononHeld.value)
            assertTrue(engines.selectPhononBackend(PhononBackend.Zig))
            assertTrue(engines.selectPhononBackend(PhononBackend.Zig))
            assertEquals(listOf("zig"), writes)
            assertEquals(listOf(false, true), applied)
            assertEquals(whistle, engines.active.value.info.id)
            other.release()
        } finally {
            job.cancel()
        }
    }

    @Test
    fun backendWriteFailureLeavesCurrentSelectionAndModelUnchanged() {
        val job = Job()
        var enabled = true
        try {
            val engines = DictationEngines(
                listOf(DictationEngine(DictationEngineCatalog.phonon, FakeModel(phonon, true))),
                CoroutineScope(job + Dispatchers.Unconfined),
                zigSupported = true,
                writeBackend = { error("storage unavailable") },
                setZigEnabled = { enabled = it },
            )
            try {
                engines.selectPhononBackend(PhononBackend.Zig)
                throw AssertionError("Expected preference write to fail")
            } catch (failure: IllegalStateException) {
                assertEquals("storage unavailable", failure.message)
            }
            assertFalse(enabled)
            assertEquals(PhononBackend.Cpp, engines.phononBackend.value)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun phononLanguageDefaultsToEnglishAndSurvivesRestart() {
        val job = Job()
        var savedLanguage: String? = null
        fun engines() = DictationEngines(
            listOf(DictationEngine(DictationEngineCatalog.phonon, FakeModel(phonon, true))),
            CoroutineScope(job + Dispatchers.Unconfined),
            readLanguage = { savedLanguage },
            writeLanguage = { savedLanguage = it },
        )
        try {
            val first = engines()
            assertEquals(DictationLanguage.English, first.phononLanguage.value)
            assertEquals("en", savedLanguage)

            first.setPhononLanguage(DictationLanguage.Auto)
            assertEquals(DictationLanguage.Auto, first.phononLanguage.value)
            assertEquals("auto", savedLanguage)

            val restarted = engines()
            assertEquals(DictationLanguage.Auto, restarted.phononLanguage.value)

            restarted.setPhononLanguage(DictationLanguage.English)
            assertEquals(DictationLanguage.English, restarted.phononLanguage.value)
            assertEquals("en", savedLanguage)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun heldTranscriberReportsEffectiveEngineTagAtomically() {
        val phononModel = FakeModel(phonon, installed = true)
        val whistleModel = FakeModel(whistle, installed = false)
        val job = Job()
        val scope = CoroutineScope(job + Dispatchers.Unconfined)
        try {
            val engines = DictationEngines(
                engines = listOf(
                    DictationEngine(DictationEngineCatalog.phonon, phononModel),
                    DictationEngine(DictationEngineCatalog.whistle, whistleModel),
                ),
                scope = scope,
                readPreference = { whistle },
                writePreference = {},
            )

            // Saved optional engine is not installed, so transcriber falls back to Phonon.
            val fallbackTake = engines.transcriber()
            assertEquals(
                DictationEngineTag(phonon, DictationEngineCatalog.phonon.shortLabel, optional = false),
                fallbackTake.engine,
            )

            whistleModel.install()
            assertTrue(engines.select(whistle))
            val whistleTake = engines.transcriber()
            assertEquals(
                DictationEngineTag(whistle, DictationEngineCatalog.whistle.shortLabel, optional = true),
                whistleTake.engine,
            )

            // Removing the optional engine while a take is held does not change the latched tag,
            // while the next take falls back to Phonon.
            whistleModel.remove()
            assertEquals(
                DictationEngineTag(whistle, DictationEngineCatalog.whistle.shortLabel, optional = true),
                whistleTake.engine,
            )
            val afterRemovalTake = engines.transcriber()
            assertEquals(
                DictationEngineTag(phonon, DictationEngineCatalog.phonon.shortLabel, optional = false),
                afterRemovalTake.engine,
            )

            fallbackTake.release()
            whistleTake.release()
            afterRemovalTake.release()
        } finally {
            job.cancel()
        }
    }

    /** A model that refuses to infer when it was hidden, like PhononModel's visibility check. */
    private class FakeModel(private val name: String, installed: Boolean) : DictationModel {
        private val state = MutableStateFlow<ModelInstallation>(
            if (installed) ModelInstallation.Installed else ModelInstallation.Absent,
        )
        override val installation: StateFlow<ModelInstallation> = state.asStateFlow()
        var visible = false
            private set

        override fun install(source: Uri?) {
            state.value = ModelInstallation.Installed
        }

        fun remove() {
            state.value = ModelInstallation.Absent
        }

        override fun cancelInstall() = Unit
        override fun dismissFailure() = Unit
        override fun setVisible(visible: Boolean) {
            this.visible = visible
        }

        override suspend fun transcribe(pcm: ShortArray, sampleRate: Int): String {
            if (!visible) throw CancellationException("$name is hidden.")
            return name
        }
    }
}
