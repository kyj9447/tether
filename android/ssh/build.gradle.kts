// SSH 클라이언트. 공개키 인증, 호스트 키 고정, 명령 채널, SFTP 만 안다.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11) } }

// 시험은 키 관리의 안드로이드 없는 부분을 소스째 쓴다.
sourceSets.test { kotlin.srcDir(rootProject.file("keys/src/logic/kotlin")) }

dependencies {
    api(libs.coroutines.core)
    implementation(libs.jsch)
    implementation(libs.bcprov)
    testImplementation(libs.junit)
    testImplementation(libs.sshd.core)
    testImplementation(libs.sshd.sftp)
    testImplementation(libs.slf4j.nop)
}
