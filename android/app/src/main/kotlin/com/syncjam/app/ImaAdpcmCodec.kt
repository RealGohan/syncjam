package com.syncjam.app

import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil

enum class AudioQualityTier(
    val id: String,
    val label: String,
    val opusBitrateBps: Int,
    val sampleRate: Int,
    val channels: Int,
    val captureReadsPerPacket: Int,
    val targetPrebufferMs: Long,
    val missingWaitMs: Long
) {
    HIGH(
        id = "high",
        label = "High",
        opusBitrateBps = 128_000,
        sampleRate = 48000,
        channels = 2,
        captureReadsPerPacket = 1,
        targetPrebufferMs = 240L,
        missingWaitMs = 110L
    ),
    MEDIUM(
        id = "medium",
        label = "Balanced",
        opusBitrateBps = 80_000,
        sampleRate = 24000,
        channels = 2,
        captureReadsPerPacket = 2,
        targetPrebufferMs = 260L,
        missingWaitMs = 125L
    ),
    LOW(
        id = "low",
        label = "Low 4G",
        opusBitrateBps = 48_000,
        sampleRate = 16000,
        channels = 1,
        captureReadsPerPacket = 2,
        targetPrebufferMs = 290L,
        missingWaitMs = 145L
    );

    companion object {
        fun fromId(id: String?): AudioQualityTier? =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) }

        fun inferFromStream(sampleRate: Int, channels: Int): AudioQualityTier = when {
            sampleRate <= 18000 || channels == 1 -> LOW
            sampleRate <= 28000 -> MEDIUM
            else -> HIGH
        }
    }
}

enum class AudioQualityMode(
    val id: String,
    val shortLabel: String,
    val menuLabel: String
) {
    LOW("low", "Low 4G", "Low 4G — Weak Internet (~48 kbps Opus)"),
    MEDIUM("medium", "Balanced", "Balanced — Standard 4G (~80 kbps Opus Stereo)"),
    HIGH("high", "High", "High — Wi-Fi / 5G (~128 kbps Opus Stereo)"),
    AUTO("auto", "Auto", "Auto — Adapts bitrate cleanly (48–128 kbps Opus)");

    companion object {
        private const val PREFS_NAME = "syncjam_prefs"
        private const val KEY_AUDIO_QUALITY_MODE = "audio_quality_mode"

        fun fromId(id: String?): AudioQualityMode =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO

        fun loadPreferred(context: Context): AudioQualityMode {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return fromId(prefs.getString(KEY_AUDIO_QUALITY_MODE, AUTO.id))
        }

        fun savePreferred(context: Context, mode: AudioQualityMode) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_AUDIO_QUALITY_MODE, mode.id).apply()
        }
    }
}

/**
 * Pure-Kotlin 4:1 IMA ADPCM packet encoder/decoder supporting legacy ('SJ') and
 * sequenced ('S2') frames, anti-aliased 48kHz downsampling, and packet-loss concealment.
 */
object ImaAdpcmCodec {
    private const val MAGIC_FIRST: Byte = 0x53 // 'S'
    private const val MAGIC_SECOND_LEGACY: Byte = 0x4A // 'J'
    private const val MAGIC_SECOND_SEQ: Byte = 0x32 // '2'

    data class DecodedPcm(
        val channels: Int,
        val sampleRate: Int,
        val frameCount: Int,
        val pcm: ShortArray,
        val sequenceNumber: Int = -1
    )

    private val INDEX_TABLE = intArrayOf(
        -1, -1, -1, -1, 2, 4, 6, 8,
        -1, -1, -1, -1, 2, 4, 6, 8
    )

