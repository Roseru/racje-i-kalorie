import java.net.URI
import java.util.Locale
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

val localSettings = Properties().apply {
    val settingsFile = rootProject.file("local.properties")
    if (settingsFile.isFile) settingsFile.inputStream().use { load(it) }
}
fun endpointSetting(name: String): String =
    providers.gradleProperty(name).orNull ?: localSettings.getProperty(name, "")

data class Endpoints(val api: String, val issuer: String) {
    fun origin(apiProperty: String, issuerProperty: String): URI {
        val uri = runCatching { URI(api) }.getOrNull()
        require(uri != null && uri.scheme == "https" && uri.host != null && uri.rawPath == "/api/v1" &&
            uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null
        ) { "Set $apiProperty to an HTTPS endpoint ending in /api/v1." }
        require(issuer == uri.resolve("/realms/kalorie").toASCIIString()) {
            "$issuerProperty must use the same origin and /realms/kalorie."
        }
        return uri
    }
}

val publicApiProperty = "CALORIE_API_BASE_URL"
val publicIssuerProperty = "CALORIE_OIDC_ISSUER"
val localApiProperty = "CALORIE_LOCAL_API_BASE_URL"
val localIssuerProperty = "CALORIE_LOCAL_OIDC_ISSUER"
val publicEndpoints = Endpoints(endpointSetting(publicApiProperty), endpointSetting(publicIssuerProperty))
val localEndpoints = Endpoints(endpointSetting(localApiProperty), endpointSetting(localIssuerProperty))
val qaOrigin = "https://calorie-qa.invalid"
val qaEndpoints = Endpoints("$qaOrigin/api/v1", "$qaOrigin/realms/kalorie")

val uploadStore = providers.environmentVariable("CALORIE_UPLOAD_STORE_FILE").orNull
val uploadAlias = providers.environmentVariable("CALORIE_UPLOAD_KEY_ALIAS").orNull
val uploadStorePassword = providers.environmentVariable("CALORIE_UPLOAD_STORE_PASSWORD").orNull
val uploadKeyPassword = providers.environmentVariable("CALORIE_UPLOAD_KEY_PASSWORD").orNull
val appVersionCode = providers.gradleProperty("CALORIE_VERSION_CODE").orNull?.toInt() ?: 60
val appVersionName = providers.gradleProperty("CALORIE_VERSION_NAME").orNull ?: "1.0.0"

val verifyPublicEndpoints = tasks.register("verifyPublicEndpoints") {
    doLast {
        val api = publicEndpoints.origin(publicApiProperty, publicIssuerProperty)
        val host = api.host.lowercase(Locale.ROOT)
        val dnsLabel = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
        val labels = host.split('.')
        val forbiddenDomains = listOf(
            "local", "localhost", "localdomain", "internal", "invalid", "test", "example", "onion", "alt", "home.arpa",
            "example.com", "example.net", "example.org", "sslip.io", "nip.io", "xip.io", "localtest.me", "lvh.me",
            "traefik.me", "vcap.me", "localhost.direct", "localhost.run", "local.gd", "127-0-0-1.org",
        )
        require(publicEndpoints.api == "https://$host/api/v1" && host.length <= 253 && labels.size >= 2 &&
            labels.all(dnsLabel::matches) && labels.last().matches(Regex("[a-z]{2,63}")) &&
            forbiddenDomains.none { host == it || host.endsWith(".$it") }
        ) { "$publicApiProperty must use https://<stable-public-domain>/api/v1." }
    }
}
val verifyLocalEndpoints = tasks.register("verifyLocalEndpoints") {
    doLast {
        val api = localEndpoints.origin(localApiProperty, localIssuerProperty)
        require(api.host in setOf("10.0.2.2", "127.0.0.1", "localhost") && api.port in -1..65535 && api.port != 0) {
            "$localApiProperty must use localhost, 127.0.0.1 or the Android Emulator host 10.0.2.2."
        }
    }
}
val verifyUploadSigning = tasks.register("verifyUploadSigning") {
    doLast {
        require(!uploadStore.isNullOrBlank() && file(uploadStore).isFile &&
            listOf(uploadAlias, uploadStorePassword, uploadKeyPassword).all { !it.isNullOrBlank() }) {
            "Configure the four CALORIE_UPLOAD_* signing environment variables."
        }
    }
}
val verifyReleaseSettings = tasks.register("verifyReleaseSettings") {
    dependsOn(verifyPublicEndpoints, verifyUploadSigning)
    doLast {
        require(appVersionCode > 59 && appVersionName.isNotBlank()) { "Set a new release version." }
    }
}

