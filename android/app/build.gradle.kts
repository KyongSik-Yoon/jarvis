plugins {
    id("com.android.application")
}

android {
    namespace = "com.ksyoon.jarvis"
    compileSdk = 36
    // CI 와 배포용 APK 는 release 로 빌드한다(debuggable=false 로 adb run-as 차단). 단위 테스트도 release 로 1회 컴파일한다.
    testBuildType = "release"

    defaultConfig {
        applicationId = "com.ksyoon.jarvis"
        // 귀속 마이크(AttributionSource)가 Android 12 부터라 그 아래는 시험할 것이 없다.
        minSdk = 31
        targetSdk = 36
        // CI 빌드마다 GITHUB_RUN_NUMBER 로 버전을 올려 Obtainium·폰 덮어 설치 업데이트가 매 빌드마다 인식되게 한다.
        val ciRun = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
        val appVersion = (project.findProperty("jarvis.version") as? String)?.trim().orEmpty().ifEmpty { "0.2" }
        versionCode = if (ciRun != null) 1000 + ciRun else 2
        versionName = if (ciRun != null) "$appVersion+$ciRun" else appVersion
        ndk {
            // 기본은 폰(arm64-v8a)과 에뮬레이터(x86_64)를 묶고, -Pabi=arm64 로 폰 전용 슬림 빌드도 지원한다.
            val abiProp = providers.gradleProperty("abi").orNull
            abiFilters += if (abiProp == "arm64") listOf("arm64-v8a") else listOf("arm64-v8a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments += "-DCMAKE_BUILD_TYPE=Release"
                // NDK r25 는 기본 4 KB ELF 정렬로 링크하므로 Android 16 의 16 KB 페이지 요건을 맞추기 위해 명시한다.
                arguments += "-DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/micro_frontend/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    ndkVersion = "25.1.8937393"

    // CI Release 빌드는 저장소 밖의 고정 키스토어(JARVIS_KEYSTORE_BASE64 시크릿)로 서명해 매 빌드가 덮어 설치되게 한다.
    val jarvisKeystore = System.getenv("JARVIS_KEYSTORE_FILE")
    signingConfigs {
        if (jarvisKeystore != null) {
            create("jarvis") {
                storeFile = file(jarvisKeystore)
                storePassword = System.getenv("JARVIS_KEYSTORE_PASSWORD")
                keyAlias = "jarvis"
                keyPassword = System.getenv("JARVIS_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            if (jarvisKeystore != null) signingConfig = signingConfigs.getByName("jarvis")
        }
        release {
            isMinifyEnabled = false
            if (jarvisKeystore != null) signingConfig = signingConfigs.getByName("jarvis")
        }
    }

    packaging {
        jniLibs {
            // 네이티브(.so)를 APK 안에 압축 저장해 설치 파일 용량을 줄인다.
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }
}

dependencies {
    // microWakeWord v2 INT8 .tflite 추론(16 KB 페이지 정렬 지원).
    implementation("com.google.ai.edge.litert:litert:1.4.2")
    implementation("com.google.ai.edge.litert:litert-api:1.4.2")
    testImplementation("junit:junit:4.13.2")
    // android.jar 의 org.json 은 JVM 테스트에서 빈 껍데기다. 진짜 구현으로 스냅샷 해석을 시험한다.
    testImplementation("org.json:json:20240303")
}
