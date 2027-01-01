package dev.navis.agent.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/** Bounded mono PCM16 clips. Keep bytes in memory until the user chooses an export. */
internal object Wav {
    const val RATE = 16_000
    const val MAX_BYTES = 120 * RATE * 2
    const val HEADER = 44

    fun encode(pcm: ByteArray): ByteArray {
        require(pcm.isNotEmpty() && pcm.size <= MAX_BYTES && pcm.size % 2 == 0)
        return ByteBuffer.allocate(HEADER + pcm.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + pcm.size)
            put("WAVEfmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(RATE)
            putInt(RATE * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray())
            putInt(pcm.size)
            put(pcm)
        }.array()
    }

    fun level(pcm: ByteArray, count: Int): Float {
        var peak = 0
        for (i in 1 until count step 2) {
            val sample = (pcm[i].toInt() shl 8) or (pcm[i - 1].toInt() and 0xff)
            peak = maxOf(peak, abs(sample))
        }
        return sqrt(peak / 32768f)
    }
}
