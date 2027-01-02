plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

fun prop(name: String, default: String = "") = (findProperty(name) as String?) ?: default

android {
    namespace = "dev.tether.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.tether.app"
        minSdk = 28
        targetSdk = 36
        versionCode = 11
        versionName = "0.2.6"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "RELEASE_BASE_URL", "\"${prop("tether.releaseBaseUrl")}\"")
        buildConfigField("String", "SERVER_VERSION", "\"${prop("tether.serverVersion")}\"")
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlin { compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
        optIn.addAll("androidx.compose.material3.ExperimentalMaterial3Api", "androidx.compose.foundation.ExperimentalFoundationApi",
            "androidx.compose.foundation.layout.ExperimentalLayoutApi", "kotlinx.coroutines.ExperimentalCoroutinesApi")
    } }
    buildTypes {
        // 배포판을 쓰는 휴대폰에서 시험할 때 -Ptether.idSuffix=.test 로 따로 설치한다
        configureEach { prop("tether.idSuffix").ifEmpty { null }?.let { applicationIdSuffix = it } }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // 배포용 서명 키는 저장소에 두지 않는다. 서명 없는 APK 가 나온다.
        }
    }
    packaging { resources { excludes += setOf("META-INF/versions/**", "META-INF/OSGI-INF/**", "META-INF/DEPENDENCIES", "org/bouncycastle/**/*.properties", "META-INF/*.kotlin_module") } }
    testOptions { unitTests { isIncludeAndroidResources = true
        all { it.systemProperty("robolectric.pixelCopyRenderMode", "hardware"); it.maxHeapSize = "3g"; it.maxParallelForks = 3 } } }
    lint { abortOnError = true; checkReleaseBuilds = true; disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi") }
}

/** 설치 스크립트와 서명 공개키는 서버 쪽 원본을 그대로 자산으로 복사한다. */
abstract class InstallerAssets : DefaultTask() {
    @get:InputFile abstract val script: RegularFileProperty
    @get:InputFile abstract val publicKey: RegularFileProperty
    /** 비어 있지 않으면 디버그 APK 에 배포 묶음을 넣는다. */
    @get:InputFiles abstract val bundle: ConfigurableFileCollection
    @get:OutputDirectory abstract val out: DirectoryProperty
    @TaskAction fun copy() {
        val dir = out.get().asFile
        dir.deleteRecursively()
        val installer = dir.resolve("installer").apply { mkdirs() }
        script.get().asFile.copyTo(installer.resolve("bootstrap.sh"))
        publicKey.get().asFile.copyTo(installer.resolve("signing.pub"))
        bundle.files.filter { it.isFile }.forEach { it.copyTo(dir.resolve("bundle").apply { mkdirs() }.resolve(it.name)) }
    }
}

val installerDir = rootProject.layout.projectDirectory.dir("../installer")
androidComponents.onVariants { v ->
    val cap = v.name.replaceFirstChar { it.uppercase() }
    val task = tasks.register<InstallerAssets>("copy${cap}InstallerAssets") {
        script.set(installerDir.file("bootstrap.sh"))
        publicKey.set(rootProject.layout.projectDirectory.file(prop("tether.signingPub", "../installer/release-signing.pub")))
        val dir = prop("tether.bundleDir")
        if (v.buildType == "debug" && dir.isNotEmpty()) bundle.from(fileTree(dir) { include("manifest.json", "manifest.json.sig", "tether-*") })
    }
    v.sources.assets?.addGeneratedSourceDirectory(task, InstallerAssets::out)
}

dependencies {
    implementation(project(":ssh"))
    implementation(project(":design"))
    implementation(project(":keys"))
    implementation(project(":core"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.process)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.coroutines.android)
    debugImplementation(libs.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.coroutines.test)

    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext)
}
