package direct.bundle.sdk

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.min
import kotlin.random.Random

/** Retries: 429 waits `Retry-After` (unless [rejectRateLimitedCalls]); 5xx and network errors back off exponentially. */
data class RetryConfig(
    /** Retries after the first try; 0 turns them off. */
    val retries: Int = 3,
    val minTimeoutMillis: Long = 500,
    val maxTimeoutMillis: Long = 30_000,
    val randomize: Boolean = true,
    val rejectRateLimitedCalls: Boolean = false,
    /** Called when the API rate limits a call, before the client waits. */
    val onRateLimited: ((retryAfterSeconds: Long, url: String) -> Unit)? = null,
) {
    companion object {
        val NONE = RetryConfig(retries = 0)
        val FEW_RETRIES = RetryConfig()
        val TEN_RETRIES_IN_ABOUT_THIRTY_MINUTES = RetryConfig(retries = 10, minTimeoutMillis = 1_000, maxTimeoutMillis = 300_000)
    }
}

internal fun retryAfterSeconds(header: String?, nowMillis: Long = System.currentTimeMillis()): Long {
    if (header.isNullOrBlank()) return 1
    header.trim().toLongOrNull()?.let { return maxOf(0, it) }
    return runCatching {
        val at = ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        maxOf(0, (at - nowMillis + 999) / 1000)
    }.getOrDefault(1)
}

private fun methodOf(url: String) = url.substringAfter("/api/", "").substringBefore('?').ifEmpty { null }

internal class RetryInterceptor(private val config: RetryConfig, private val sleep: (Long) -> Unit = Thread::sleep) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        var attempt = 0
        while (true) {
            val response = try {
                chain.proceed(request)
            } catch (e: IOException) {
                if (e is BundleException || attempt >= config.retries || chain.call().isCanceled()) throw e
                sleep(backoff(attempt++))
                continue
            }
            if (response.code == 429) {
                val wait = retryAfterSeconds(response.header("Retry-After"))
                config.onRateLimited?.invoke(wait, request.url.toString())
                response.close()
                if (config.rejectRateLimitedCalls || attempt >= config.retries) throw RateLimitedException(wait, methodOf(request.url.encodedPath))
                sleep(wait * 1000)
                attempt++
                continue
            }
            if (response.code >= 500 && attempt < config.retries) {
                response.close()
                sleep(backoff(attempt++))
                continue
            }
            return response
        }
    }

    private fun backoff(attempt: Int): Long {
        val ms = min(config.maxTimeoutMillis, config.minTimeoutMillis shl min(attempt, 30))
        return if (config.randomize) ms + (Random.nextDouble() * ms).toLong() else ms
    }
}

/** A Web API answer of `ok: false` (any status) becomes a [BundleApiException] before the generated code decodes it. */
internal class OkFalseInterceptor(private val json: Json = Json { ignoreUnknownKeys = true }) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        val method = methodOf(chain.request().url.encodedPath) ?: return response
        if (response.body.contentType()?.subtype != "json") return response
        val text = response.peekBody(1L shl 20).string()
        val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return response
        if (obj["ok"]?.jsonPrimitive?.booleanOrNull != false) return response
        response.close()
        fun str(k: String) = (obj[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
        throw BundleApiException(method, str("error") ?: "unknown_error", str("needed"), str("provided"), str("detail"))
    }
}

internal class HeadersInterceptor(private val headers: Map<String, String>) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response =
        chain.proceed(chain.request().newBuilder().apply { headers.forEach { (k, v) -> header(k, v) } }.build())
}

internal fun JsonObject.isOkFalse() = this["ok"]?.jsonPrimitive?.booleanOrNull == false

/**
 * The generated form bodies (oauth.v2.access) send an unset parameter as `name=`; the API reads a missing parameter,
 * not an empty one (an empty `client_secret` next to a PKCE `code_verifier` would fail), so empty fields are dropped.
 */
internal class EmptyFormFieldsInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val body = request.body as? FormBody ?: return chain.proceed(request)
        val kept = FormBody.Builder().apply { for (i in 0 until body.size) if (body.value(i).isNotEmpty()) addEncoded(body.encodedName(i), body.encodedValue(i)) }.build()
        return chain.proceed(request.newBuilder().method(request.method, kept).build())
    }
}
