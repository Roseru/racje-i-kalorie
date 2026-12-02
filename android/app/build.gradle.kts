plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

android {
    namespace = "pl.roseru.kalorie"
    compileSdk = 35
    defaultConfig {
        applicationId = "pl.roseru.kalorie"
        minSdk = 26
        targetSdk = 35
        versionCode = 59
        versionName = "0.9.0"
        // Public deployment configuration only. No credentials or client secret in the APK.
        val issuer = providers.gradleProperty("CALORIE_OIDC_ISSUER").orElse("").get()
        require(issuer.none { it == '\n' || it == '\r' || it == '"' || it == '\\' })
        resValue("string", "oidc_issuer", issuer)
        val apiBase = providers.gradleProperty("CALORIE_API_BASE_URL").orElse("").get()
        require(apiBase.none { it == '\n' || it == '\r' || it == '"' || it == '\\' })
        resValue("string", "api_base_url", apiBase)
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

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
    debugImplementation(libs.compose.tooling)
}
