package dev.local.ghostterm.link

import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.link.transport.LinkProgress
import dev.local.ghostterm.link.transport.LinkStatus
import dev.local.ghostterm.link.transport.ResumeScreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Only confirmed frames are exposed to selection, copying and saved history. */
internal abstract class RemoteDisplay(resume: ResumeScreen?, previous: Frame?) : TerminalSession {
    protected val latest = MutableStateFlow(previous ?: Frame(emptyList(), 0xff101214.toInt(), null))
    protected val status = MutableStateFlow(LinkStatus.Connecting)
    protected val slow = MutableStateFlow(false)
    protected val offlineScroll = MutableStateFlow(false)
    protected val progress = LinkProgress(resume)
    protected val preview = TypingPreview()
    final override val frame = latest.asStateFlow()
    final override var frames = 0L
        protected set

    fun observe(): StateFlow<LinkStatus> = status
    fun observeSlow(): StateFlow<Boolean> = slow
    fun observeScroll(): StateFlow<Boolean> = offlineScroll
    fun observeMetrics() = progress.observeMetrics()
    fun observeUnread() = progress.observeUnread()
    fun typing() = preview
}
