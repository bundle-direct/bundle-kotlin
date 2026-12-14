// direct.bundle:bundle-sdk, the Bundle SDK for Kotlin/JVM and Android.
// The API types and calls are generated at build time by OpenAPI Generator (kotlin, jvm-okhttp4, kotlinx.serialization)
// from ../spec/openapi.json into build/generated/openapi; src/main/kotlin is the thin Slack-style runtime on top.
import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinJvm
import org.gradle.plugins.signing.SigningExtension
import org.openapitools.generator.gradle.plugin.tasks.GenerateTask

plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    id("org.openapi.generator") version "7.28.0"
    `java-library`
    // Maven Central (Central Portal) publishing and signing.
    id("com.vanniktech.maven.publish") version "0.37.0"
}

group = "direct.bundle"
version = "0.1.0"

// Bytecode for Java 17 (Android and servers), built with whatever JDK 17+ runs Gradle.
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }

val generated = layout.buildDirectory.dir("generated/openapi")

val generateApi by tasks.registering(GenerateTask::class) {
    generatorName.set("kotlin")
    library.set("jvm-okhttp4")
    inputSpec.set(layout.projectDirectory.file("spec/openapi.json").asFile.path)
    outputDir.set(generated.get().asFile.path)
    packageName.set("direct.bundle.sdk.generated")
    apiPackage.set("direct.bundle.sdk.generated.api")
    modelPackage.set("direct.bundle.sdk.generated.models")
    // `chat.postMessage` → ChatApi.postMessage (the tag is the class), as Slack's SDKs name them.
    removeOperationIdPrefix.set(true)
    additionalProperties.set(mapOf("removeOperationIdPrefixDelimiter" to ".", "removeOperationIdPrefixCount" to 1))
    configOptions.set(
        mapOf(
            "serializationLibrary" to "kotlinx_serialization",
            "enumPropertyNaming" to "UPPERCASE",
            "omitGradleWrapper" to "true",
            "sourceFolder" to "src/main/kotlin",
        ),
    )
    // Free-form JSON (Block Kit blocks, Slack-shaped messages) as kotlinx.serialization's JsonElement/JsonObject.
    typeMappings.set(mapOf("AnyType" to "JsonElement", "object" to "JsonObject", "integer" to "kotlin.Long"))
    importMappings.set(mapOf("JsonElement" to "kotlinx.serialization.json.JsonElement", "JsonObject" to "kotlinx.serialization.json.JsonObject"))
    // `views.open` is ViewsApi.open, not callOpen (`open` is only a soft keyword in Kotlin).
    reservedWordsMappings.set(mapOf("open" to "open"))
    generateApiTests.set(false)
    generateModelTests.set(false)
    generateApiDocumentation.set(false)
    generateModelDocumentation.set(false)
}

sourceSets["main"].kotlin.srcDir(generated.map { it.dir("src/main/kotlin") })
tasks.named("compileKotlin") { dependsOn(generateApi) }
tasks.matching { it.name == "sourcesJar" }.configureEach { dependsOn(generateApi) }

dependencies {
    api("com.squareup.okhttp3:okhttp:5.5.1")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    testImplementation(kotlin("test"))
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
    testImplementation("org.junit.jupiter:junit-jupiter:5.14.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.14.4")
}

tasks.test { useJUnitPlatform() }

// ./gradlew publishToMavenCentral -PmavenCentralUsername=… -PmavenCentralPassword=… -Psigning.gnupg.keyName=<fingerprint>
// (the Central Portal user token; the release is signed with the local GnuPG key of sdk@bundle.direct).
mavenPublishing {
    configure(KotlinJvm(javadocJar = JavadocJar.Empty(), sourcesJar = true))
    publishToMavenCentral(automaticRelease = true)
    signAllPublications()
    coordinates("direct.bundle", "bundle-sdk", version.toString())
    pom {
        name.set("Bundle SDK")
        description.set("Official Bundle SDK for Kotlin and Java: Web API client, OAuth, request verification, webhooks and agents.")
        url.set("https://bundle.direct/developers/sdks")
        licenses { license { name.set("MIT"); url.set("https://opensource.org/licenses/MIT") } }
        developers { developer { id.set("bundle"); name.set("Bundle"); email.set("sdk@bundle.direct"); url.set("https://bundle.direct") } }
        scm {
            url.set("https://github.com/bundle-direct/bundle-kotlin")
            connection.set("scm:git:https://github.com/bundle-direct/bundle-kotlin.git")
            developerConnection.set("scm:git:ssh://git@github.com/bundle-direct/bundle-kotlin.git")
        }
    }
}

extensions.configure<SigningExtension> { useGpgCmd() }