    private val STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
        19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
        130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
        876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
        5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    )

    /**
     * Converts captured 48 kHz interleaved stereo PCM into the target quality tier using
     * boxcar anti-alias averaging to avoid high-frequency folding artifacts.
     */
    fun downsample48kStereo(
        src: ShortArray,
        sampleCount: Int,
        tier: AudioQualityTier
    ): ShortArray {
        val validCount = sampleCount - (sampleCount % 2)
        val srcFrames = validCount / 2
        if (srcFrames <= 0) return ShortArray(0)

        return when (tier) {
            AudioQualityTier.HIGH -> src.copyOf(validCount)
            AudioQualityTier.MEDIUM -> {
                val outFrames = srcFrames / 2
                val out = ShortArray(outFrames * 2)
                for (f in 0 until outFrames) {
                    val base = f * 4
                    out[f * 2] = ((src[base].toInt() + src[base + 2].toInt()) / 2).toShort()
                    out[f * 2 + 1] = ((src[base + 1].toInt() + src[base + 3].toInt()) / 2).toShort()
                }
                out
            }
            AudioQualityTier.LOW -> {
                val outFrames = srcFrames / 3
                val out = ShortArray(outFrames)
                for (f in 0 until outFrames) {
                    val base = f * 6
                    val sum = src[base].toInt() + src[base + 1].toInt() +
                        src[base + 2].toInt() + src[base + 3].toInt() +
                        src[base + 4].toInt() + src[base + 5].toInt()
                    out[f] = (sum / 6).coerceIn(-32768, 32767).toShort()
                }
                out
            }
        }
    }

    fun encodePacket(
        pcmInterleaved: ShortArray,
        sampleCount: Int,
        channels: Int = 2,
        sampleRate: Int = 48000,
        sequenceNumber: Int? = null
    ): ByteArray {
        val frameCount = sampleCount / channels
        val stateBase = if (sequenceNumber != null) 16 else 12
        val headerSize = stateBase + channels * 4
        val totalNibbles = frameCount * channels
        val payloadBytes = ceil(totalNibbles / 2.0).toInt()
        val out = ByteArray(headerSize + payloadBytes)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

        out[0] = MAGIC_FIRST
        out[1] = if (sequenceNumber != null) MAGIC_SECOND_SEQ else MAGIC_SECOND_LEGACY
        out[2] = channels.toByte()
        out[3] = 0
        buf.putInt(4, sampleRate)
        buf.putInt(8, frameCount)
        if (sequenceNumber != null) {
            buf.putInt(12, sequenceNumber)
        }

        val predictors = IntArray(channels)
        val stepIndices = IntArray(channels)

        for (ch in 0 until channels) {
            val initVal = if (frameCount > 0) pcmInterleaved[ch].toInt() else 0
            predictors[ch] = initVal
            stepIndices[ch] = 0
            val base = stateBase + ch * 4
            buf.putShort(base, initVal.coerceIn(-32768, 32767).toShort())
            out[base + 2] = 0
            out[base + 3] = 0
        }

        var nibbleIdx = 0
        for (frame in 0 until frameCount) {
            for (ch in 0 until channels) {
                val sample = pcmInterleaved[frame * channels + ch].toInt()
                var predictor = predictors[ch]
                var index = stepIndices[ch]
                var step = STEP_TABLE[index]

                var diff = sample - predictor
                var nibble = 0
                if (diff < 0) {
                    nibble = 8
                    diff = -diff
                }

                var vpdiff = step shr 3
                if (diff >= step) {
                    nibble = nibble or 4
                    diff -= step
                    vpdiff += step
                }
                step = step shr 1
                if (diff >= step) {
                    nibble = nibble or 2
                    diff -= step
                    vpdiff += step
                }
                step = step shr 1
                if (diff >= step) {
                    nibble = nibble or 1
                    vpdiff += step
                }

                predictor += if ((nibble and 8) != 0) -vpdiff else vpdiff
                predictor = predictor.coerceIn(-32768, 32767)
                index = (index + INDEX_TABLE[nibble]).coerceIn(0, 88)

                predictors[ch] = predictor
                stepIndices[ch] = index

                val byteOffset = headerSize + (nibbleIdx shr 1)
                if ((nibbleIdx and 1) == 0) {
                    out[byteOffset] = (nibble and 0x0F).toByte()
                } else {
                    out[byteOffset] = (out[byteOffset].toInt() or ((nibble and 0x0F) shl 4)).toByte()
                }
                nibbleIdx += 1
            }
        }

        return out
    }

    fun decodePacket(bytes: ByteArray): DecodedPcm? {
        if (bytes.size < 16 || bytes[0] != MAGIC_FIRST) return null
        val isSequenced = when (bytes[1]) {
            MAGIC_SECOND_SEQ -> true
            MAGIC_SECOND_LEGACY -> false
            else -> return null
        }

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val channels = bytes[2].toInt() and 0xFF
        if (channels < 1 || channels > 2) return null

        val sampleRate = buf.getInt(4)
        val frameCount = buf.getInt(8)
        val stateBase = if (isSequenced) 16 else 12
        val headerSize = stateBase + channels * 4
        if (bytes.size < headerSize) return null

        val seq = if (isSequenced) buf.getInt(12) else -1
        val requiredBytes = headerSize + ceil((frameCount * channels) / 2.0).toInt()
        if (sampleRate <= 0 || frameCount < 0 || bytes.size < requiredBytes) {
            return null
        }

        val predictors = IntArray(channels)
        val stepIndices = IntArray(channels)
        for (ch in 0 until channels) {
            val base = stateBase + ch * 4
            predictors[ch] = buf.getShort(base).toInt()
            stepIndices[ch] = (bytes[base + 2].toInt() and 0xFF).coerceIn(0, 88)
        }

        val pcm = ShortArray(frameCount * channels)
        var nibbleIdx = 0
        for (frame in 0 until frameCount) {
            for (ch in 0 until channels) {
                val byteVal = bytes[headerSize + (nibbleIdx shr 1)].toInt() and 0xFF
                val nibble = if ((nibbleIdx and 1) == 0) byteVal and 0x0F else (byteVal shr 4) and 0x0F
                nibbleIdx += 1

                var predictor = predictors[ch]
                val index = stepIndices[ch]
                val step = STEP_TABLE[index]

                var vpdiff = step shr 3
                if ((nibble and 4) != 0) vpdiff += step
                if ((nibble and 2) != 0) vpdiff += step shr 1
                if ((nibble and 1) != 0) vpdiff += step shr 2

                predictor += if ((nibble and 8) != 0) -vpdiff else vpdiff
                predictor = predictor.coerceIn(-32768, 32767)

                predictors[ch] = predictor
                stepIndices[ch] = (index + INDEX_TABLE[nibble]).coerceIn(0, 88)
                pcm[frame * channels + ch] = predictor.toShort()
            }
        }

        return DecodedPcm(channels, sampleRate, frameCount, pcm, seq)
    }

    /**
     * Generates a smoothly attenuated concealment frame from the last valid stereo/mono
     * samples so lost cellular frames do not emit sharp click/modem discontinuities.
     */
    fun generateConcealmentPcm(
        lastLeft: Short,
        lastRight: Short,
        channels: Int,
        frameCount: Int,
        consecutiveLosses: Int
    ): ShortArray {
        val ch = channels.coerceIn(1, 2)
        val count = frameCount.coerceAtLeast(1)
        val out = ShortArray(count * ch)
        if (consecutiveLosses > 4) return out

        var baseAtten = 1.0f
        repeat(consecutiveLosses - 1) { baseAtten *= 0.45f }
        var curL = lastLeft * baseAtten
        var curR = lastRight * baseAtten
        val perFrameStep = 0.994f

        for (i in 0 until count) {
            curL *= perFrameStep
            out[i * ch] = curL.toInt().coerceIn(-32768, 32767).toShort()
            if (ch == 2) {
                curR *= perFrameStep
                out[i * ch + 1] = curR.toInt().coerceIn(-32768, 32767).toShort()
            }
        }
        return out
    }
}
