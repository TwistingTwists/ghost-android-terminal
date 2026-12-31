package dev.local.ghostterm.runtime.dictation

import android.net.Uri
import dev.local.ghostterm.core.dictation.DictationEngineTag
import dev.local.ghostterm.core.dictation.DictationLanguage
import dev.local.ghostterm.core.dictation.TranscriptionStream
import dev.local.ghostterm.runtime.DictationModel
import dev.local.ghostterm.runtime.ModelInstallation
import java.io.File
import java.nio.file.Files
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
    private val otherInfo = DictationEngineInfo("other", "Other", "Other", "Test engine", optional = true)
    private val otherId = otherInfo.id
    private val known = setOf(phonon, otherId)

    @Test
    fun theShippedDefaultIsPhonon() {
        assertEquals(phonon, resolveDictationEngine(preferred = null, ready = emptySet(), known = known))
    }

    @Test
    fun anUnknownSavedEngineFallsBackToPhonon() {
        assertEquals(phonon, resolveDictationEngine(preferred = "nope", ready = setOf(otherId), known = known))
    }

    @Test
    fun aSavedOptionalEngineOnlyWinsWhileItIsReady() {
        assertEquals(phonon, resolveDictationEngine(preferred = otherId, ready = emptySet(), known = known))
        assertEquals(otherId, resolveDictationEngine(preferred = otherId, ready = setOf(otherId), known = known))
    }

    @Test
    fun phononStaysSelectedBeforeItsFirstInstall() {
        assertEquals(phonon, resolveDictationEngine(preferred = phonon, ready = emptySet(), known = known))
        assertEquals(phonon, resolveDictationEngine(preferred = phonon, ready = setOf(phonon), known = known))
    }

    @Test
    fun anOptionalEngineCannotBeSelectedBeforeItIsInstalled() {
        assertFalse(canSelectDictationEngine(otherInfo, installed = false))
        assertTrue(canSelectDictationEngine(otherInfo, installed = true))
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
        val otherModel = FakeModel(otherId, installed = false)
        val job = Job()
        val scope = CoroutineScope(job + Dispatchers.Unconfined)
        try {
            val engines = DictationEngines(
                engines = listOf(
                    DictationEngine(DictationEngineCatalog.phonon, phonon),
                    DictationEngine(otherInfo, otherModel),
                ),
                scope = scope,
                readPreference = { DictationEngineCatalog.PhononId },
                writePreference = {},
            )
            engines.setVisible(true)
            assertTrue(phonon.visible)
            assertFalse(otherModel.visible)

            val take = engines.transcriber()
            assertEquals("phonon", take.transcribe(shortArrayOf(1), 16_000))

            otherModel.install()
            assertTrue(engines.select(otherId))
            // Selecting another engine opens it, but the running take still holds Phonon open.
            assertTrue(otherModel.visible)
            assertTrue(phonon.visible)
            assertEquals("phonon", take.transcribe(shortArrayOf(1), 16_000))

            engines.setVisible(false)
            assertFalse(otherModel.visible)
            assertEquals("phonon", take.transcribe(shortArrayOf(1), 16_000))
            take.release()
            take.release()
            assertFalse(phonon.visible)
            engines.setVisible(true)
            assertFalse(phonon.visible)
            assertTrue(otherModel.visible)

            // The next take latches the newly selected engine.
            assertEquals(
                otherId,
                engines.transcriber().transcribe(shortArrayOf(1), 16_000),
            )
        } finally {
            job.cancel()
        }
    }

    @Test
    fun tinyAsrRequiresExplicitSelectionAndKeepsItsStreamThroughEngineSwitch() = runBlocking {
        val info = DictationEngineCatalog.tinyAsr
        val model = FakeModel(info.id, installed = false)
        val streaming = object : DictationModel by model {
            override fun openStream() = object : TranscriptionStream {
                override suspend fun push(pcm: ShortArray, sampleRate: Int) = model.transcribe(pcm, sampleRate)
                override suspend fun finish() = if (model.visible) "final" else error("Engine closed too early")
                override suspend fun close() = Unit
            }
        }
        val job = Job()
        try {
            val engines = DictationEngines(
                listOf(
                    DictationEngine(DictationEngineCatalog.phonon, FakeModel(phonon, installed = true)),
                    DictationEngine(info, streaming),
                ),
                CoroutineScope(job + Dispatchers.Unconfined),
            )
            engines.setVisible(true)
            assertFalse(engines.select(info.id))
            model.install()
            assertEquals(phonon, engines.active.value.info.id)
            assertTrue(engines.select(info.id))
            val take = engines.transcriber()
            val stream = checkNotNull(take.openStream())
            assertEquals(info.id, stream.push(shortArrayOf(1), 16_000))
            assertTrue(engines.select(phonon))
            engines.setVisible(false)
            assertEquals("final", stream.finish())
            stream.close()
            take.release()
            assertFalse(model.visible)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun theDefaultEngineIsNotOptional() {
        assertFalse(DictationEngineCatalog.phonon.optional)
        assertTrue(otherInfo.optional)
    }

    @Test
    fun retiredEnginePreferencesAreRepairedEvenBeforePhononIsInstalled() {
        for (retired in listOf("whistle", "cohere-nano-redux")) {
            var saved = retired
            val writes = mutableListOf<String>()
            repeat(2) {
                val job = Job()
                try {
                    val engines = DictationEngines(
                        listOf(DictationEngine(DictationEngineCatalog.phonon, FakeModel(phonon, false))),
                        CoroutineScope(job + Dispatchers.Unconfined),
                        readPreference = { saved },
                        writePreference = { saved = it; writes.add(it) },
                    )
                    assertFalse(engines.select(retired))
                    assertEquals(phonon, engines.active.value.info.id)
                    assertEquals(ModelInstallation.Absent, engines.active.value.model.installation.value)
                    assertEquals(phonon, saved)
                } finally {
                    job.cancel()
                }
            }
            assertEquals(listOf(phonon), writes)
        }
    }

    @Test
    fun upgradeRemovesOnlyRetiredWeightsAndPartialDownloads() {
        val root = Files.createTempDirectory("dictation").toFile()
        try {
            val retired = listOf(
                "whistle-v1/whistle.cact", "whistle-download.part", "whistle-download/whistle.cact",
                "cohere-nano-redux-v1/cohere-nano-redux.bin", "cohere-nano-redux-download.part",
                "cohere-nano-redux-download/cohere-nano-redux.bin",
            )
            val kept = listOf("phonon-v1/weights", "whistle-v1/unrelated", "whistle.cact")
            for (path in retired + kept) {
                val file = File(root, path)
                requireNotNull(file.parentFile).mkdirs()
                file.writeText("model")
            }
            repeat(2) { removeRetiredDictationWeights(root) }
            for (path in retired) assertFalse(File(root, path).exists())
            for (path in kept) assertEquals("model", File(root, path).readText())
        } finally {
            root.deleteRecursively()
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
                    DictationEngine(otherInfo, FakeModel(otherId, true)),
                ),
                CoroutineScope(job + Dispatchers.Unconfined),
                zigSupported = true,
                writeBackend = { writes.add(it) },
                setZigEnabled = { applied.add(it) },
            )
            val first = engines.transcriber()
            val second = engines.transcriber()
            assertTrue(engines.phononHeld.value)
            assertTrue(engines.select(otherId))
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
            assertEquals(otherId, engines.active.value.info.id)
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
        val otherModel = FakeModel(otherId, installed = false)
        val job = Job()
        val scope = CoroutineScope(job + Dispatchers.Unconfined)
        try {
            val engines = DictationEngines(
                engines = listOf(
                    DictationEngine(DictationEngineCatalog.phonon, phononModel),
                    DictationEngine(otherInfo, otherModel),
                ),
                scope = scope,
                readPreference = { otherId },
                writePreference = {},
            )

            // Saved optional engine is not installed, so transcriber falls back to Phonon.
            val fallbackTake = engines.transcriber()
            assertEquals(
                DictationEngineTag(phonon, DictationEngineCatalog.phonon.shortLabel, optional = false),
                fallbackTake.engine,
            )

            otherModel.install()
            assertTrue(engines.select(otherId))
            val otherTake = engines.transcriber()
            assertEquals(
                DictationEngineTag(otherId, otherInfo.shortLabel, optional = true),
                otherTake.engine,
            )

            // Removing the optional engine while a take is held does not change the latched tag,
            // while the next take falls back to Phonon.
            otherModel.remove()
            assertEquals(
                DictationEngineTag(otherId, otherInfo.shortLabel, optional = true),
                otherTake.engine,
            )
            val afterRemovalTake = engines.transcriber()
            assertEquals(
                DictationEngineTag(phonon, DictationEngineCatalog.phonon.shortLabel, optional = false),
                afterRemovalTake.engine,
            )

            fallbackTake.release()
            otherTake.release()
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
