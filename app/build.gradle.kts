plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "org.rockupdater"
    compileSdk = 37
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "org.rockupdater"
        minSdk = 31
        targetSdk = 36
        versionCode = 12
        versionName = "2.10"
    }
    // The release key: its file and password come from the environment; without them, this computer's debug key
    val key = System.getenv("ROCK_APP_KEY")
    if (key != null) signingConfigs.create("rock") {
        storeFile = file(key); keyAlias = "rock"
        storePassword = System.getenv("ROCK_APP_KEY_PASSWORD"); keyPassword = storePassword
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.getByName(if (key != null) "rock" else "debug")
        }
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true // the screens are drawn by Robolectric
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.material3:material3:1.5.0")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("no.nordicsemi.android:dfu:2.12.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation(platform("androidx.compose:compose-bom:2026.09.00"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

tasks.withType<Test>().configureEach {
    providers.gradleProperty("update").orNull?.let { systemProperty("update", it) }
}
