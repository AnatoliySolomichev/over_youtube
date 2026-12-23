import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

/**
 * Адрес сервера и токен приложения живут в android/local.properties, который в git не
 * попадает: overyoutube.server и overyoutube.token. Без них сборка падает сразу — лучше,
 * чем телефон потом молча показывает пустую ленту.
 *
 * Для проверки на эмуляторе с сервером на этом же компьютере оба можно подменить:
 * `./gradlew installDebug -Poveryoutube.server=http://10.0.2.2:8765 -Poveryoutube.token=…`
 */
val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

fun localProp(key: String): String =
    (providers.gradleProperty(key).orNull ?: localProps.getProperty(key))?.trim().orEmpty().ifEmpty {
        throw GradleException("Нет $key в android/local.properties — см. android/README.md")
    }

/** Необязательное: нет — пусто. */
fun optionalProp(key: String): String =
    (providers.gradleProperty(key).orNull ?: localProps.getProperty(key))?.trim().orEmpty()

android {
    namespace = "io.github.anatoliysolomichev.overyoutube"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.anatoliysolomichev.overyoutube"
        minSdk = 26
        targetSdk = 36
        versionCode = 11
        versionName = "0.9.2"

        buildConfigField("String", "SERVER_URL", "\"${localProp("overyoutube.server").trimEnd('/')}\"")
        buildConfigField("String", "API_TOKEN", "\"${localProp("overyoutube.token")}\"")
        // Без сервера: ключ домашнего ПК ([agent].lan_key) и где ПК искать
        // сначала (дальше приложение само ищет его в домашней сети).
        buildConfigField("String", "PC_KEY", "\"${optionalProp("overyoutube.pc_key")}\"")
        buildConfigField("String", "PC_URL", "\"${optionalProp("overyoutube.pc").trimEnd('/')}\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Своего ключа пока нет, приложение ставится только на свой телефон. С отладочным
            // ключом релиз и отладочная сборка встают поверх друг друга.
            signingConfig = signingConfigs.getByName("debug")
        }
        // Релиз как есть — R8, сжатие ресурсов, — но с правом ходить по http на компьютер
        // с эмулятором (src/staging). Так видно, что R8 не сломал разбор ответов сервера,
        // раньше, чем это увидит телефон:
        // `./gradlew installStaging -Poveryoutube.server=http://10.0.2.2:8765 -Poveryoutube.token=…`
        create("staging") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // NewPipeExtractor написан под Java 17; на старых Android части её
        // библиотеки нет — так же подтягивает её и сам NewPipe.
        isCoreLibraryDesugaringEnabled = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        optIn.add("androidx.compose.material3.ExperimentalMaterial3Api")
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.okhttp)
    implementation(libs.retrofit)
    implementation(libs.retrofit.kotlinx.serialization)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    // Обложки роликов.
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    // Данные YouTube: потоки, похожие ролики — как в NewPipe.
    implementation(libs.newpipe.extractor)
    // Плеер: ExoPlayer, DASH из потоков YouTube, игра в фоне и управление из
    // шторки и с экрана блокировки.
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.dash)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.ui)
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    // «Посмотреть когда-нибудь»: скачивание на телефон в фоне, только по Wi-Fi.
    implementation(libs.androidx.work.runtime.ktx)

    testImplementation(libs.junit)
}
