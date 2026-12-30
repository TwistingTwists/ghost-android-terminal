package dev.local.ghostterm.ui.terminal

import androidx.compose.runtime.staticCompositionLocalOf
import dev.local.ghostterm.async.NoticeReceipt
import dev.local.ghostterm.config.ConfigStore
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.core.FeedbackNotice
import dev.local.ghostterm.core.FeedbackTone
import dev.local.ghostterm.core.dictation.Corrections
import dev.local.ghostterm.core.dictation.Recorder
import dev.local.ghostterm.core.dictation.Transcriber
import dev.local.ghostterm.io.AppDispatchers
import dev.local.ghostterm.runtime.DictationStore
import dev.local.ghostterm.runtime.dictation.DictationEngines
import dev.local.ghostterm.ui.notices.NoticeCandidate
import dev.local.ghostterm.ui.notices.NoticeSourceOrder
import dev.local.ghostterm.ui.notices.NoticeTone
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.StateFlow

/** Shared by the local and linked terminal surfaces and their settings. */
internal interface TerminalServices : SessionInputServices {
    val dispatchers: AppDispatchers
    val localWork: LocalSessionWork
    val config: ConfigStore
    /** Whether the terminal draws in light colours. The app around it stays dark. */
    val lightTerminal: StateFlow<Boolean>
    val dictationStore: DictationStore
    val dictationEngines: DictationEngines
    override val recorder: Recorder
    override val io: CoroutineDispatcher get() = dispatchers.io
    override val corrections: Corrections get() = dictationStore
    override fun transcriber(): Transcriber = dictationEngines.transcriber()
}

internal val LocalTerminalServices = staticCompositionLocalOf<TerminalServices> {
    error("Terminal services missing")
}

internal fun feedbackNoticeCandidate(
    feedback: Feedback,
    receipt: NoticeReceipt<FeedbackNotice>,
    hostId: String = "",
): NoticeCandidate = NoticeCandidate(
    id = receipt.id,
    admittedAtMs = receipt.admittedAtMs,
    source = NoticeSourceOrder.ACTION_FEEDBACK,
    hostId = hostId,
    text = receipt.value.message,
    tone = when (receipt.value.tone) {
        FeedbackTone.Info -> NoticeTone.Info
        FeedbackTone.Success -> NoticeTone.Success
        FeedbackTone.Warning -> NoticeTone.Warning
        FeedbackTone.Error -> NoticeTone.Error
    },
    omitted = receipt.omitted,
    dismiss = { feedback.dismiss(receipt.id) },
    present = feedback::present,
    hide = feedback::hide,
)
