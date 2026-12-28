plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.rackly"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.rackly"
        minSdk = 26          // Android 8+ (заодно APK подписывается схемами v1+v2+v3)
        targetSdk = 35
        // Номер сборки GitHub Actions → каждая новая версия ставится поверх старой.
        // +2000: в приватном репозитории сборки дошли до 0.4.x (код ~1060), здесь счёт начался заново.
        val build = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionCode = 2000 + build
        versionName = "0.5.$build"

        // Нативная часть WireGuard: телефоны (arm) + x86_64 для эмулятора в тестах
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }

    // Постоянный ключ подписи берётся из секретов CI (RACKLY_KEYSTORE_FILE / RACKLY_KEY_PASSWORD),
    // в репозиторий он не попадает. Без ключа (форк, локальная сборка) — отладочная подпись.
    val keystore = System.getenv("RACKLY_KEYSTORE_FILE")?.let { file(it) }?.takeIf { it.exists() }
    signingConfigs {
        create("release") {
            if (keystore != null) {
                storeFile = keystore
                storePassword = System.getenv("RACKLY_KEY_PASSWORD")
                keyAlias = System.getenv("RACKLY_KEY_ALIAS") ?: "rackly"
                keyPassword = System.getenv("RACKLY_KEY_PASSWORD")
            } else {
                val dbg = signingConfigs.getByName("debug")
                storeFile = dbg.storeFile
                storePassword = dbg.storePassword
                keyAlias = dbg.keyAlias
                keyPassword = dbg.keyPassword
            }
            // Все схемы подписи — максимальная совместимость с оболочками производителей
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true // нужно библиотеке WireGuard
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    packaging {
        // OpenVPN — исполняемый файл в nativeLibraryDir: библиотеки должны распаковываться при установке
        jniLibs { useLegacyPackaging = true }
        resources {
            excludes += setOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/INDEX.LIST",
                "META-INF/*.kotlin_module",
            )
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    // SSH + полноценный BouncyCastle (ed25519, curve25519, chacha20)
    implementation("com.hierynomus:sshj:0.39.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.79")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.79") // PEM-ключи из kubeconfig

    // Kubernetes API по kubeconfig: HTTPS-клиент и разбор YAML
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.snakeyaml:snakeyaml-engine:2.8")

    // Встроенный WireGuard (официальная библиотека, без root — через VpnService)
    // WireGuard внутри приложения (native/wgnet, собирается в CI через gomobile)
    implementation(files("libs/wgnet.aar"))
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.3")

    // QR: генерация (ZXing) и сканер из Google Play services (без разрешения на камеру)
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
}
