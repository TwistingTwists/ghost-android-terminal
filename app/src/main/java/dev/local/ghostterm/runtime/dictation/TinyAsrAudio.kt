package dev.local.ghostterm.runtime

/** One microphone clock per take. Carry fractional sample coverage across recorder reads. */
internal class TinyAsrAudio {
    private companion object {
        const val RATE = 16_000
        // Allow a final recorder buffer at the two-minute cutoff.
        const val MAX_SAMPLES = RATE * 121
    }

    private var rate = 0
    private var occupied = 0
    private var sum = 0L
    private var samples = FloatArray(0)
    private var size = 0

    fun convert(pcm: ShortArray, sampleRate: Int): FloatArray {
        require(sampleRate == RATE || sampleRate == 44_100 || sampleRate == 48_000)
        require(rate == 0 || rate == sampleRate)
        rate = sampleRate
        if (rate == RATE) return FloatArray(pcm.size) { pcm[it] / 32768f }

        // Average over each output sample interval. Input samples cover RATE ticks
        // each and output samples cover sampleRate ticks, even at 44.1 kHz.
        val result = FloatArray(((occupied + pcm.size.toLong() * RATE) / rate).toInt())
        var index = 0
        for (sample in pcm) {
            val ticks = minOf(RATE, rate - occupied)
            sum += sample.toLong() * ticks
            occupied += ticks
            if (occupied == rate) {
                result[index++] = sum / (rate * 32768f)
                occupied = RATE - ticks
                sum = sample.toLong() * occupied
            }
        }
        return result
    }

    fun append(pcm: ShortArray, sampleRate: Int): FloatArray {
        val frame = convert(pcm, sampleRate)
        val end = size + frame.size
        check(end <= MAX_SAMPLES) { "TinyASR recording exceeds two minutes." }
        if (end > samples.size) {
            samples = samples.copyOf(maxOf(RATE, end, samples.size * 2).coerceAtMost(MAX_SAMPLES))
        }
        frame.copyInto(samples, size)
        size = end
        return frame
    }

    fun recording(): FloatArray = if (size == samples.size) samples else samples.copyOf(size)
}
