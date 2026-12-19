package dev.local.ghostterm.ui.workspace

import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import dev.local.ghostterm.core.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test

class SetupRequestsTest {
    @Test fun completedSetupIsConsumedOnceByTheReplacementActivity() {
        val result = CompletableDeferred<DistroState>()
        var calls = 0
        val distros = object : Distros {
            override val states = MutableStateFlow(emptyMap<Environment, DistroState>())
            override suspend fun ready(environment: Environment, rerunSetup: Boolean): DistroState {
                calls++
                return result.await()
            }
            override fun cancel(environment: Environment) = Unit
        }
        val opened = mutableListOf<Environment>()
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity {
                val requests = ViewModelProvider(it)[SetupRequests::class.java]
                requests.start(Environment.Alpine, false, distros, requests.managementFeedback)
                requests.start(Environment.Alpine, false, distros, requests.managementFeedback)
                result.complete(DistroState.Ready)
            }
            repeat(2) {
                scenario.recreate()
                scenario.onActivity { activity ->
                    ViewModelProvider(activity)[SetupRequests::class.java].deliver(activity.lifecycle) { opened.add(it) }
                }
            }
            assertEquals(1, calls)
            assertEquals(listOf(Environment.Alpine), opened)
        }
    }
}
