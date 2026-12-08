plugins {
    id("com.android.application")
}

android {
    namespace = "com.ksyoon.jarvis"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.ksyoon.jarvis"
        // 귀속 마이크(AttributionSource)가 Android 12 부터라 그 아래는 시험할 것이 없다.
        minSdk = 31
        targetSdk = 36
        versionCode = 2
        versionName = "0.2"
        ndk {
            // 기본은 폰(arm64-v8a)과 에뮬레이터(x86_64)를 묶고, -Pabi=arm64 로 폰 전용 슬림 빌드도 지원한다.
            val abiProp = providers.gradleProperty("abi").orNull
            abiFilters += if (abiProp == "arm64") listOf("arm64-v8a") else listOf("arm64-v8a", "x86_64")
        }
    }

    packaging {
        jniLibs {
            // ONNX Runtime 네이티브(.so)를 APK 안에 압축 저장해 설치 파일 용량을 절반 이하로 줄인다.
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
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
    testImplementation("junit:junit:4.13.2")
    // android.jar 의 org.json 은 JVM 테스트에서 빈 껍데기다. 진짜 구현으로 스냅샷 해석을 시험한다.
    testImplementation("org.json:json:20240303")
    // JVM 단위 테스트에서 실제 openWakeWord ONNX 모델 3종을 직접 돌려 입출력 형상과 점수를 검증한다.
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.32.0")
}
