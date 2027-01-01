plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
        optIn.addAll("kotlinx.serialization.ExperimentalSerializationApi", "kotlinx.coroutines.ExperimentalCoroutinesApi")
    }
}

// 시험은 키 관리의 안드로이드 없는 부분을 소스째 쓴다.
sourceSets.test { kotlin.srcDir(rootProject.file("keys/src/logic/kotlin")) }

dependencies {
    api(project(":ssh"))
    api(libs.coroutines.core)
    api(libs.serialization.json)
    implementation(libs.bcprov)
    testImplementation(libs.jsch)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}

// 통합 시험은 실제 sshd 컨테이너가 필요하므로 별도 작업으로 분리한다.
tasks.test {
    useJUnit { excludeCategories("dev.tether.core.RealSsh") }
}
tasks.register<Test>("integrationTest") {
    description = "podman sshd 컨테이너와 실제 tether 서버를 상대로 하는 시험"
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnit { includeCategories("dev.tether.core.RealSsh") }
    outputs.upToDateWhen { false }
    // 배포 묶음 폴더(manifest.json, manifest.json.sig, tether-*). -Ptether.bundleDir 로 준다.
    systemProperty("tether.bundleDir", (project.findProperty("tether.bundleDir") as String?).orEmpty())
    systemProperty("tether.box", rootProject.file("testing/box.sh").path)
    systemProperty("tether.installer", rootProject.file("../installer").path)
    testLogging { events("passed", "failed", "skipped"); showStandardStreams = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
