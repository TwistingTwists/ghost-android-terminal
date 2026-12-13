package dev.local.ghostterm.core.input

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

sealed interface PasteState {
    sealed interface Active : PasteState
    sealed interface Finished : PasteState
    data object Preparing : Active
    data class Copying(val bytes: Long) : Active
    data class Uploading(val bytes: Long) : Active
    data object WaitingForHost : Active
    data object UploadUnconfirmed : Finished
    data object Submitting : Active
    data object PathSent : Finished
    data object SavedOnly : Finished
    data object PathUnconfirmed : Finished
    data class Failed(val reason: String) : Finished
    data object Cancelled : Finished
    data object EnterBlocked : Finished
}

/** A distinct receipt even if two operations produced identical messages. */
class PasteNotice internal constructor(val result: PasteState.Finished)

data class PasteStatus(val active: PasteState.Active? = null, val notice: PasteNotice? = null)

/** Only progress may be conflated. Completion and dismissal run on the owning UI thread. */
internal class PasteStatusMachine {
    private val current = MutableStateFlow(PasteStatus())
    private val waiting = ArrayDeque<PasteNotice>()
    private val states = current.asStateFlow()
    fun observe() = states

    fun progress(step: PasteState.Active) = current.update { it.copy(active = step) }

    fun failed(error: Exception) {
        finish(when (current.value.active) {
            PasteState.WaitingForHost -> if (error is ImageRejected)
                PasteState.Failed(error.message ?: "Host declined the image.") else PasteState.UploadUnconfirmed
            is PasteState.Uploading -> PasteState.Failed(error.message ?: "Image upload failed.")
            PasteState.Submitting -> PasteState.PathUnconfirmed
            PasteState.Preparing, is PasteState.Copying -> PasteState.Failed(error.message ?: "Image copy failed.")
            null -> PasteState.Failed(error.message ?: "Paste unconfirmed.")
        })
    }

    fun finish(result: PasteState.Finished) {
        current.update { it.copy(active = null) }
        notify(result)
    }

    fun notify(result: PasteState.Finished) {
        val notice = PasteNotice(result)
        val shown = current.value.notice
        if (result == PasteState.EnterBlocked && (shown?.result == result || waiting.lastOrNull()?.result == result)) return
        if (shown == null) current.update { it.copy(notice = notice) }
        else waiting.addLast(notice)
    }

    fun dismiss(notice: PasteNotice) {
        if (current.value.notice !== notice) return
        val next = waiting.removeFirstOrNull()
        current.update { it.copy(notice = next) }
    }
}
