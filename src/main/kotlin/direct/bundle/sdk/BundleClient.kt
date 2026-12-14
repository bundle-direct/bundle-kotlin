package direct.bundle.sdk

import direct.bundle.sdk.generated.api.AuthApi
import direct.bundle.sdk.generated.api.ChatApi
import direct.bundle.sdk.generated.api.ConversationsApi
import direct.bundle.sdk.generated.api.FilesApi
import direct.bundle.sdk.generated.api.FunctionsApi
import direct.bundle.sdk.generated.api.PinsApi
import direct.bundle.sdk.generated.api.ReactionsApi
import direct.bundle.sdk.generated.api.SearchApi
import direct.bundle.sdk.generated.api.SocketModeApi
import direct.bundle.sdk.generated.api.UsersApi
import direct.bundle.sdk.generated.api.ViewsApi
import direct.bundle.sdk.generated.infrastructure.ApiClient
import direct.bundle.sdk.generated.infrastructure.Serializer
import direct.bundle.sdk.generated.models.AppsConnectionsOpenResponse
import direct.bundle.sdk.generated.models.FilesCompleteUploadExternalRequest
import direct.bundle.sdk.generated.models.FilesCompleteUploadExternalRequestFilesInner
import direct.bundle.sdk.generated.models.FilesCompleteUploadExternalResponse
import direct.bundle.sdk.generated.models.FilesGetUploadURLExternalRequest
import direct.bundle.sdk.generated.models.ViewsOpenRequest
import direct.bundle.sdk.generated.models.ViewsOpenResponse
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

const val SDK_VERSION = "0.1.0"
const val DEFAULT_BASE_URL = "https://app.bundle.direct"

/** Options shared by [BundleClient], [AgentClient] and [IncomingWebhook]. */
data class ClientOptions(
    val baseUrl: String = DEFAULT_BASE_URL,
    val retry: RetryConfig = RetryConfig(),
    /** Your own OkHttpClient to build on (its interceptors, timeouts, proxy). The SDK adds its own interceptors. */
    val httpClient: OkHttpClient = ApiClient.defaultClient,
    val headers: Map<String, String> = emptyMap(),
)

internal object SdkJson {
    init {
        // Leave optional fields out instead of sending `null` (the API reads a missing field, not a null one).
        runCatching { Serializer.kotlinxSerializationJsonConfiguration = { explicitNulls = false; encodeDefaults = false } }
    }
    fun ensure() = Unit
}

internal fun ClientOptions.okHttp(): OkHttpClient {
    SdkJson.ensure()
    return httpClient.newBuilder()
        .addInterceptor(HeadersInterceptor(mapOf("User-Agent" to "bundle-sdk-kotlin/$SDK_VERSION") + headers))
        .addInterceptor(EmptyFormFieldsInterceptor())
        .addInterceptor(OkFalseInterceptor())
        .addInterceptor(RetryInterceptor(retry))
        .build()
}

/**
 * The Web API client, shaped like Slack's: `BundleClient(token).chat.postMessage(ChatPostMessageRequest(channel, text = "Hi"))`.
 * Each group is the class OpenAPI Generator made from the spec. Calls block: on Android, call from a background
 * dispatcher (`withContext(Dispatchers.IO) { … }`).
 *
 * `ok: false` throws [BundleApiException]; 429 waits `Retry-After` or throws [RateLimitedException].
 */
class BundleClient(token: String?, val options: ClientOptions = ClientOptions()) {
    private val http = options.okHttp()
    private fun <T : ApiClient> T.authed(token: String?): T = apply { accessTokenProvider = { token } }

    val auth = AuthApi(options.baseUrl, http).authed(token)
    val chat = ChatApi(options.baseUrl, http).authed(token)
    val conversations = ConversationsApi(options.baseUrl, http).authed(token)
    val users = UsersApi(options.baseUrl, http).authed(token)
    val reactions = ReactionsApi(options.baseUrl, http).authed(token)
    val views = ViewsApi(options.baseUrl, http).authed(token)
    val functions = FunctionsApi(options.baseUrl, http).authed(token)
    val pins = PinsApi(options.baseUrl, http).authed(token)
    val files = FilesApi(options.baseUrl, http).authed(token)
    val search = SearchApi(options.baseUrl, http).authed(token)
    /** `apps.connections.open` (Socket Mode; needs an app-level token, `bxa-…`). */
    val apps = Apps(SocketModeApi(options.baseUrl, http).authed(token))

    class Apps internal constructor(api: SocketModeApi) {
        val connections = Connections(api)
        class Connections internal constructor(private val api: SocketModeApi) {
            /** A fresh `wss://` URL for one Socket Mode connection. */
            fun open(): AppsConnectionsOpenResponse = api.connectionsOpen()
        }
    }

    /**
     * files upload v2, as Slack's `filesUploadV2`: for each file, files.getUploadURLExternal → POST the bytes to
     * `upload_url` (no token: the URL is the credential) → one files.completeUploadExternal that shares them in a
     * channel or a thread.
     */
    @JvmOverloads
    fun filesUploadV2(channelId: String, files: List<FileUpload>, initialComment: String? = null, threadTs: String? = null): FilesCompleteUploadExternalResponse {
        require(files.size in 1..10) { "filesUploadV2: 1 to 10 files" }
        val ids = files.map { f ->
            val target = this.files.getUploadURLExternal(FilesGetUploadURLExternalRequest(filename = f.filename, length = f.data.size.toLong(), altTxt = f.altText))
            val req = Request.Builder().url(target.uploadUrl).post(f.data.toRequestBody("application/octet-stream".toMediaType())).build()
            http.newCall(req).execute().use { res -> if (!res.isSuccessful) throw HttpStatusException(res.code, res.body.string()) }
            FilesCompleteUploadExternalRequestFilesInner(id = target.fileId, title = f.title)
        }
        return this.files.completeUploadExternal(FilesCompleteUploadExternalRequest(files = ids, channelId = channelId, initialComment = initialComment, threadTs = threadTs))
    }

    companion object {
        /**
         * Every page of a cursor-paged method, following `response_metadata.next_cursor`:
         * `BundleClient.paginate { cursor -> client.conversations.history(req.copy(cursor = cursor)) }`.
         */
        fun <T> paginate(nextCursor: (T) -> String?, fetch: (cursor: String?) -> T): Sequence<T> = sequence {
            var cursor: String? = null
            do {
                val page = fetch(cursor)
                yield(page)
                cursor = nextCursor(page)?.ifEmpty { null }
            } while (cursor != null)
        }
    }
}

/** One file for [BundleClient.filesUploadV2]. */
data class FileUpload @JvmOverloads constructor(
    val data: ByteArray,
    val filename: String,
    /** Shown instead of the name. */
    val title: String? = null,
    /** A description of an image. */
    val altText: String? = null,
)

/** views.open (the generator calls it callOpen). */
fun ViewsApi.open(request: ViewsOpenRequest): ViewsOpenResponse = callOpen(request)
