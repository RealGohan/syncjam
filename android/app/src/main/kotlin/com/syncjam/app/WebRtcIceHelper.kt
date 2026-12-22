package com.syncjam.app

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaRecorder
import org.json.JSONArray
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.AudioDeviceModule
import org.webrtc.audio.JavaAudioDeviceModule

object WebRtcIceHelper {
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
            iceCandidatePoolSize = 2
            enableIceGatheringOnAnyAddressPorts = true
        }
    }

    /**
     * Builds a PeerConnectionFactory configured with stereo media attributes
     * (never voice-call SCO mode) and no experimental native field trials.
     */
    fun createMediaPeerConnectionFactory(context: Context): Pair<PeerConnectionFactory, AudioDeviceModule?> {
        val appContext = context.applicationContext
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext)
                .createInitializationOptions()
        )
        val adm = runCatching {
            val mediaAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            JavaAudioDeviceModule.builder(appContext)
                .setAudioSource(MediaRecorder.AudioSource.DEFAULT)
                .setEnableVolumeLogger(false)
                .setUseStereoOutput(true)
                .setUseStereoInput(true)
                .setUseHardwareAcousticEchoCanceler(false)
                .setUseHardwareNoiseSuppressor(false)
                .setAudioAttributes(mediaAttrs)
                .createAudioDeviceModule()
        }.getOrNull()

        val builder = PeerConnectionFactory.builder()
        if (adm != null) {
            builder.setAudioDeviceModule(adm)
        }
        return builder.createPeerConnectionFactory() to adm
    }

    /**
     * Creates a partial-reliability audio DataChannel (140ms max retransmit window).
     * Serverless mode uses ordered = false because every packet carries a sequence number
     * for the viewer's jitter reorder buffer, eliminating SCTP head-of-line stalling.
     */
    fun createAudioDataChannel(peerConn: PeerConnection, ordered: Boolean = false): DataChannel? {
        val dcInit = DataChannel.Init().apply {
            this.ordered = ordered
            maxRetransmitTimeMs = 140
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
