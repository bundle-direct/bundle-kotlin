package direct.bundle.sdk

import direct.bundle.sdk.generated.api.AgentsApi
import direct.bundle.sdk.generated.models.AgentAddReactionRequest
import direct.bundle.sdk.generated.models.Message
import direct.bundle.sdk.generated.models.AgentPostMessageRequest
import direct.bundle.sdk.generated.models.AgentRemoveReactionRequest
import direct.bundle.sdk.generated.models.AgentPostMessageResponse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

typealias AgentMessage = Message

/**
 * An external agent (a `bat_…` token): the REST routes it talks with ([api], generated from the spec) plus [listen] on
 * the realtime socket. Calls block; on Android run them off the main thread.
 */
class AgentClient @JvmOverloads constructor(token: String, val options: ClientOptions = ClientOptions()) {
    private val http = options.okHttp()
    val api = AgentsApi(options.baseUrl, http).apply { accessTokenProvider = { token } }

    fun workspaceId(): String = api.agentWorkspaces().workspaces.firstOrNull()?.id ?: error("the agent belongs to no workspace")

    /** Posts as the agent; a retry with the same [idempotencyKey] within 24 h returns the first message. */
    @JvmOverloads
    fun postMessage(ws: String, channelId: String, body: AgentPostMessageRequest, idempotencyKey: String = UUID.randomUUID().toString()): AgentPostMessageResponse =
        api.agentPostMessage(ws, channelId, body, idempotencyKey)

    fun addReaction(ws: String, messageId: String, emoji: String) = api.agentAddReaction(ws, messageId, AgentAddReactionRequest(emoji = emoji))

    fun removeReaction(ws: String, messageId: String, emoji: String) = api.agentRemoveReaction(ws, messageId, agentRemoveReactionRequest = AgentRemoveReactionRequest(emoji = emoji))

    fun interface MessageHandler { fun onMessage(message: AgentMessage, event: JsonObject) }

    /** A running [listen]. */
    interface Listener : AutoCloseable {
        /** The last event `seq` seen (sent in `hello` on reconnect, to get what was missed). */
        val lastSeq: Long?
    }

    /**
     * Listens on the realtime socket: ticket → WebSocket → `hello`, a `ping` every 30 s, and a reconnect (with the last
     * `seq`) when it drops. While it's open the agent shows as listening and people can DM it. [onMessage] gets
     * `message.created` from anyone but the agent; [onEvent] gets every event. Callbacks run on OkHttp's thread.
     */
    @JvmOverloads
    fun listen(
        ws: String,
        onEvent: ((event: JsonObject, seq: Long) -> Unit)? = null,
        onError: ((Throwable) -> Unit)? = null,
        reconnectDelayMillis: Long = 2_000,
        onMessage: MessageHandler? = null,
    ): Listener {
        val json = Json { ignoreUnknownKeys = true }
        val scheduler = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "bundle-agent-listen").apply { isDaemon = true } }
        val closed = AtomicBoolean(false)
        var socket: WebSocket? = null
        var seq: Long? = null
        var me: String? = null

        fun connect() {
            if (closed.get()) return
            try {
                if (me == null) me = api.agentBootstrap(ws).me.userId
                val ticket = api.agentRealtimeTicket(ws)
                val ping = arrayOfNulls<java.util.concurrent.ScheduledFuture<*>>(1)
                socket = http.newWebSocket(Request.Builder().url(ticket.url).build(), object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send(buildJsonObject {
                            put("op", "hello"); seq?.let { put("lastSeq", it) }; put("platform", "web"); put("clientVersion", "bundle-sdk-kotlin/$SDK_VERSION")
                        }.toString())
                        ping[0] = scheduler.scheduleAtFixedRate({ webSocket.send("ping") }, 30, 30, TimeUnit.SECONDS)
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (text == "pong") return
                        try {
                            val frame = json.parseToJsonElement(text).jsonObject
                            if (frame["op"]?.jsonPrimitive?.contentOrNull != "event") return
                            val envelope = frame["envelope"]?.jsonObject ?: return
                            val s = envelope["seq"]?.jsonPrimitive?.longOrNull ?: return
                            seq = s
                            val event = envelope["event"]?.jsonObject ?: return
                            onEvent?.invoke(event, s)
                            val message = event["message"] as? JsonObject
                            if (event["type"]?.jsonPrimitive?.contentOrNull == "message.created" && message != null &&
                                message["authorId"]?.jsonPrimitive?.contentOrNull != me) {
                                onMessage?.onMessage(json.decodeFromJsonElement<AgentMessage>(message), event)
                            }
                        } catch (e: Exception) { onError?.invoke(e) }
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = dropped()
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { onError?.invoke(t); dropped() }

                    private fun dropped() {
                        ping[0]?.cancel(false)
                        if (!closed.get()) scheduler.schedule({ connect() }, reconnectDelayMillis, TimeUnit.MILLISECONDS)
                    }
                })
            } catch (e: Exception) {
                onError?.invoke(e)
                if (!closed.get()) scheduler.schedule({ connect() }, reconnectDelayMillis, TimeUnit.MILLISECONDS)
            }
        }
        scheduler.execute { connect() }
        return object : Listener {
            override val lastSeq get() = seq
            override fun close() {
                closed.set(true)
                socket?.close(1000, null)
                scheduler.shutdown()
            }
        }
    }
}
