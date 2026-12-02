import java.net.URL

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.gupzy.chats"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.gupzy.chats"
        minSdk = 26
        targetSdk = 34
        versionCode = 8
        versionName = "2.0.0"

        // The Gupchats screen is hosted inside your Gupzy website (folder /gupchats/).
        // Change this if your site lives on another domain.
        buildConfigField("String", "GUPCHATS_URL", "\"https://gupzy.com/gupchats/\"")
    }

    signingConfigs {
        create("gupzy") {
            storeFile = file("gupzy.jks")
            storePassword = "gupzy123"
            keyAlias = "gupzy"
            keyPassword = "gupzy123"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("gupzy")
        }
        release {
            signingConfig = signingConfigs.getByName("gupzy")
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.gms:play-services-auth:21.2.0")
    // Push notifications (FCM)
    implementation(platform("com.google.firebase:firebase-bom:33.1.2"))
    implementation("com.google.firebase:firebase-messaging")
}

// Push needs app/google-services.json (Firebase Console -> Project settings -> Your apps -> Android app com.gupzy.chats).
// The build still works without that file; only push is disabled.
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

// Offline first launch: the Firebase web scripts are copied into the app (assets/offline) at build time (needs internet on the build PC, once).
val fetchOfflineAssets by tasks.registering {
    doLast {
        val dir = file("src/main/assets/offline"); dir.mkdirs()
        listOf("app", "auth", "firestore").forEach { n ->
            val f = File(dir, "firebase-$n-compat.js")
            if (!f.exists() || f.length() < 1000) {
                try { URL("https://www.gstatic.com/firebasejs/10.12.2/firebase-$n-compat.js").openStream().use { i -> f.outputStream().use { o -> i.copyTo(o) } } }
                catch (e: Exception) { println("offline asset skipped: $n (" + e.message + ")"); f.delete() }
            }
        }
    }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(fetchOfflineAssets) }
