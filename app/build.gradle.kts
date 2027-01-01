plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.procompress.vault"
    compileSdk = 34
    defaultConfig {
        buildConfigField("String", "STARTIO_APP_ID", "\"211152866\"")
        applicationId = "com.procompress.vault"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }
    signingConfigs {
        getByName("debug") {
            storeFile = file("procompress_fixed.jks")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        buildConfig = true
        compose = true }
    composeOptions { kotlinCompilerExtensionVersion = "1.5.14" }
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
}
// app/google-services.json (if present) overrides the Firebase strings in res/values/strings.xml.
val gsFile = file("google-services.json")
if (gsFile.exists()) {
    fun Any?.obj(k: String): Any? = (this as? Map<*, *>)?.get(k)
    fun Any?.list(): List<Any?> = this as? List<*> ?: emptyList<Any?>()
    val json: Any? = groovy.json.JsonSlurper().parse(gsFile)
    val client = json.obj("client").list().firstOrNull {
        it.obj("client_info").obj("android_client_info").obj("package_name") == "com.procompress.vault"
    } ?: throw GradleException("google-services.json has no Android app for com.procompress.vault")
    val oauth = client.obj("oauth_client").list() +
        client.obj("services").obj("appinvite_service").obj("other_platform_oauth_client").list()
    val values = mapOf(
        "default_web_client_id" to oauth.firstOrNull { (it.obj("client_type") as? Number)?.toInt() == 3 }.obj("client_id"),
        "firebase_app_id" to client.obj("client_info").obj("mobilesdk_app_id"),
        "firebase_api_key" to client.obj("api_key").list().firstOrNull().obj("current_key"),
        "firebase_project_id" to json.obj("project_info").obj("project_id"),
        "firebase_storage_bucket" to json.obj("project_info").obj("storage_bucket"),
    )
    val lines = values.entries.mapNotNull { (k, v) -> (v as? String)?.let { "    <string name=\"$k\" translatable=\"false\">$it</string>" } }
    val resDir = rootProject.file(".gradle/firebase-res")
    resDir.resolve("values").mkdirs()
    resDir.resolve("values/firebase.xml").writeText(lines.joinToString("\n", "<resources>\n", "\n</resources>\n"))
    listOf("debug", "release").forEach { android.sourceSets.getByName(it).res.srcDir(resDir) }
}

dependencies {
    implementation("io.github.jamaismagic.ffmpeg:ffmpeg-kit-main-full-gpl-16kb:6.1.4")
    implementation("com.startapp:inapp-sdk:5.1.0")
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.3")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    val media3 = "1.3.1"
    implementation("androidx.media3:media3-common:$media3")
    implementation("androidx.media3:media3-datasource:$media3")
    implementation("com.google.android.gms:play-services-auth:21.2.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-transformer:$media3")
    implementation("androidx.media3:media3-effect:$media3")
    implementation("androidx.credentials:credentials:1.2.2")
    implementation("androidx.credentials:credentials-play-services-auth:1.2.2")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")
    implementation("io.coil-kt:coil-compose:2.6.0")
    implementation(platform("com.google.firebase:firebase-bom:33.1.2"))
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-storage")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.8.1")
}
