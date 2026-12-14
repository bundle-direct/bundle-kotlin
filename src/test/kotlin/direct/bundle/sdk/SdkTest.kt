package direct.bundle.sdk

import direct.bundle.sdk.generated.models.AgentPostMessageRequest
import direct.bundle.sdk.generated.models.ChatPostMessageRequest
import direct.bundle.sdk.generated.models.ConversationsHistoryRequest
import direct.bundle.sdk.generated.models.UsersInfoRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SdkTest {
    private val server = MockWebServer()
    private val fast = RetryConfig(minTimeoutMillis = 1, maxTimeoutMillis = 2, randomize = false)
    private fun options(retry: RetryConfig = fast) = ClientOptions(baseUrl = server.url("/").toString().trimEnd('/'), retry = retry)
    private fun json(body: String, code: Int = 200, vararg headers: Pair<String, String>) =
        MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").apply { headers.forEach { addHeader(it.first, it.second) } }.build()

    @BeforeTest fun start() = server.start()
    @AfterTest fun stop() = server.close()

    @Test fun `posts as client dot group dot method with the bot token and JSON, leaving nulls out`() {
        server.enqueue(json("""{"ok":true,"channel":"C1","ts":"1.2","message":{"text":"hi"}}"""))
        val res = BundleClient("bxb-test", options()).chat.postMessage(ChatPostMessageRequest(channel = "C1", text = "hi"))
        assertEquals("1.2", res.ts)
        val req = server.takeRequest()
        assertEquals("/api/chat.postMessage", req.url.encodedPath)
        assertEquals("Bearer bxb-test", req.headers["Authorization"])
        assertEquals("bundle-sdk-kotlin/$SDK_VERSION", req.headers["User-Agent"])
        assertEquals(mapOf("channel" to "C1", "text" to "hi"), Json.parseToJsonElement(req.body!!.utf8()).jsonObject.mapValues { it.value.jsonPrimitive.content })
    }

    @Test fun `ok false throws BundleApiException with needed`() {
        server.enqueue(json("""{"ok":false,"error":"missing_scope","needed":"chat:write","provided":"commands"}"""))
        val e = assertFailsWith<BundleApiException> { BundleClient("t", options()).chat.postMessage(ChatPostMessageRequest(channel = "C", text = "x")) }
        assertEquals("missing_scope", e.error)
        assertEquals("chat:write", e.needed)
        assertEquals("chat.postMessage", e.method)
    }

    @Test fun `ok false on an error status too`() {
        server.enqueue(json("""{"ok":false,"error":"invalid_auth"}""", 401))
        assertEquals("invalid_auth", assertFailsWith<BundleApiException> { BundleClient("bad", options()).auth.test() }.error)
    }

    @Test fun `429 waits Retry-After then retries, or throws when told not to wait`() {
        server.enqueue(json("""{"ok":false,"error":"ratelimited"}""", 429, "Retry-After" to "0"))
        server.enqueue(json("""{"ok":true,"user":{"id":"U1","name":"ada","team_id":"W1","is_bot":false,"is_admin":false,"is_owner":false,"is_restricted":false,"profile":{"display_name":"Ada","title":"","image_72":""}}}"""))
        var limited = 0L
        val client = BundleClient("t", options(fast.copy(onRateLimited = { s, _ -> limited = s + 100 })))
        assertEquals("U1", client.users.info(UsersInfoRequest(user = "U1")).user.id)
        assertEquals(100, limited)
        assertEquals(2, server.requestCount)

        server.enqueue(json("""{"ok":false,"error":"ratelimited"}""", 429, "Retry-After" to "30"))
        val e = assertFailsWith<RateLimitedException> { BundleClient("t", options(fast.copy(rejectRateLimitedCalls = true))).users.info(UsersInfoRequest(user = "U1")) }
        assertEquals(30, e.retryAfterSeconds)
        assertEquals("users.info", e.method)
    }

    @Test fun `5xx is retried with backoff`() {
        server.enqueue(MockResponse.Builder().code(503).body("down").build())
        server.enqueue(json("""{"ok":true,"url":"https://x/","team":"Acme","team_id":"W1","user_id":"U1","bot_id":"B1","app_id":"A1"}"""))
        BundleClient("t", options()).auth.test()
        assertEquals(2, server.requestCount)
    }

    @Test fun `paginates by next_cursor`() {
        server.enqueue(json("""{"ok":true,"messages":[{"ts":"3","text":"c"},{"ts":"2","text":"b"}],"has_more":true,"response_metadata":{"next_cursor":"c2"}}"""))
        server.enqueue(json("""{"ok":true,"messages":[{"ts":"1","text":"a"}],"has_more":false,"response_metadata":{"next_cursor":""}}"""))
        val client = BundleClient("t", options())
        val req = ConversationsHistoryRequest(channel = "C", limit = 2)
        val texts = BundleClient.paginate({ it.responseMetadata.nextCursor }) { cursor -> client.conversations.history(req.copy(cursor = cursor)) }
            .flatMap { page -> page.messages.map { it["text"]!!.jsonPrimitive.content } }.toList()
        assertEquals(listOf("c", "b", "a"), texts)
        server.takeRequest()
        assertEquals("c2", Json.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject["cursor"]!!.jsonPrimitive.content)
    }

    @Test fun `OAuth builds the authorize URL and exchanges a code as a form`() {
        val url = OAuth.authorizeUrl("A1", listOf("chat:write", "channels:read"), "https://x.test/cb", "s").toHttpUrl()
        assertEquals("/oauth/authorize", url.encodedPath)
        assertEquals("chat:write,channels:read", url.queryParameter("scope"))
        server.enqueue(json("""{"ok":true,"access_token":"bxb-new","token_type":"bot","team":{"id":"W1"}}"""))
        assertEquals("bxb-new", OAuth.exchangeCode("A1", clientSecret = "sec", code = "c0de", redirectUri = "https://x.test/cb", options = options()).accessToken)
        val req = server.takeRequest()
        assertTrue(req.headers["Content-Type"]!!.startsWith("application/x-www-form-urlencoded"))
        assertNull(req.headers["Authorization"])
        assertTrue(req.body!!.utf8().contains("code=c0de"))
    }

    @Test fun `verifies Bundle signatures, Slack's documented example included`() {
        val secret = "8f742231b10e8888abcd99yyyzzz85a5"
        val body = "token=xyzz0WbapA4vBCDEFasx0q6G&team_id=T1DC2JH3J&team_domain=testteamnow&channel_id=G8PSS9T3V&channel_name=foobar&user_id=U2CERLKJA&user_name=roadrunner&command=%2Fwebhook-collect&text=&response_url=https%3A%2F%2Fhooks.slack.com%2Fcommands%2FT1DC2JH3J%2F397700885554%2F96rGlfmibIGlgcZRskXaIFfN&trigger_id=398738663015.47445629121.803a0bc887a14d10d2c447fce8b6703c"
        val headers = mapOf("x-bundle-request-timestamp" to "1531420618", "x-bundle-signature" to "v0=a2114d57b48eac39b9ad189dd8316235a7b4a8d21a10bd27519666489c69b503")
        val lookup = { name: String -> headers[name.lowercase()] }
        assertTrue(RequestVerifier.isValid(secret, body.toByteArray(), lookup, nowMillis = 1531420618_000))
        assertFalse(RequestVerifier.isValid("other", body.toByteArray(), lookup, nowMillis = 1531420618_000))
        assertFalse(RequestVerifier.isValid(secret, body.toByteArray(), lookup, nowMillis = 1531420618_000 + 301_000))
        val signed = RequestVerifier.sign(secret, "a=1", 1_767_268_800_000)
        RequestVerifier.verify(secret, "a=1".toByteArray(), { signed[it] }, nowMillis = 1_767_268_800_000)
    }

    @Test fun `incoming webhook posts JSON and throws on 404`() {
        server.enqueue(MockResponse.Builder().body("ok").build())
        server.enqueue(MockResponse.Builder().code(404).body("gone").build())
        val hook = IncomingWebhook(server.url("/v1/hooks/W/H/S").toString(), options())
        hook.send("Deployed")
        assertEquals("""{"text":"Deployed"}""", server.takeRequest().body!!.utf8())
        assertEquals(404, assertFailsWith<HttpStatusException> { hook.send("x") }.status)
    }

    @Test fun `agent routes use the bat_ token and an idempotency key`() {
        server.enqueue(json("""{"workspaces":[{"id":"W1","name":"Acme","slug":"acme","createdAt":1767268800000}]}"""))
        server.enqueue(json("""{"message":{"id":"M1","channelId":"C1","seq":4,"authorId":"U1","text":"hi","blocks":[],"createdAt":1767268800000,"deleted":false,"reactions":[],"replyCount":0,"replyUserIds":[],"files":[]}}"""))
        val agent = AgentClient("bat_x", options())
        val ws = agent.workspaceId()
        assertEquals("W1", ws)
        val posted = agent.postMessage(ws, "C1", AgentPostMessageRequest(text = "hi"), idempotencyKey = "k1")
        assertEquals(1767268800000, posted.message.createdAt)
        server.takeRequest()
        val req = server.takeRequest()
        assertEquals("/v1/w/W1/channels/C1/messages", req.url.encodedPath)
        assertEquals("Bearer bat_x", req.headers["Authorization"])
        assertEquals("k1", req.headers["Idempotency-Key"])
    }

    @Test fun `retryAfterSeconds reads seconds and dates`() {
        assertEquals(5, retryAfterSeconds("5"))
        assertEquals(10, retryAfterSeconds("Thu, 01 Jan 1970 00:00:10 GMT", 0))
        assertEquals(1, retryAfterSeconds(null))
    }

    @Test fun `user tokens - PKCE challenge, user_scope, verifier exchange and refresh`() {
        assertEquals("gpWCaDjIANI1pSTwyCzkU8PfXbJr3Ull9EqGcB1b1Ak", OAuth.Pkce("dBjftJeZ4CVP-mJ92ZbmBwZ0xq3qCIhzECc6OkJTlyM").challenge)
        val p = OAuth.Pkce()
        assertEquals(43, p.verifier.length)
        assertEquals(OAuth.Pkce(p.verifier).challenge, p.challenge)
        val url = OAuth.authorizeUrl("A1", redirectUri = "http://127.0.0.1:8765/cb", state = "s", userScopes = listOf("search:read"), codeChallenge = "ch").toHttpUrl()
        assertNull(url.queryParameter("scope"))
        assertEquals("search:read", url.queryParameter("user_scope"))
        assertEquals("ch", url.queryParameter("code_challenge"))
        assertEquals("S256", url.queryParameter("code_challenge_method"))

        server.enqueue(json("""{"ok":true,"authed_user":{"id":"U1","access_token":"bxp-1","token_type":"user","refresh_token":"bxr-1","expires_in":43200}}"""))
        server.enqueue(json("""{"ok":true,"authed_user":{"access_token":"bxp-2","refresh_token":"bxr-2","expires_in":43200}}"""))
        assertEquals("bxp-1", OAuth.exchangeCode("A1", code = "c", codeVerifier = "v", options = options()).authedUser?.accessToken)
        assertEquals(setOf("client_id=A1", "code=c", "code_verifier=v"), server.takeRequest().body!!.utf8().split("&").toSet())
        assertEquals("bxr-2", OAuth.refreshToken("A1", refreshToken = "bxr-1", options = options()).authedUser?.refreshToken)
        assertEquals(setOf("client_id=A1", "grant_type=refresh_token", "refresh_token=bxr-1"), server.takeRequest().body!!.utf8().split("&").toSet())
    }

    @Test fun `filesUploadV2 gets an upload URL, posts the bytes without the token, then shares the file`() {
        val upload = server.url("/u/1?k=2")
        server.enqueue(json("""{"ok":true,"upload_url":"$upload","file_id":"F1"}"""))
        server.enqueue(MockResponse.Builder().body("OK").build())
        server.enqueue(json("""{"ok":true,"files":[{"id":"F1","name":"a.txt","title":"A","mimetype":"text/plain","size":2}]}"""))
        val res = BundleClient("bxb-test", options()).filesUploadV2("C1", listOf(FileUpload("hi".toByteArray(), "a.txt", title = "A")), initialComment = "here")
        assertEquals("F1", res.files.first().id)
        val step1 = server.takeRequest()
        assertEquals("/api/files.getUploadURLExternal", step1.url.encodedPath)
        assertEquals("""{"filename":"a.txt","length":2}""", step1.body!!.utf8())
        val sent = server.takeRequest()
        assertEquals("/u/1", sent.url.encodedPath)
        assertEquals("hi", sent.body!!.utf8())
        assertNull(sent.headers["Authorization"])
        assertEquals("""{"files":[{"id":"F1","title":"A"}],"channel_id":"C1","initial_comment":"here"}""", server.takeRequest().body!!.utf8())
    }

    @Test fun `Socket Mode opens with the app token and dispatches envelopes with ack`() {
        server.enqueue(json("""{"ok":true,"url":"wss://x.test/v1/apps/socket?ticket=t"}"""))
        assertEquals("wss://x.test/v1/apps/socket?ticket=t", BundleClient("bxa-1", options()).apps.connections.open().url)
        val open = server.takeRequest()
        assertEquals("/api/apps.connections.open", open.url.encodedPath)
        assertEquals("Bearer bxa-1", open.headers["Authorization"])

        val sent = mutableListOf<String>()
        val seen = mutableListOf<String>()
        val client = SocketModeClient("bxa-1", options())
            .on("slash_commands") { seen += "slash"; it.ack(buildJsonObject { put("text", "hello") }) }
            .on("app_mention") { seen += "mention:" + it.eventType; it.ack(buildJsonObject { put("ignored", true) }) }
            .on("*") { seen += "*" }
        val slash = Json.parseToJsonElement("""{"envelope_id":"E1","type":"slash_commands","payload":{"command":"/hi"},"accepts_response_payload":true}""").jsonObject
        val mention = Json.parseToJsonElement("""{"envelope_id":"E2","type":"events_api","payload":{"event":{"type":"app_mention"}},"accepts_response_payload":false}""").jsonObject
        client.dispatch(SocketModeRequest.parse(slash) { sent += it }!!)
        client.dispatch(SocketModeRequest.parse(mention) { sent += it }!!)
        assertEquals(listOf("slash", "*", "mention:app_mention", "*"), seen)
        assertEquals(listOf("""{"envelope_id":"E1","payload":{"text":"hello"}}""", """{"envelope_id":"E2"}"""), sent)
        assertNull(SocketModeRequest.parse(Json.parseToJsonElement("""{"type":"hello"}""").jsonObject) {})
        client.close()
    }
}
