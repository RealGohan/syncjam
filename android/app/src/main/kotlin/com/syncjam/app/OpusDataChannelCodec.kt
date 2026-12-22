package com.syncjam.app

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Framed Android MediaCodec ("audio/opus") encoder/decoder for WebRTC DataChannel transport.
 *
 * Packet framing:
 * - Config ('O','C'): ['O','C', tierOrdinal, flags, len0(u16LE), csd0, len1(u16LE), csd1, len2(u16LE), csd2]
 * - Frame  ('O','P'): ['O','P', channels, tierOrdinal, seq(i32LE), frameCount(u16LE), opusBytes...]
 */
object OpusPacketFormat {
    const val MAGIC_O: Byte = 0x4F // 'O'
    const val MAGIC_CONFIG: Byte = 0x43 // 'C'
    const val MAGIC_PACKET: Byte = 0x50 // 'P'

    fun isOpusConfig(bytes: ByteArray): Boolean =
        bytes.size >= 10 && bytes[0] == MAGIC_O && bytes[1] == MAGIC_CONFIG

    fun isOpusFrame(bytes: ByteArray): Boolean =
        bytes.size > 10 && bytes[0] == MAGIC_O && bytes[1] == MAGIC_PACKET

    fun buildConfigPacket(
        tierOrdinal: Int,
        csd0: ByteArray,
        csd1: ByteArray?,
        csd2: ByteArray?
    ): ByteArray {
        val c1 = csd1 ?: ByteArray(0)
        val c2 = csd2 ?: ByteArray(0)
        val total = 4 + 2 + csd0.size + 2 + c1.size + 2 + c2.size
        val out = ByteArray(total)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        out[0] = MAGIC_O
        out[1] = MAGIC_CONFIG
        out[2] = tierOrdinal.toByte()
        out[3] = 0
        var offset = 4
        buf.putShort(offset, csd0.size.toShort())
        offset += 2
        System.arraycopy(csd0, 0, out, offset, csd0.size)
        offset += csd0.size
        buf.putShort(offset, c1.size.toShort())
        offset += 2
        if (c1.isNotEmpty()) {
            System.arraycopy(c1, 0, out, offset, c1.size)
            offset += c1.size
        }
        buf.putShort(offset, c2.size.toShort())
        offset += 2
        if (c2.isNotEmpty()) {
            System.arraycopy(c2, 0, out, offset, c2.size)
        }
        return out
    }

    data class ParsedConfig(
        val tierOrdinal: Int,
        val csd0: ByteArray,
        val csd1: ByteArray?,
        val csd2: ByteArray?
    )

    fun parseConfigPacket(bytes: ByteArray): ParsedConfig? {
        if (!isOpusConfig(bytes)) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 4
        if (offset + 2 > bytes.size) return null
        val len0 = buf.getShort(offset).toInt() and 0xFFFF
        offset += 2
        if (len0 <= 0 || offset + len0 + 4 > bytes.size) return null
        val csd0 = bytes.copyOfRange(offset, offset + len0)
        offset += len0

        val len1 = buf.getShort(offset).toInt() and 0xFFFF
        offset += 2
        if (offset + len1 + 2 > bytes.size) return null
        val csd1 = if (len1 > 0) bytes.copyOfRange(offset, offset + len1) else null
        offset += len1

        val len2 = buf.getShort(offset).toInt() and 0xFFFF
        offset += 2
        if (offset + len2 > bytes.size) return null
        val csd2 = if (len2 > 0) bytes.copyOfRange(offset, offset + len2) else null

        return ParsedConfig(bytes[2].toInt() and 0xFF, csd0, csd1, csd2)
    }

    fun buildFramePacket(
        channels: Int,
        tierOrdinal: Int,
        seq: Int,
        frameCount: Int,
        opusPayload: ByteArray
    ): ByteArray {
        val out = ByteArray(10 + opusPayload.size)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        out[0] = MAGIC_O
        out[1] = MAGIC_PACKET
        out[2] = channels.toByte()
        out[3] = tierOrdinal.toByte()
        buf.putInt(4, seq)
        buf.putShort(8, frameCount.toShort())
        System.arraycopy(opusPayload, 0, out, 10, opusPayload.size)
        return out
    }

