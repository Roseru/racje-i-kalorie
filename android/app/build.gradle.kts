import java.net.URI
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
fun publicSetting(name: String): String =
    providers.gradleProperty(name).orNull ?: localSettings.getProperty(name, "")

val uploadStore = providers.environmentVariable("CALORIE_UPLOAD_STORE_FILE").orNull
val uploadAlias = providers.environmentVariable("CALORIE_UPLOAD_KEY_ALIAS").orNull
val uploadStorePassword = providers.environmentVariable("CALORIE_UPLOAD_STORE_PASSWORD").orNull
val uploadKeyPassword = providers.environmentVariable("CALORIE_UPLOAD_KEY_PASSWORD").orNull
val releaseApi = publicSetting("CALORIE_API_BASE_URL")
val releaseIssuer = publicSetting("CALORIE_OIDC_ISSUER")
val appVersionCode = providers.gradleProperty("CALORIE_VERSION_CODE").orNull?.toInt() ?: 60
val appVersionName = providers.gradleProperty("CALORIE_VERSION_NAME").orNull ?: "1.0.0"

val verifyReleaseSettings = tasks.register("verifyReleaseSettings") {
    doLast {
        require(appVersionCode > 59 && appVersionName.isNotBlank()) { "Set a new release version." }
        val api = URI(releaseApi)
        val host = api.host.orEmpty().lowercase()
        require(api.scheme == "https" && api.rawPath == "/api/v1" && api.userInfo == null &&
            api.rawQuery == null && api.fragment == null && api.port in listOf(-1, 443) &&
            host.matches(Regex("[a-z0-9][a-z0-9.-]*\\.[a-z]{2,}")) &&
            listOf(".local", ".localhost", ".internal", ".invalid", ".test", ".example").none(host::endsWith)
        ) { "CALORIE_API_BASE_URL must use the public HTTPS host and /api/v1." }
        require(releaseIssuer == api.resolve("/realms/kalorie").toASCIIString()) {
            "CALORIE_OIDC_ISSUER must match the public host and /realms/kalorie."
        }
        require(!uploadStore.isNullOrBlank() && file(uploadStore).isFile &&
            listOf(uploadAlias, uploadStorePassword, uploadKeyPassword).all { !it.isNullOrBlank() }) {
            "Configure the four CALORIE_UPLOAD_* signing environment variables."
        }
    }
}

// Only this one public certificate can be added to a local debug build.
val developmentCa = rootProject.file("dev-ca.pem")
val localTlsResources = layout.buildDirectory.dir("generated/local-tls/res")
val copyDevelopmentCa = tasks.register<Sync>("copyDevelopmentCa") {
    from(developmentCa) { into("raw"); rename { "development_ca.pem" } }
    into(localTlsResources)
    doFirst {
        require(developmentCa.readText().trim().matches(
            Regex("-----BEGIN CERTIFICATE-----[A-Za-z0-9+/=\\s]+-----END CERTIFICATE-----")
        )) { "dev-ca.pem must contain one public PEM certificate." }
    }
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
        // Public deployment configuration only. No credentials or client secret in the APK.
        val issuer = publicSetting("CALORIE_OIDC_ISSUER")
        require(issuer.none { it == '\n' || it == '\r' || it == '"' || it == '\\' })
        resValue("string", "oidc_issuer", issuer)
        val apiBase = publicSetting("CALORIE_API_BASE_URL")
        require(apiBase.none { it == '\n' || it == '\r' || it == '"' || it == '\\' })
        resValue("string", "api_base_url", apiBase)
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
        getByName("release") {
            applicationIdSuffix = ".play"
            signingConfig = signingConfigs.getByName("upload")
        }
    }
    if (developmentCa.isFile) {
        sourceSets.getByName("debug") {
            manifest.srcFile("src/localTls/AndroidManifest.xml")
            res.srcDir("src/localTls/res")
            res.srcDir(localTlsResources)
        }
        tasks.matching { it.name == "preDebugBuild" }.configureEach { dependsOn(copyDevelopmentCa) }
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(verifyReleaseSettings) }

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
