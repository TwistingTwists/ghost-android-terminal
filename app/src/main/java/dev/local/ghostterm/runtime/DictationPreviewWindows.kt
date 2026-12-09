package dev.local.ghostterm.runtime

internal data class DictationAudioSpan(val start: Int, val end: Int)

internal class DictationPreviewWindows(private val sampleRate: Int) {
    private val pause = sampleRate * 350 / 1000
    private val pausePadding = sampleRate * 240 / 1000
    private val sustainedSpeech = sampleRate * 60 / 1000
    private val minimumSpeech = sampleRate * 600 / 1000
    private val continuousInterval = sampleRate * 5
    private val maxPreviewSamples = sampleRate * 6

    private val recentLevels = LongArray(150)
    private var levelCount = 0
    private var nextLevel = 0
    private var framesUntilLevelUpdate = 10
    private var peakPower = 0L
    private var quietPower = 110L * 110

    private var firstVoice = -1
    private var lastVoiceEnd = 0
    private var loudSamples = 0
    private var latestPreviewEnd = 0
    private var latestPreviewAt = 0

    fun capture(chunk: ShortArray, count: Int, captured: Int): DictationAudioSpan? {
        if (count == 0) return null
        var power = 0L
        for (i in 0 until count) {
            val sample = chunk[i].toLong()
            power += sample * sample
        }
        val meanPower = power / count
        updateQuietPower(meanPower)
        loudSamples = if (meanPower > quietPower) loudSamples + count else 0
        if (loudSamples >= sustainedSpeech || meanPower > quietPower * 9) {
            if (firstVoice < 0) firstVoice = captured - loudSamples
            lastVoiceEnd = captured
        }
        if (firstVoice < 0 || lastVoiceEnd - firstVoice < minimumSpeech) return null
        val paused = captured - lastVoiceEnd >= pause
        if (!paused && captured - latestPreviewAt < continuousInterval) return null

        val end = if (paused) lastVoiceEnd + pausePadding else captured
        if (end <= latestPreviewEnd) return null
        latestPreviewEnd = end
        latestPreviewAt = captured
        return DictationAudioSpan(maxOf(0, end - maxPreviewSamples), end)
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

    fun quietRms(): Int = kotlin.math.sqrt(quietPower.toDouble()).toInt()

    fun quietMillis(captured: Int): Int = ((captured - lastVoiceEnd) * 1000L / sampleRate).toInt()

    fun finalSpan(captured: Int): DictationAudioSpan {
        val end = if (firstVoice >= 0 && captured - lastVoiceEnd >= pause) {
            maxOf(lastVoiceEnd + pausePadding, latestPreviewEnd)
        } else captured
        return DictationAudioSpan(0, end)
    }
}
