plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "pl.familylocator.shared"
    compileSdk = 35

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)

    // `api` so parent-app/child-app get the Firebase types transitively
    // through `implementation(project(":shared"))`, since FirebaseRepository
    // and the model classes expose them directly in their public signatures.
    implementation(platform(libs.firebase.bom))
    api(libs.firebase.auth)
    api(libs.firebase.firestore)
    api(libs.firebase.messaging)
    api(libs.firebase.functions)

    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.coroutines.play.services)
}
