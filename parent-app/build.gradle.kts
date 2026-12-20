plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.google.services)
}

android {
    namespace = "pl.familylocator.parent"
    compileSdk = 35

    defaultConfig {
        applicationId = "pl.familylocator.parent"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"

        // ${MAPS_API_KEY} placeholder used in AndroidManifest.xml. Put
        // MAPS_API_KEY=your-key in local.properties (gitignored) or pass
        // -PMAPS_API_KEY=... on the command line; empty string if unset so
        // the build still succeeds (the map feature itself uses osmdroid,
        // this key is only read by an unused Google Maps meta-data entry).
        val mapsApiKey = (project.findProperty("MAPS_API_KEY") as String?)
            ?: System.getenv("MAPS_API_KEY")
            ?: ""
        manifestPlaceholders["MAPS_API_KEY"] = mapsApiKey
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    // Unit tests live in `test/java` (not the Gradle-default `src/test/java`).
    sourceSets {
        getByName("test") {
            java.srcDirs("test/java")
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(project(":shared"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.core.ktx)

    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.auth)
    implementation(libs.firebase.firestore)
    implementation(libs.firebase.messaging)
    implementation(libs.firebase.functions)
    implementation(libs.kotlinx.coroutines.play.services)

    implementation(libs.play.services.location)
    implementation(libs.osmdroid.android)
    implementation(libs.webrtc)

    testImplementation(libs.junit)
}
