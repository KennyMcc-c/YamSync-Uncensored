import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    alias(libs.plugins.composeCompiler)
}

// Версия приложения: тег релиза из CI (APP_VERSION, вида v1.2.3) либо appVersion из gradle.properties
val appVersion: String = providers.environmentVariable("APP_VERSION").orNull
    ?.removePrefix("v")?.takeIf { Regex("""\d+(\.\d+){1,2}""").matches(it) }
    ?: providers.gradleProperty("appVersion").get()

// Локальная подпись Android сохраняется, но ключи и пароли не попадают в Git.
// Значения читаются из исключённого local.properties либо одноимённых переменных окружения.
val androidLocalProperties = Properties().apply {
    val propertiesFile = rootProject.file("local.properties")
    if (propertiesFile.isFile) propertiesFile.inputStream().use { load(it) }
}
fun androidSigningValue(name: String): String? =
    providers.environmentVariable(name).orNull?.takeIf { it.isNotEmpty() }
        ?: androidLocalProperties.getProperty(name)?.takeIf { it.isNotEmpty() }

val fckStoreFile = rootProject.file(
    androidSigningValue("YAMSYNC_STORE_FILE") ?: "androidApp/keystore/yamsync-fck.jks"
)
val fckStorePassword = androidSigningValue("YAMSYNC_STORE_PASSWORD")
val fckKeyAlias = androidSigningValue("YAMSYNC_KEY_ALIAS") ?: "yamsyncfck"
val fckKeyPassword = androidSigningValue("YAMSYNC_KEY_PASSWORD")
val fckSigningEnabled = fckStoreFile.isFile &&
    !fckStorePassword.isNullOrEmpty() && !fckKeyPassword.isNullOrEmpty()

android {
    namespace = "io.github.audiz.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.audiz.yandexdownloader"
        minSdk = 26
        if (providers.gradleProperty("yamsyncArm64Only").orNull == "true") {
            ndk.abiFilters += "arm64-v8a"
        }
        targetSdk = 34
        versionCode = 40
        versionName = appVersion
    }

    // При наличии локального ключа обе сборки подписываются прежним сертификатом.
    // В чистом GitHub-репозитории без ключа Debug использует стандартный debug-ключ,
    // а Release остаётся неподписанным вместо ошибки настройки проекта.
    signingConfigs {
        if (fckSigningEnabled) {
            create("fck") {
                storeFile = fckStoreFile
                storePassword = fckStorePassword
                keyAlias = fckKeyAlias
                keyPassword = fckKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            if (fckSigningEnabled) signingConfig = signingConfigs.getByName("fck")
        }
        release {
            isMinifyEnabled = false
            if (fckSigningEnabled) signingConfig = signingConfigs.getByName("fck")
        }
    }

    applicationVariants.all {
        val variant = this
        outputs.all {
            val output = this as? com.android.build.gradle.internal.api.BaseVariantOutputImpl
            val baseName = "yamsync"
            output?.outputFileName = if (variant.buildType.name == "release") {
                "$baseName-$appVersion.apk"
            } else {
                "$baseName-$appVersion-debug.apk"
            }
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "META-INF/AL2.0"
            excludes += "META-INF/LGPL2.1"
        }
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

dependencies {
    implementation(project(":shared")) {
        exclude(group = "net.java.dev.jna", module = "jna")
    }
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("net.java.dev.jna:jna:5.16.0@aar")
}
