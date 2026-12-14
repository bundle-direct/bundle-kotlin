<img src="https://github.com/bundle-direct.png" alt="Bundle" width="64" height="64">

# direct.bundle:bundle-sdk (Kotlin / Java)

The official Bundle SDK for Kotlin and Java (JVM 17+, Android). Guides: https://bundle.direct/developers/sdks

```kotlin
val bundle = BundleClient(System.getenv("BUNDLE_BOT_TOKEN"))
val sent = bundle.chat.postMessage(ChatPostMessageRequest(channel = "C123", text = "Hello"))
```

Calls block (OkHttp); on Android, run them on `Dispatchers.IO`.

- `BundleClient`: `chat`, `conversations`, `users`, `reactions`, `views`, `functions`, `auth`; `BundleClient.paginate`.
- Retries (`RetryConfig`), `BundleApiException` / `RateLimitedException`.
- `RequestVerifier`, `OAuth`, `IncomingWebhook`, `respond`, `AgentClient` (with `listen` on OkHttp's WebSocket).

## Development

The API classes and models are generated at build time by [OpenAPI Generator](https://openapi-generator.tech) (`kotlin`,
`jvm-okhttp4`, kotlinx.serialization) from `../spec/openapi.json` into `build/generated/openapi`. Gradle runs through `heavy`:

```bash
cd sdks/kotlin && heavy run --class general -- ./gradlew --no-daemon test
```

The checks run these tests in the `android` unit.

---

This repository is a release mirror of the SDK in Bundle's monorepo, where changes are made. Issues are welcome here. License: MIT.
