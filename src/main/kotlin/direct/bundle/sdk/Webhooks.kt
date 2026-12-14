package direct.bundle.sdk

import direct.bundle.sdk.generated.infrastructure.Serializer
import direct.bundle.sdk.generated.models.IncomingWebhookRequest
import direct.bundle.sdk.generated.models.ResponseUrlRequest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** An HTTP status the SDK can't read as a success (a 404 on a regenerated webhook, a 5xx after retries). */
class HttpStatusException(val status: Int, val body: String?) : IOException("HTTP $status")

private val JSON = "application/json".toMediaType()

private fun post(url: String, json: String, options: ClientOptions) {
    options.okHttp().newCall(Request.Builder().url(url).post(json.toRequestBody(JSON)).build()).execute().use { res ->
        if (!res.isSuccessful) throw HttpStatusException(res.code, res.body.string())
    }
}

/** An incoming webhook (the URL is the credential), as Slack's IncomingWebhook. */
class IncomingWebhook @JvmOverloads constructor(val url: String, val options: ClientOptions = ClientOptions()) {
    fun send(message: IncomingWebhookRequest) {
        SdkJson.ensure()
        post(url, Serializer.kotlinxSerializationJson.encodeToString(IncomingWebhookRequest.serializer(), message), options)
    }

    fun send(text: String) = send(IncomingWebhookRequest(text = text))
}

/** Answers a slash command or interaction through its `response_url` (30 minutes, 5 uses). */
@JvmOverloads
fun respond(responseUrl: String, message: ResponseUrlRequest, options: ClientOptions = ClientOptions()) {
    SdkJson.ensure()
    post(responseUrl, Serializer.kotlinxSerializationJson.encodeToString(ResponseUrlRequest.serializer(), message), options)
}