    data class ParsedFrame(
        val channels: Int,
        val tierOrdinal: Int,
        val seq: Int,
        val frameCount: Int,
        val payload: ByteArray
    )

    fun parseFramePacket(bytes: ByteArray): ParsedFrame? {
        if (!isOpusFrame(bytes)) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val channels = bytes[2].toInt() and 0xFF
        if (channels !in 1..2) return null
        val tierOrd = bytes[3].toInt() and 0xFF
        val seq = buf.getInt(4)
        val frameCount = buf.getShort(8).toInt() and 0xFFFF
        val payload = bytes.copyOfRange(10, bytes.size)
        if (payload.isEmpty() || frameCount <= 0) return null
        return ParsedFrame(channels, tierOrd, seq, frameCount, payload)
    }

    fun defaultOpusHead(sampleRate: Int = 48000, channels: Int = 2): ByteArray {
        val buf = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("OpusHead".toByteArray(Charsets.US_ASCII))
        buf.put(1) // version
        buf.put(channels.toByte())
        buf.putShort(312.toShort()) // standard 6.5ms @ 48kHz pre-skip
        buf.putInt(sampleRate)
        buf.putShort(0) // output gain
        buf.put(0) // mapping family 0
        return buf.array()
    }

    fun nsLongBuffer(ns: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(ns).array()
}

/**
 * Encodes 20ms 48 kHz stereo PCM chunks into Opus frames using Android's MediaCodec ("audio/opus").
 */
class OpusStreamEncoder(initialTier: AudioQualityTier) {
    private var codec: MediaCodec? = null
    private var currentTier: AudioQualityTier = initialTier
    private var ptsUs: Long = 0L
    private var cachedConfigPacket: ByteArray? = null
    private var csd0: ByteArray? = null
    private var csd1: ByteArray? = null
    private var csd2: ByteArray? = null
    var failed: Boolean = false
        private set

    init {
        initCodec(initialTier)
    }

    fun latestConfigPacket(): ByteArray? = cachedConfigPacket

    fun ensureTier(tier: AudioQualityTier): Boolean {
        if (tier == currentTier && codec != null) return false
        initCodec(tier)
        return true
    }

