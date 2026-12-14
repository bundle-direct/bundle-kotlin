package direct.bundle.sdk

import direct.bundle.sdk.generated.api.OauthApi
import direct.bundle.sdk.generated.models.OauthV2AccessResponse
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Installing an app in other workspaces (OAuth 2): [authorizeUrl] → the person approves → [exchangeCode] with the
 * `code` from your redirect URL. Check `state` on the way back.
 *
 * User tokens (`bxp-…`) act as the member who approved: ask with `userScopes`, read `authedUser`. Apps that can't keep
 * a secret (Android, desktop, CLIs) use PKCE instead of the client secret:
 *
 *     val pkce = OAuth.Pkce()
 *     val url = OAuth.authorizeUrl(clientId, userScopes = listOf("search:read"), redirectUri = cb, state = state, codeChallenge = pkce.challenge)
 *     val res = OAuth.exchangeCode(clientId, code = code, codeVerifier = pkce.verifier, redirectUri = cb)
 *     // with token rotation on, before res.authedUser?.expiresIn runs out:
 *     val next = OAuth.refreshToken(clientId, refreshToken = res.authedUser!!.refreshToken!!)
 */
object OAuth {
    /**
     * @param scopes bot scopes, such as `chat:write` (the install gets a bot token).
     * @param userScopes user scopes, such as `search:read` (the member who approves gets a user token).
     * @param codeChallenge PKCE's [Pkce.challenge]; then exchange the code with its verifier and no secret.
     */
    @JvmStatic
    @JvmOverloads
    fun authorizeUrl(
        clientId: String,
        scopes: List<String> = emptyList(),
        redirectUri: String,
        state: String,
        userScopes: List<String> = emptyList(),
        codeChallenge: String? = null,
        baseUrl: String = DEFAULT_BASE_URL,
    ): String {
        require(scopes.isNotEmpty() || userScopes.isNotEmpty()) { "authorizeUrl: pass scopes, userScopes or both" }
        val b = "$baseUrl/oauth/authorize".toHttpUrl().newBuilder().addQueryParameter("client_id", clientId)
        if (scopes.isNotEmpty()) b.addQueryParameter("scope", scopes.joinToString(","))
        if (userScopes.isNotEmpty()) b.addQueryParameter("user_scope", userScopes.joinToString(","))
        b.addQueryParameter("redirect_uri", redirectUri).addQueryParameter("state", state)
        if (codeChallenge != null) b.addQueryParameter("code_challenge", codeChallenge).addQueryParameter("code_challenge_method", "S256")
        return b.build().toString()
    }

    /** A random `state` (128 bits, URL-safe). */
    @JvmStatic
    fun newState(): String = base64url(random(16))

    /** PKCE (RFC 7636, S256): a random [verifier] (256 bits) and its [challenge], BASE64URL(SHA-256(verifier)). */
    class Pkce @JvmOverloads constructor(val verifier: String = base64url(random(32))) {
        val challenge: String = base64url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
    }

    /**
     * oauth.v2.access: the code → the bot token (`accessToken`) and/or the member's user token (`authedUser`). Pass
     * [clientSecret], or [codeVerifier] with PKCE. Throws [BundleApiException] (`invalid_code`, …).
     */
    @JvmStatic
    @JvmOverloads
    fun exchangeCode(clientId: String, clientSecret: String? = null, code: String, redirectUri: String? = null, codeVerifier: String? = null, options: ClientOptions = ClientOptions()): OauthV2AccessResponse {
        require(clientSecret != null || codeVerifier != null) { "exchangeCode: pass clientSecret or codeVerifier" }
        return OauthApi(options.baseUrl, options.okHttp()).v2Access(clientId = clientId, clientSecret = clientSecret, code = code, codeVerifier = codeVerifier, redirectUri = redirectUri)
    }

    /** Token rotation: a refresh token (`bxr-…`, single use) → a new user token and the next refresh token, in `authedUser`. */
    @JvmStatic
    @JvmOverloads
    fun refreshToken(clientId: String, clientSecret: String? = null, refreshToken: String, options: ClientOptions = ClientOptions()): OauthV2AccessResponse =
        OauthApi(options.baseUrl, options.okHttp()).v2Access(clientId = clientId, clientSecret = clientSecret, grantType = OauthApi.GrantTypeV2Access.REFRESH_TOKEN, refreshToken = refreshToken)

    private fun random(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }
    private fun base64url(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
}
