package com.syncjam.app

import android.content.Context
import android.media.AudioAttributes
import org.json.JSONArray
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.AudioDeviceModule
import org.webrtc.audio.JavaAudioDeviceModule

object WebRtcIceHelper {
    private const val OPUS_FIELD_TRIALS =
        "WebRTC-AudioDevicePlayoutBufferSizeFactor/4.0/" +
            "WebRTC-Audio-OpusDecodeStereoByDefault/Enabled/" +
            "WebRTC-Audio-OpusGeneratePlc/Enabled/" +
            "WebRTC-Audio-MinimizeResamplingOnMobile/Enabled/"

    val DEFAULT_STUN_URLS = listOf(
        "stun:stun.l.google.com:19302",
        "stun:stun1.l.google.com:19302",
        "stun:stun2.l.google.com:19302",
        "stun:stun.cloudflare.com:3478"
    )

    fun defaultIceServers(): List<PeerConnection.IceServer> = listOf(
        PeerConnection.IceServer.builder(DEFAULT_STUN_URLS).createIceServer()
    )

    fun buildRtcConfig(iceServers: List<PeerConnection.IceServer>): PeerConnection.RTCConfiguration {
        return PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            iceCandidatePoolSize = 2
            enableIceGatheringOnAnyAddressPorts = true
            audioJitterBufferMaxPackets = 120
            audioJitterBufferFastAccelerate = false
        }
    }

    /**
     * Builds a PeerConnectionFactory locked to stereo 48 kHz USAGE_MEDIA / CONTENT_TYPE_MUSIC
     * (never voice-call SCO mode) with a 4x AudioTrack hardware buffer and Opus music tuning.
     */
    fun createMediaPeerConnectionFactory(
        context: Context,
        audioBufferCallback: JavaAudioDeviceModule.AudioBufferCallback? = null,
        audioTrackErrorCallback: JavaAudioDeviceModule.AudioTrackErrorCallback? = null,
        disableMicAudioRecord: Boolean = false
    ): Pair<PeerConnectionFactory, AudioDeviceModule?> {
        val appContext = context.applicationContext
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext)
                .setFieldTrials(OPUS_FIELD_TRIALS)
                .createInitializationOptions()
        )
        val adm = runCatching {
            val mediaAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val builder = JavaAudioDeviceModule.builder(appContext)
                .setInputSampleRate(48000)
                .setOutputSampleRate(48000)
                .setUseStereoInput(true)
                .setUseStereoOutput(true)
                .setUseHardwareAcousticEchoCanceler(false)
                .setUseHardwareNoiseSuppressor(false)
                .setUseLowLatency(false)
                .setEnableVolumeLogger(false)
                .setAudioAttributes(mediaAttrs)
            if (audioBufferCallback != null) {
                builder.setAudioBufferCallback(audioBufferCallback)
            }
            if (audioTrackErrorCallback != null) {
                builder.setAudioTrackErrorCallback(audioTrackErrorCallback)
            }
            val module = builder.createAudioDeviceModule()
            if (disableMicAudioRecord) {
                module.setAudioRecordEnabled(false)
            }
            module
        }.getOrNull()

        val factoryBuilder = PeerConnectionFactory.builder()
            .setFieldTrials(OPUS_FIELD_TRIALS)
        if (adm != null) {
            factoryBuilder.setAudioDeviceModule(adm)
        }
        return factoryBuilder.createPeerConnectionFactory() to adm
    }

    /**
     * Disables WebRTC's software speech DSP (AEC, AGC, NS, HPF) so music passes clean and full-range.
     */
    fun createMusicAudioSourceConstraints(): MediaConstraints {
        return MediaConstraints().apply {
            optional.add(MediaConstraints.KeyValuePair("googEchoCancellation", "false"))
            optional.add(MediaConstraints.KeyValuePair("googAutoGainControl", "false"))
            optional.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "false"))
            optional.add(MediaConstraints.KeyValuePair("googHighpassFilter", "false"))
            optional.add(MediaConstraints.KeyValuePair("googTypingNoiseDetection", "false"))
            optional.add(MediaConstraints.KeyValuePair("googAudioMirroring", "false"))
        }
    }

    /**
     * Configures the negotiated Opus codec line in SDP for stereo music, DTX silence saving,
     * and in-band FEC packet recovery while keeping an upper ceiling compatible with live scaling.
     */
    fun tuneOpusSdp(
        sdp: String,
        maxAverageBitrateBps: Int = 96_000,
        stereo: Boolean = true
    ): String {
        val lineSep = if (sdp.contains("\r\n")) "\r\n" else "\n"
        val lines = sdp.split(Regex("\r?\n")).toMutableList()
        val rtpmapRegex = Regex("^a=rtpmap:(\\d+) opus/48000/2\\b", RegexOption.IGNORE_CASE)
        var opusPt: String? = null
        var rtpmapIdx = -1
        for (i in lines.indices) {
            val match = rtpmapRegex.find(lines[i].trim())
            if (match != null) {
                opusPt = match.groupValues[1]
                rtpmapIdx = i
                break
            }
        }
        if (opusPt == null || rtpmapIdx < 0) return sdp

        val stereoFlag = if (stereo) "1" else "0"
        val desiredParams = linkedMapOf(
            "minptime" to "10",
            "useinbandfec" to "1",
            "usedtx" to "1",
            "stereo" to stereoFlag,
            "sprop-stereo" to stereoFlag,
            "maxaveragebitrate" to maxAverageBitrateBps.coerceIn(16_000, 128_000).toString(),
            "maxplaybackrate" to "48000"
        )

        val fmtpPrefix = "a=fmtp:$opusPt "
        var fmtpIdx = -1
        for (i in lines.indices) {
            if (lines[i].startsWith(fmtpPrefix)) {
                fmtpIdx = i
                break
            }
        }

        val merged = linkedMapOf<String, String>()
        if (fmtpIdx >= 0) {
            val rawParams = lines[fmtpIdx].removePrefix(fmtpPrefix).trim()
            for (token in rawParams.split(';')) {
                val part = token.trim()
                if (part.isEmpty()) continue
                val eq = part.indexOf('=')
                if (eq > 0) {
                    merged[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
                }
            }
        }
        merged.putAll(desiredParams)
        val newFmtpLine = fmtpPrefix + merged.entries.joinToString(";") { "${it.key}=${it.value}" }
        if (fmtpIdx >= 0) {
            lines[fmtpIdx] = newFmtpLine
        } else {
            lines.add(rtpmapIdx + 1, newFmtpLine)
        }
        return lines.joinToString(lineSep)
    }

    fun applySenderAudioBitrate(sender: RtpSender?, tier: AudioQualityTier) {
        if (sender == null) return
        runCatching {
            val params = sender.parameters ?: return
            var changed = false
            for (enc in params.encodings) {
                if (enc.maxBitrateBps != tier.opusBitrateBps || enc.minBitrateBps != 12_000) {
                    enc.maxBitrateBps = tier.opusBitrateBps
                    enc.minBitrateBps = 12_000
                    enc.bitratePriority = 2.0
                    changed = true
                }
            }
            if (changed) {
                sender.parameters = params
            }
        }
    }

    /**
     * Creates an unordered DataChannel for optional Server Mode Web PWA ADPCM fallback.
     */
    fun createAudioDataChannel(peerConn: PeerConnection): DataChannel? {
        val dcInit = DataChannel.Init().apply {
            ordered = false
            maxRetransmitTimeMs = 180
        }
        return peerConn.createDataChannel("audio-pcm", dcInit)
    }

    fun parseIceServers(jsonText: String?): List<PeerConnection.IceServer> {
        if (jsonText.isNullOrBlank()) return defaultIceServers()
        return runCatching {
            val arr = JSONArray(jsonText)
            val list = mutableListOf<PeerConnection.IceServer>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val urlsField = obj.opt("urls")
                val urls = mutableListOf<String>()
                when (urlsField) {
                    is JSONArray -> for (j in 0 until urlsField.length()) urls.add(urlsField.getString(j))
                    is String -> urls.add(urlsField)
                }
                if (urls.isNotEmpty()) {
                    val builder = PeerConnection.IceServer.builder(urls)
                    val user = obj.optString("username")
                    val cred = obj.optString("credential")
                    if (user.isNotBlank()) builder.setUsername(user)
                    if (cred.isNotBlank()) builder.setPassword(cred)
                    list.add(builder.createIceServer())
                }
            }
            if (list.isEmpty()) defaultIceServers() else list
        }.getOrElse { defaultIceServers() }
    }
}

open class SimpleSdpObserver : SdpObserver {
    override fun onCreateSuccess(desc: SessionDescription?) {}
    override fun onSetSuccess() {}
    override fun onCreateFailure(error: String?) {}
    override fun onSetFailure(error: String?) {}
}

open class SimplePeerConnectionObserver : PeerConnection.Observer {
    override fun onSignalingChange(newState: PeerConnection.SignalingState?) {}
    override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {}
    override fun onIceConnectionReceivingChange(receiving: Boolean) {}
    override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {}
    override fun onIceCandidate(candidate: IceCandidate?) {}
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
    override fun onAddStream(stream: MediaStream?) {}
    override fun onRemoveStream(stream: MediaStream?) {}
    override fun onDataChannel(dataChannel: DataChannel?) {}
    override fun onRenegotiationNeeded() {}
    override fun onTrack(transceiver: RtpTransceiver?) {}
    override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {}
}
