import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.mogee.phoneagent"
    compileSdk = 36

    defaultConfig {
        applicationId = "org.mogee.phoneagent"
        minSdk = 26          // 안드로이드 8 지원. 30 미만은 스크린샷=화면 녹화 권한, 엔터=대체 동작
        targetSdk = 36
        versionCode = 26
        versionName = "0.6.3"
    }

    // 정식 서명 키는 저장소 밖(~/.phone-agent/keys)에 둔다. 없으면 release 는 서명 없이 빌드됨
    val signingFile = File(System.getProperty("user.home"), ".phone-agent/keys/signing.properties")
    val signingProps = Properties().apply { if (signingFile.exists()) signingFile.inputStream().use { load(it) } }
    signingConfigs {
        if (signingFile.exists()) create("release") {
            storeFile = File(signingProps.getProperty("storeFile"))
            storePassword = signingProps.getProperty("storePassword")
            keyAlias = signingProps.getProperty("keyAlias")
            keyPassword = signingProps.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (signingFile.exists()) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true   // NewPipe Extractor 가 쓰는 새 자바 API(안드로이드 8 용)
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // 웹소켓 하나 때문에 쓰는 유일한 외부 라이브러리
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // 유튜브 검색·음원 주소 찾기(광고 없는 NewPipe 앱의 부품) — 유튜브가 바뀌어 깨지면 버전만 올린다
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.27.1")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")
    testImplementation("junit:junit:4.13.2")
}