    private fun initCodec(tier: AudioQualityTier) {
        releaseCodecOnly()
        currentTier = tier
        ptsUs = 0L
        cachedConfigPacket = null
        csd0 = null
        csd1 = null
        csd2 = null
        val ok = runCatching {
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48000, 2).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, tier.opusBitrateBps)
                setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
            }
            enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            codec = enc
            captureFormatCsd(enc.outputFormat)
        }.isSuccess
        if (!ok) {
            failed = true
            releaseCodecOnly()
        }
    }

    private fun captureFormatCsd(format: MediaFormat?) {
        if (format == null) return
        val b0 = extractByteBuffer(format, "csd-0")
        val b1 = extractByteBuffer(format, "csd-1")
        val b2 = extractByteBuffer(format, "csd-2")
        if (b0 != null && b0.isNotEmpty()) csd0 = b0
        if (b1 != null && b1.isNotEmpty()) csd1 = b1
        if (b2 != null && b2.isNotEmpty()) csd2 = b2
        val head = csd0
        if (head != null && head.isNotEmpty()) {
            cachedConfigPacket = OpusPacketFormat.buildConfigPacket(currentTier.ordinal, head, csd1, csd2)
        }
    }

    private fun extractByteBuffer(format: MediaFormat, key: String): ByteArray? {
        if (!format.containsKey(key)) return null
        val bb = runCatching { format.getByteBuffer(key) }.getOrNull() ?: return null
        val dup = bb.duplicate()
        val arr = ByteArray(dup.remaining())
        dup.get(arr)
        return arr
    }

    data class EncodedResult(
        val configPacket: ByteArray? = null,
        val frames: List<ByteArray> = emptyList()
    )

    fun encodeFrame20ms(pcmShorts: ShortArray, sampleCount: Int): EncodedResult {
        val enc = codec ?: return EncodedResult()
        if (failed || sampleCount <= 0) return EncodedResult()
        return runCatching {
            var newlyBuiltConfig: ByteArray? = null
            val outFrames = mutableListOf<ByteArray>()
            val info = MediaCodec.BufferInfo()

            fun drainEncoder(firstWaitUs: Long) {
                var loops = 0
                while (loops < 16) {
                    loops += 1
                    val waitUs = if (outFrames.isEmpty() && loops == 1) firstWaitUs else 0L
                    val outIdx = enc.dequeueOutputBuffer(info, waitUs)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val prev = cachedConfigPacket
                            captureFormatCsd(enc.outputFormat)
                            if (cachedConfigPacket != null && !cachedConfigPacket.contentEquals(prev)) {
                                newlyBuiltConfig = cachedConfigPacket
                            }
                        }
                        outIdx >= 0 -> {
                            val outBuf = enc.getOutputBuffer(outIdx)
                            if (outBuf != null && info.size > 0) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val data = ByteArray(info.size)
                                outBuf.get(data)
                                if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                    if (csd0 == null) {
                                        csd0 = data
                                        val cfg = OpusPacketFormat.buildConfigPacket(currentTier.ordinal, data, csd1, csd2)
                                        cachedConfigPacket = cfg
                                        newlyBuiltConfig = cfg
                                    }
                                } else {
                                    outFrames.add(data)
                                }
                            }
                            enc.releaseOutputBuffer(outIdx, false)
                        }
                    }
                }
            }

            var inIdx = enc.dequeueInputBuffer(8000L)
            if (inIdx < 0) {
                drainEncoder(0L)
                inIdx = enc.dequeueInputBuffer(8000L)
            }
            if (inIdx >= 0) {
                val inBuf = enc.getInputBuffer(inIdx)
                if (inBuf != null) {
                    inBuf.clear()
                    inBuf.order(ByteOrder.LITTLE_ENDIAN)
                    val sb = inBuf.asShortBuffer()
                    val count = minOf(sampleCount, sb.remaining())
                    sb.put(pcmShorts, 0, count)
                    enc.queueInputBuffer(inIdx, 0, count * 2, ptsUs, 0)
                    ptsUs += 20_000L
                }
            }

            drainEncoder(10_000L)

            if (outFrames.isNotEmpty() && cachedConfigPacket == null) {
                val fallbackHead = OpusPacketFormat.defaultOpusHead(48000, 2)
                val cfg = OpusPacketFormat.buildConfigPacket(
                    currentTier.ordinal,
                    fallbackHead,
                    csd1 ?: OpusPacketFormat.nsLongBuffer(6_500_000L),
                    csd2 ?: OpusPacketFormat.nsLongBuffer(80_000_000L)
                )
                cachedConfigPacket = cfg
                newlyBuiltConfig = cfg
            }
            EncodedResult(configPacket = newlyBuiltConfig, frames = outFrames)
        }.getOrElse {
            failed = true
            releaseCodecOnly()
            EncodedResult()
        }
    }

    private fun releaseCodecOnly() {
        val enc = codec
        codec = null
        if (enc != null) {
            runCatching { enc.stop() }
            runCatching { enc.release() }
        }
    }

    fun release() {
        releaseCodecOnly()
        cachedConfigPacket = null
    }
}

/**
 * Decodes framed Android Opus packets back into 48 kHz interleaved 16-bit PCM.
 */
class OpusStreamDecoder {
    private var codec: MediaCodec? = null
    private var ptsUs: Long = 0L
    private var configuredCsd0: ByteArray? = null
    var failed: Boolean = false
        private set

