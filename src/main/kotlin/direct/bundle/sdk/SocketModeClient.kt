package direct.bundle.sdk

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Socket Mode, as Slack's: an app with an app-level token (`bxa-…`) gets its events, slash commands and interactions
 * over a WebSocket instead of a public HTTPS URL.
 *
 *     val socket = SocketModeClient(System.getenv("BUNDLE_APP_TOKEN"))
 *     socket.on("slash_commands") { req -> req.ack(buildJsonObject { put("text", "Hi") }) }
 *     socket.on("app_mention") { req -> req.ack(); println(req.payload) }
 *     socket.start()
 *
 * apps.connections.open → a `wss://` URL; envelopes `{ envelope_id, type, payload, accepts_response_payload,
 * retry_attempt?, retry_reason? }` are acked with `{ envelope_id, payload? }` within 3 seconds; `hello` opens and
 * `disconnect` asks the client to reconnect (it does, on a fresh URL). Listeners run on OkHttp's thread.
 */
class SocketModeClient @JvmOverloads constructor(
    appToken: String,
    private val options: ClientOptions = ClientOptions(),
    private val reconnectDelayMillis: Long = 2_000,
    /** Errors that don't stop the client: a listener that threw, a bad frame, a failed reconnect. */
    private val onError: ((Throwable) -> Unit)? = null,
) : AutoCloseable {
    private val web = BundleClient(appToken, options)
    private val http = options.okHttp()
    private val listeners = mutableMapOf<String, CopyOnWriteArrayList<(SocketModeRequest) -> Unit>>()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "bundle-socket-mode").apply { isDaemon = true } }
    private val stopped = AtomicBoolean(true)
    @Volatile private var socket: WebSocket? = null

    /**
     * Listen to an envelope type (`events_api`, `slash_commands`, `interactive`), an Events API event type (`message`,
     * `app_mention`, …), or `"*"` for every envelope.
     */
    fun on(type: String, listener: (SocketModeRequest) -> Unit): SocketModeClient = apply {
        synchronized(listeners) { listeners.getOrPut(type) { CopyOnWriteArrayList() }.add(listener) }
    }

    /** Connects (apps.connections.open → wss) on a background thread and keeps reconnecting until [close]. */
    fun start() {
        if (stopped.compareAndSet(true, false)) scheduler.execute { connect() }
    }

    override fun close() {
        stopped.set(true)
        socket?.close(1000, null)
        scheduler.shutdown()
    }

    private fun connect() {
        if (stopped.get()) return
        try {
            val url = web.apps.connections.open().url ?: throw HttpStatusException(200, "apps.connections.open answered without a url")
            socket = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val frame = runCatching { json.parseToJsonElement(text).jsonObject }.getOrElse { onError?.invoke(it); return }
                    if (frame["type"]?.jsonPrimitive?.contentOrNull == "disconnect") { webSocket.close(1000, null); return }
                    val request = SocketModeRequest.parse(frame) { webSocket.send(it) } ?: return
                    dispatch(request)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = dropped(webSocket)
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { onError?.invoke(t); dropped(webSocket) }
            })
        } catch (e: Exception) {
            onError?.invoke(e)
            if (!stopped.get()) scheduler.schedule({ connect() }, reconnectDelayMillis, TimeUnit.MILLISECONDS)
        }
    }

    private fun dropped(webSocket: WebSocket) {
        if (socket === webSocket && !stopped.get()) scheduler.schedule({ connect() }, reconnectDelayMillis, TimeUnit.MILLISECONDS)
    }

    internal fun dispatch(request: SocketModeRequest) {
        val targets = synchronized(listeners) {
            listOfNotNull(listeners[request.type], request.eventType?.let { listeners[it] }, listeners["*"]).flatten()
        }
        for (listener in targets) runCatching { listener(request) }.onFailure { onError?.invoke(it) }
    }

    private companion object { val json = Json { ignoreUnknownKeys = true } }
}

/** One envelope: an Events API event (`events_api`), a slash command (`slash_commands`) or an interaction (`interactive`). */
class SocketModeRequest internal constructor(
    val envelopeId: String,
    val type: String,
    val payload: JsonObject,
    val acceptsResponsePayload: Boolean,
    val retryAttempt: Int?,
    val retryReason: String?,
    private val send: (String) -> Unit,
) {
    /** For `events_api`: the event's type (`message`, `app_mention`, …). */
    val eventType: String? = if (type == "events_api") (payload["event"] as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull else null
    private val acked = AtomicBoolean(false)

    /** Acknowledge within 3 seconds; for slash commands and interactions, optionally with a response payload. */
    @JvmOverloads
    fun ack(response: JsonElement? = null) {
        if (!acked.compareAndSet(false, true)) return
        send(buildJsonObject {
            put("envelope_id", envelopeId)
            if (response != null && acceptsResponsePayload) put("payload", response)
        }.toString())
    }

    internal companion object {
        fun parse(frame: JsonObject, send: (String) -> Unit): SocketModeRequest? {
            val id = frame["envelope_id"]?.jsonPrimitive?.contentOrNull ?: return null
            return SocketModeRequest(
                envelopeId = id,
                type = frame["type"]?.jsonPrimitive?.contentOrNull ?: return null,
                payload = frame["payload"] as? JsonObject ?: JsonObject(emptyMap()),
                acceptsResponsePayload = frame["accepts_response_payload"]?.jsonPrimitive?.booleanOrNull ?: false,
                retryAttempt = frame["retry_attempt"]?.jsonPrimitive?.intOrNull,
                retryReason = frame["retry_reason"]?.jsonPrimitive?.contentOrNull,
                send = send,
            )
        }
    }
}
