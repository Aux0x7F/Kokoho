import java.util.Properties

plugins {
    id("com.android.application")
    id("com.google.devtools.ksp")
    id("com.google.protobuf")
}

// Bump both for every release or staged next build. versionName ends up in the APK file name.
val baseVersionCode = 1449
val baseVersionName = "1.4.0"
val nextIteration = 13
val releaseChannel = "public"
val appVersionCode = baseVersionCode
val appVersionName = baseVersionName
val updateManifestPath = "/v1/update/latest"

// Release signing credentials live in keystore.properties (git-ignored).
// Without that file, release builds are produced unsigned.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// APKs come out as Kokoho-v<versionName>-<buildType>.apk
base.archivesName.set("Kokoho-v$appVersionName")

android {
    namespace = "org.tucsoncommunity.kokoho"
    compileSdk = 37

    defaultConfig {
        applicationId = "org.tucsoncommunity.kokoho"
        minSdk = 26
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName

        buildConfigField("String", "RELEASE_CHANNEL", "\"$releaseChannel\"")
        buildConfigField("String", "UPDATE_MANIFEST_PATH", "\"$updateManifestPath\"")
        buildConfigField("String", "DEFAULT_HUB_URL", "\"https://kokoho.tucsoncommunity.online\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (keystoreProps.containsKey("storeFile")) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    // FOSS-only build: free software only (MapLibre + OpenFreeMap, zero Google Play Services).
    flavorDimensions += "maps"
    productFlavors {
        create("foss") {
            dimension = "maps"
            buildConfigField("String", "MAPBOX_TOKEN", "\"\"")
        }
    }

    buildTypes {
        debug {
            // Installs next to the release app without touching it, and tracks /v1/update/next for debug OTAs.
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-next.$nextIteration"
            buildConfigField("String", "RELEASE_CHANNEL", "\"next\"")
            buildConfigField("String", "UPDATE_MANIFEST_PATH", "\"/v1/update/next\"")
            buildConfigField("String", "DEFAULT_HUB_URL", "\"https://kokoho-next.tucsoncommunity.online\"")
        }
        release {
            isDebuggable = false
            vcsInfo.include = false
            signingConfig = signingConfigs.findByName("release")
            // The map engines' native libraries are ~15 MB per CPU type: ARM phones only, 64-bit and 32-bit
            // (older or low-end phones), not the x86 emulator builds, which debug builds keep.
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    // Native libraries stored compressed: a much smaller APK to download (unpacked once at install).
    packaging {
        jniLibs { useLegacyPackaging = true }
        resources {
            excludes += setOf(
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
                "META-INF/*.version",
                "META-INF/**/LICENSE*",
                "META-INF/kotlin-project-structure-metadata.json",
                "META-INF/version-control-info.textproto",
                "**/NOTICE.md"
            )
        }
    }

    // Keep pre-compressed `.gz` reference tables intact so aapt2 does not alter them.
    androidResources {
        noCompress += listOf("gz")
    }

    // No Google-encrypted dependency list in the APK or bundle (F-Droid's scanner flags it; only Play reads it).
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.maxHeapSize = "768m"
            it.maxParallelForks = 1
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

// Generates WazeProto (the Waze direct backend's wire format) from src/main/proto/waze.proto.
protobuf {
    // -Prfs.protoc=/path/to/protoc uses a local protoc (e.g. a distribution's) instead of the one from Maven Central.
    protoc {
        val local = providers.gradleProperty("rfs.protoc").orNull
        if (local != null) path = local else artifact = "com.google.protobuf:protoc:4.35.0"
    }
    generateProtoTasks {
        all().forEach { task -> task.builtins { maybeCreate("java").option("lite") } }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    // Pull the list down to check Waze now.
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.2.0")
    implementation("androidx.lifecycle:lifecycle-service:2.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("androidx.activity:activity-ktx:1.13.0")

    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")

    implementation("com.google.code.gson:gson:2.14.0")
    implementation("com.google.zxing:core:3.5.4")
    // Waze direct backend: lite protobuf runtime for the app protocol.
    implementation("com.google.protobuf:protobuf-javalite:4.35.0")

    // OpenStreetMap map view (Apache-2.0, no API key). Tiles are the only network use.
    implementation("org.osmdroid:osmdroid-android:6.1.20")
    // The map engine (3D driving view): vector maps with a real 3D camera. The Vulkan + OpenGL build picks Vulkan only
    // where the phone has it and OpenGL ES everywhere else (the plain build is Vulkan-only and crashes the app on phones
    // without Vulkan, e.g. Android 9 phones with a PowerVR GE8320).
    implementation("org.maplibre.gl:android-sdk-vulkan-opengl:13.6.1")

    // Android Auto (Car App Library, template-based UI; "projected" = phone-driven Android Auto)
    implementation("androidx.car.app:app:1.7.0")
    implementation("androidx.car.app:app-projected:1.7.0")
    // Android Auto media-style screen (MediaBrowserServiceCompat).
    implementation("androidx.media:media:1.7.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.car.app:app-testing:1.7.0")
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation("androidx.test:core:1.7.0")
}
