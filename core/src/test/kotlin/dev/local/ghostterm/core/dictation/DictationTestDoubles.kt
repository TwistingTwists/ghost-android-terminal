package dev.local.ghostterm.core.dictation

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout

/** A corrections store that records every save and hands them out in order. */
internal class TestCorrections(private val aliases: List<DictationAlias> = emptyList()) : Corrections {
    var failSave = false
    val saved = mutableListOf<DictationCorrection>()
    private val pending = Channel<DictationCorrection>(Channel.UNLIMITED)

    suspend fun next(): DictationCorrection = withTimeout(2_000) { pending.receive() }

    override suspend fun aliases() = aliases

    override suspend fun saveCorrection(correction: DictationCorrection) {
        check(!failSave) { "Database unavailable." }
        saved += correction
        pending.trySend(correction)
    }
}
