package com.syncjam.app

import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Compresses and encodes full WebRTC SDP offers/answers into copy-pasteable WhatsApp codes.
 */
object ServerlessSignalCodec {
    private const val OFFER_PREFIX = "SJ-OFFER:"
    private const val ANSWER_PREFIX = "SJ-ANSWER:"
    private val CODE_REGEX = Regex("(SJ-(?:OFFER|ANSWER):[A-Za-z0-9_=-]+)")

    data class DecodedSignal(
        val isOffer: Boolean,
        val sdp: String
    )

    fun encodeOffer(sdp: String): String = OFFER_PREFIX + compressAndEncode(sdp)

    fun encodeAnswer(sdp: String): String = ANSWER_PREFIX + compressAndEncode(sdp)

    fun decodeSignal(rawText: String): DecodedSignal? {
        val match = CODE_REGEX.find(rawText.trim()) ?: return null
        val token = match.groupValues[1]
        val isOffer = token.startsWith(OFFER_PREFIX)
        val encoded = if (isOffer) {
            token.removePrefix(OFFER_PREFIX)
        } else {
            token.removePrefix(ANSWER_PREFIX)
        }

        return runCatching {
            val compressed = Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP)
            val jsonText = GZIPInputStream(ByteArrayInputStream(compressed)).use { gz ->
                gz.readBytes().toString(Charsets.UTF_8)
            }
            val obj = JSONObject(jsonText)
            val sdp = obj.optString("sdp")
            if (sdp.isBlank()) null else DecodedSignal(isOffer = isOffer, sdp = sdp)
        }.getOrNull()
    }

    private fun compressAndEncode(sdp: String): String {
        val json = JSONObject().apply {
            put("v", 1)
            put("sdp", sdp)
        }.toString()
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { gz ->
            gz.write(json.toByteArray(Charsets.UTF_8))
        }
        return Base64.encodeToString(
            baos.toByteArray(),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
    }
}
