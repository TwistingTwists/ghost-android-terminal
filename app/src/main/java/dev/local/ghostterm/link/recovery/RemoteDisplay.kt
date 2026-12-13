package dev.local.ghostterm.link

import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.TerminalSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Only confirmed frames are exposed to selection, copying and saved history. */
internal abstract class RemoteDisplay(resume: ResumeScreen?, previous: Frame?) : TerminalSession {
    protected val latest = MutableStateFlow(previous ?: Frame(emptyList(), 0xff101214.toInt(), null))
    protected val status = MutableStateFlow(LinkStatus.Connecting)
    @Volatile protected var routeAvailable = true
    fun routeChanged(available: Boolean) {
        routeAvailable = available
        if (!available) preview.clear()
    }
    protected val health = MutableStateFlow(0)
    protected val offlineScroll = MutableStateFlow(false)
    protected val progress = LinkProgress(resume)
    protected val preview = TypingPreview()
    final override val frame = latest.asStateFlow()
    final override var frames = 0L
        protected set

    fun observe(): StateFlow<LinkStatus> = status
    fun observeHealth(): StateFlow<Int> = health
    fun observeScroll(): StateFlow<Boolean> = offlineScroll
    fun observeMetrics() = progress.observeMetrics()
    fun observeUnread() = progress.observeUnread()
    fun typing() = preview
}
