package dev.local.ghostterm.runtime

/**
 * Explicit speech/silence segmentation phase for [DictationChunks].
 *
 * ```text
 * BeforeCut(lastVoiceEnd = null)
 *   |--[voice detected]--> BeforeCut(lastVoiceEnd = captured)
 *   |--[pause cut]-------> CutAtPause
 *   |--[6s quietCut]-----> BeforeCut(lastVoiceEnd = remainingVoiceEnd?)
 *   |--[finish]----------> BeforeCut(null) (emits buffered audio if size > 0)
 *
 * CutAtPause
 *   |--[silence]---------> CutAtPause (finish() returns null; hasPendingAudio == false)
 *   |--[voice detected]--> ResumedAfterCut(lastVoiceEnd = captured)
 *   |--[6s quietCut]-----> BeforeCut(null) (emits quiet-cut chunk)
 *
 * ResumedAfterCut(lastVoiceEnd)
 *   |--[voice detected]--> ResumedAfterCut(lastVoiceEnd = captured)
 *   |--[pause cut]-------> CutAtPause
 *   |--[6s quietCut]-----> BeforeCut(lastVoiceEnd = remainingVoiceEnd?)
 *   |--[finish]----------> BeforeCut(null) (emits buffered audio if size > 0)
 * ```
 */
internal sealed interface ChunkPhase {
    data class BeforeCut(val lastVoiceEnd: Int? = null) : ChunkPhase
    data object CutAtPause : ChunkPhase
    data class ResumedAfterCut(val lastVoiceEnd: Int) : ChunkPhase
}

internal class DictationChunks(private val sampleRate: Int) {
    private val pause = sampleRate * 350 / 1000
    private val pausePadding = sampleRate * 240 / 1000
    private val sustainedSpeech = sampleRate * 60 / 1000
    private val minimumChunk = sampleRate * 1_400 / 1000
    private val pending = ShortArray(sampleRate * 6)
    private var size = 0
    private var consumed = 0
    private var loudSamples = 0

    internal var phase: ChunkPhase = ChunkPhase.BeforeCut()
        private set

    internal val hasPendingAudio: Boolean
        get() = when (phase) {
            ChunkPhase.CutAtPause -> false
            is ChunkPhase.BeforeCut, is ChunkPhase.ResumedAfterCut -> size > 0
        }

    val remaining: Int get() = pending.size - size

    private val recentLevels = LongArray(150)
    private var levelCount = 0
    private var nextLevel = 0
    private var framesUntilLevelUpdate = 10
    private var peakPower = 0L
    private var quietPower = 110L * 110

    fun append(chunk: ShortArray, count: Int): ShortArray? {
        require(count in 1..remaining && count <= chunk.size)
        chunk.copyInto(pending, size, endIndex = count)
        size += count
        val captured = consumed + size
        var power = 0L
        for (i in 0 until count) {
            val sample = chunk[i].toLong()
            power += sample * sample
        }
        val meanPower = power / count
        updateQuietPower(meanPower)
        loudSamples = if (meanPower > quietPower) loudSamples + count else 0
        if (loudSamples >= sustainedSpeech || meanPower > quietPower * 9) {
            phase = when (phase) {
                is ChunkPhase.BeforeCut -> ChunkPhase.BeforeCut(lastVoiceEnd = captured)
                ChunkPhase.CutAtPause,
                is ChunkPhase.ResumedAfterCut -> ChunkPhase.ResumedAfterCut(lastVoiceEnd = captured)
            }
        }

        val voiceEnd: Int? = when (val current = phase) {
            is ChunkPhase.BeforeCut -> current.lastVoiceEnd
            is ChunkPhase.ResumedAfterCut -> current.lastVoiceEnd
            ChunkPhase.CutAtPause -> null
        }
        val pauseCutCount = if (
            voiceEnd != null &&
            voiceEnd > consumed &&
            voiceEnd + pausePadding - consumed >= minimumChunk &&
            captured - voiceEnd >= pause
        ) {
            voiceEnd + pausePadding - consumed
        } else {
            null
        }
        return when {
            pauseCutCount != null -> {
                val result = take(pauseCutCount)
                phase = ChunkPhase.CutAtPause
                result
            }
            remaining == 0 -> {
                val result = take(quietCut())
                phase = ChunkPhase.BeforeCut(lastVoiceEnd = voiceEnd?.takeIf { it > consumed })
                result
            }
            else -> null
        }
    }

    fun finish(): ShortArray? {
        if (!hasPendingAudio) return null
        val tail = take(size)
        phase = ChunkPhase.BeforeCut()
        return tail
    }

    private fun take(count: Int): ShortArray {
        val result = pending.copyOf(count)
        pending.copyInto(pending, startIndex = count, endIndex = size)
        size -= count
        consumed += count
        return result
    }

    private fun quietCut(): Int {
        val step = sampleRate / 50
        val width = step * 3
        // Find a low-energy spot in the last second while keeping audio on both sides of the cut.
        var best = size - width / 2
        var lowestPower = Long.MAX_VALUE
        for (start in size - width downTo size - sampleRate step step) {
            var energy = 0L
            for (index in start until start + width) {
                val sample = pending[index].toLong()
                energy += sample * sample
            }
            if (energy < lowestPower) {
                lowestPower = energy
                best = start + width / 2
            }
        }
        return best
    }

    private fun updateQuietPower(power: Long) {
        if (power == 0L) return
        peakPower = maxOf(power, peakPower * 999 / 1_000)
        recentLevels[nextLevel] = power
        nextLevel = (nextLevel + 1) % recentLevels.size
        levelCount = minOf(levelCount + 1, recentLevels.size)
        if (--framesUntilLevelUpdate != 0) return

        framesUntilLevelUpdate = 10
        if (levelCount < 20) return
        val levels = recentLevels.copyOf(levelCount)
        levels.sort()
        val estimatedNoise = levels[levelCount / 10]
        // Cap the gate below the recent peak so steady speech still counts in a window without silence.
        quietPower = maxOf(110L * 110, minOf(estimatedNoise * 9, peakPower / 9))
    }
}
