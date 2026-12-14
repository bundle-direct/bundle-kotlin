package direct.bundle.sdk

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/**
 * Checks that a request came from Bundle (slash commands, interactivity, Events API, outgoing webhooks). Bundle signs
 * as Slack does, with its own header names:
 *   X-Bundle-Request-Timestamp: <unix seconds>
 *   X-Bundle-Signature: v0=<hex HMAC-SHA256(signing secret, "v0:" + timestamp + ":" + raw body)>
 */
object RequestVerifier {
    const val SIGNATURE_HEADER = "X-Bundle-Signature"
    const val TIMESTAMP_HEADER = "X-Bundle-Request-Timestamp"

    /**
     * Throws [SignatureException] unless the request is signed by [signingSecret] within [maxAgeSeconds].
     * [header] looks a header up by name (case-insensitively, as your framework does); [body] is the raw body.
     */
    @JvmStatic
    @JvmOverloads
    fun verify(signingSecret: String, body: ByteArray, header: (String) -> String?, maxAgeSeconds: Long = 300, nowMillis: Long = System.currentTimeMillis()) {
        val ts = header(TIMESTAMP_HEADER) ?: throw SignatureException("missing $TIMESTAMP_HEADER header")
        val sig = header(SIGNATURE_HEADER) ?: throw SignatureException("missing $SIGNATURE_HEADER header")
        val seconds = ts.toLongOrNull() ?: throw SignatureException("$TIMESTAMP_HEADER is not a unix time")
        if (abs(nowMillis / 1000 - seconds) > maxAgeSeconds) throw SignatureException("request timestamp is too old")
        val want = "v0=" + hmacHex(signingSecret, "v0:$ts:".toByteArray() + body)
        if (!MessageDigest.isEqual(want.toByteArray(), sig.toByteArray())) throw SignatureException("signature mismatch")
    }

    @JvmStatic
    @JvmOverloads
    fun isValid(signingSecret: String, body: ByteArray, header: (String) -> String?, maxAgeSeconds: Long = 300, nowMillis: Long = System.currentTimeMillis()): Boolean =
        try { verify(signingSecret, body, header, maxAgeSeconds, nowMillis); true } catch (_: SignatureException) { false }

    /** The headers Bundle would send for [body]: for tests of your own endpoint. */
    @JvmStatic
    @JvmOverloads
    fun sign(signingSecret: String, body: String, nowMillis: Long = System.currentTimeMillis()): Map<String, String> {
        val ts = (nowMillis / 1000).toString()
        return mapOf(TIMESTAMP_HEADER to ts, SIGNATURE_HEADER to "v0=" + hmacHex(signingSecret, "v0:$ts:$body".toByteArray()))
    }

    private fun hmacHex(secret: String, data: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }
        return mac.doFinal(data).joinToString("") { "%02x".format(it) }
    }
}
