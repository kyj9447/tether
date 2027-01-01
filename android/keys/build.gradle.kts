// SSH 키 관리의 전부: 만들기, 가져오기, 보관, 삭제, 공개키 등록과 공유, 그리고 그 화면.
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.tether.keys"
    compileSdk = 36
    defaultConfig { minSdk = 28 }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlin { compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
        optIn.addAll("androidx.compose.material3.ExperimentalMaterial3Api", "androidx.compose.foundation.ExperimentalFoundationApi")
    } }
    // 안드로이드가 필요 없는 부분. JVM 모듈(:ssh, :core)의 시험도 같은 소스를 쓴다.
    sourceSets["main"].kotlin.srcDir("src/logic/kotlin")
}

dependencies {
    api(project(":ssh"))
    implementation(project(":design"))
    implementation(libs.jsch)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    testImplementation(libs.junit)
    testImplementation(libs.bcprov)
}
