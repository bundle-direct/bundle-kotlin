package direct.bundle.sdk

import java.io.IOException

/**
 * Errors the SDK throws, one class per cause (as Slack's SDKs). They extend IOException, so the generated calls'
 * `@Throws(IOException::class)` covers them and OkHttp passes them through unchanged.
 */
sealed class BundleException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The API answered `ok: false`. [error] is its code, such as `channel_not_found` or `missing_scope`. */
class BundleApiException(
    val method: String,
    val error: String,
    /** With `missing_scope`: the scope the method needs. */
    val needed: String? = null,
    val provided: String? = null,
    val detail: String? = null,
) : BundleException("$method failed: $error" + (needed?.let { " (needs $it)" } ?: "") + (detail?.let { ": $it" } ?: ""))

/** Rate limited, and the client was told not to wait or ran out of retries. Wait [retryAfterSeconds]. */
class RateLimitedException(val retryAfterSeconds: Long, val method: String?) :
    BundleException("${method ?: "request"} was rate limited; retry after ${retryAfterSeconds}s")

/** A request from Bundle failed signature verification. */
class SignatureException(message: String) : BundleException(message)