// Only the explicitly selected local variant can import this certificate.
val developmentCa = rootProject.file("dev-ca.pem")
val localTlsResources = layout.buildDirectory.dir("generated/local-tls/res")
val verifyDevelopmentCa = tasks.register("verifyDevelopmentCa") {
    doLast {
        require(developmentCa.isFile && developmentCa.readText().trim().matches(
            Regex("-----BEGIN CERTIFICATE-----[A-Za-z0-9+/=\\s]+-----END CERTIFICATE-----")
        )) { "The local build requires android/dev-ca.pem with one public PEM certificate." }
    }
}
val copyDevelopmentCa = tasks.register<Sync>("copyDevelopmentCa") {
    dependsOn(verifyDevelopmentCa)
    from(developmentCa) {
        into("raw")
        rename { "development_ca.pem" }
    }
    into(localTlsResources)
}

android {
    namespace = "pl.roseru.kalorie"
    compileSdk = 36
    defaultConfig {
        applicationId = "pl.roseru.kalorie"
        minSdk = 26
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
    }
    signingConfigs {
        create("upload") {
            storeFile = uploadStore?.let { file(it) }
            storePassword = uploadStorePassword
            keyAlias = uploadAlias
            keyPassword = uploadKeyPassword
        }
    }
    buildTypes {
        fun com.android.build.api.dsl.ApplicationBuildType.useEndpoints(endpoints: Endpoints) {
            // Values are checked against the selected environment before packaging.
            resValue("string", "api_base_url", endpoints.api)
            resValue("string", "oidc_issuer", endpoints.issuer)
        }
        val publicDebug = getByName("debug")
        val publicRelease = getByName("release") {
            applicationIdSuffix = ".play"
            signingConfig = signingConfigs.getByName("upload")
        }
        create("local") {
            initWith(publicDebug)
            matchingFallbacks += "debug"
            useEndpoints(localEndpoints)
        }
        create("qa") {
            initWith(publicDebug)
            applicationIdSuffix = ".qa"
            matchingFallbacks += "debug"
            useEndpoints(qaEndpoints)
        }
        create("qaRelease") {
            initWith(publicRelease)
            applicationIdSuffix = ".play.qa"
            matchingFallbacks += "release"
            useEndpoints(qaEndpoints)
        }
        publicDebug.isDefault = true
        publicDebug.useEndpoints(publicEndpoints)
        publicRelease.useEndpoints(publicEndpoints)
    }
    sourceSets {
        for (name in listOf("qa", "qaRelease")) {
            getByName(name).java.srcDir("src/release/java")
        }
        getByName("local").res.srcDir(localTlsResources)
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}
tasks.matching { it.name == "preDebugBuild" }.configureEach { dependsOn(verifyPublicEndpoints) }
tasks.matching { it.name == "preLocalBuild" }.configureEach { dependsOn(copyDevelopmentCa, verifyLocalEndpoints) }
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(verifyReleaseSettings) }
tasks.matching { it.name == "preQaReleaseBuild" }.configureEach { dependsOn(verifyUploadSigning) }

ksp { arg("room.schemaLocation", layout.buildDirectory.dir("room-schemas").get().asFile.path) }

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.lifecycle.runtime)
    implementation(libs.navigation.compose)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.datastore.preferences)
    implementation("androidx.work:work-runtime-ktx:2.10.5")
    implementation(libs.appauth)
    implementation(libs.retrofit)
    implementation(libs.okhttp)
    implementation(libs.jackson.core)
    implementation(libs.exifinterface)
    testImplementation(libs.junit)
    debugImplementation(libs.compose.tooling)
}