    fun isReady(): Boolean = codec != null && !failed

    fun configure(config: OpusPacketFormat.ParsedConfig): Boolean {
        if (failed) return false
        if (codec != null && configuredCsd0 != null && configuredCsd0.contentEquals(config.csd0)) {
            return true
        }
        return initCodec(config.csd0, config.csd1, config.csd2)
    }

    fun ensureDefaultConfigured(): Boolean {
        if (codec != null) return !failed
        if (failed) return false
        return initCodec(
            OpusPacketFormat.defaultOpusHead(48000, 2),
            OpusPacketFormat.nsLongBuffer(6_500_000L),
            OpusPacketFormat.nsLongBuffer(80_000_000L)
        )
    }

    private fun initCodec(csd0: ByteArray, csd1: ByteArray?, csd2: ByteArray?): Boolean {
        release()
        val ok = runCatching {
            val dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48000, 2).apply {
                setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
                if (csd1 != null && csd1.isNotEmpty()) {
                    setByteBuffer("csd-1", ByteBuffer.wrap(csd1))
                }
                if (csd2 != null && csd2.isNotEmpty()) {
                    setByteBuffer("csd-2", ByteBuffer.wrap(csd2))
                }
            }
            dec.configure(fmt, null, null, 0)
            dec.start()
            codec = dec
            configuredCsd0 = csd0
            ptsUs = 0L
        }.isSuccess
        if (!ok) {
            failed = true
            release()
        }
        return ok
    }

    fun decodeFrame(opusPayload: ByteArray): ShortArray? {
        if (failed) return null
        if (codec == null && !ensureDefaultConfigured()) return null
        val dec = codec ?: return null
        return runCatching {
            val chunks = mutableListOf<ShortArray>()
            val info = MediaCodec.BufferInfo()

            fun drainDecoder(firstWaitUs: Long) {
                var loops = 0
                while (loops < 16) {
                    loops += 1
                    val waitUs = if (chunks.isEmpty() && loops == 1) firstWaitUs else 0L
                    val outIdx = dec.dequeueOutputBuffer(info, waitUs)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                        outIdx >= 0 -> {
                            val outBuf = dec.getOutputBuffer(outIdx)
                            if (outBuf != null && info.size >= 2) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                outBuf.order(ByteOrder.LITTLE_ENDIAN)
                                val sb = outBuf.asShortBuffer()
                                val shorts = ShortArray(sb.remaining())
                                sb.get(shorts)
                                if (shorts.isNotEmpty()) {
                                    chunks.add(shorts)
                                }
                            }
                            dec.releaseOutputBuffer(outIdx, false)
                        }
                    }
                }
            }

            var inIdx = dec.dequeueInputBuffer(8000L)
            if (inIdx < 0) {
                drainDecoder(0L)
                inIdx = dec.dequeueInputBuffer(8000L)
            }
            if (inIdx >= 0) {
                val inBuf = dec.getInputBuffer(inIdx)
                if (inBuf != null) {
                    inBuf.clear()
                    inBuf.put(opusPayload)
                    dec.queueInputBuffer(inIdx, 0, opusPayload.size, ptsUs, 0)
                    ptsUs += 20_000L
                }
            }

            drainDecoder(12_000L)

            when (chunks.size) {
                0 -> ShortArray(0)
                1 -> chunks[0]
                else -> {
                    val total = chunks.sumOf { it.size }
                    val merged = ShortArray(total)
                    var pos = 0
                    for (c in chunks) {
                        System.arraycopy(c, 0, merged, pos, c.size)
                        pos += c.size
                    }
                    merged
                }
            }
        }.getOrElse {
            failed = true
            release()
            null
        }
    }

    fun flush() {
        runCatching { codec?.flush() }
    }

    fun release() {
        val dec = codec
        codec = null
        configuredCsd0 = null
        if (dec != null) {
            runCatching { dec.stop() }
            runCatching { dec.release() }
        }
    }
}
