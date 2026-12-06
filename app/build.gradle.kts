plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "ai.universal.runtime"
    compileSdk = 35
    defaultConfig {
        applicationId = "ai.universal.runtime"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        resources {
            excludes += setOf("META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/*.kotlin_module")
        }
    }
    lint {
        // The starter UI is built in code; keep lint informative but don't fail CI on it.
        abortOnError = false
    }
}

// Bundle the repo's seeds/ folder (e.g. seeds/example-game-player/seed.json) as app assets.
val bundleSeeds = tasks.register<Copy>("bundleSeeds") {
    from(rootProject.file("seeds"))
    into(layout.buildDirectory.dir("generated/seedAssets/seeds"))
}
android.sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/seedAssets"))
tasks.named("preBuild") { dependsOn(bundleSeeds) }

dependencies {
    implementation(project(":core"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
