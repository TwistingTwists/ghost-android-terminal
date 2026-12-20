package dev.local.ghostterm.config

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.local.ghostterm.core.config.DictationConfig
import dev.local.ghostterm.core.config.formatDictationConfig
import dev.local.ghostterm.core.dictation.DictationLanguage
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConfigDirectoryTest {
    @Test fun simultaneousGuestEditsReloadBothFilesAndInvalidDictationKeepsLastLanguage() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "config-test-${UUID.randomUUID()}")
        val job = Job()
        try {
            val directory = ConfigDirectory(CoroutineScope(job), File(root, "config"))
            val terminal = ConfigStore(context, directory, historyStore = ConfigHistory(File(root, "history")))
            val dictation = DictationConfigStore(directory)
            val text = terminal.state().text + "\n# guest edit\n"
            val auto = DictationConfig(language = DictationLanguage.Auto)
            ConfigFiles(terminal.file).replace(text)
            ConfigFiles(dictation.file).replace(formatDictationConfig(auto))

            withTimeout(5_000) {
                terminal.observe().first { it.text == text }
                dictation.observe().first { it.valid && it.active == auto }
                ConfigFiles(dictation.file).replace("[dictation]\nlanguage = \"invalid\"")
                val rejected = dictation.observe().first { !it.valid }
                assertEquals(auto, rejected.active)
            }
        } finally {
            job.cancelAndJoin()
            root.deleteRecursively()
        }
    }
}
