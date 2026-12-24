import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

/**
 * Ключи живут в android/local.properties, который в git не попадает. Все необязательны:
 *
 * - overyoutube.server и overyoutube.token — свой сервер. Нет — приложение живёт без
 *   сервера, и выбора «сервер / телефон» в нём нет;
 * - overyoutube.pc_key и overyoutube.pc — свой ПК для архива. Нет ни сервера, ни ПК —
 *   архива в приложении не видно.
 *
 * Для проверки на эмуляторе с сервером на этом же компьютере любой можно подменить:
 * `./gradlew assembleStaging -Poveryoutube.server=http://10.0.2.2:8765 -Poveryoutube.token=…`
 */
val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

/** Нет — пусто. */
fun localProp(key: String): String =
    (providers.gradleProperty(key).orNull ?: localProps.getProperty(key))?.trim().orEmpty()

val server = localProp("overyoutube.server").trimEnd('/')
val pcKey = localProp("overyoutube.pc_key")

// Сервер без токена не пустит, и лента молча осталась бы пустой.
if (server.isNotEmpty() && localProp("overyoutube.token").isEmpty()) {
    throw GradleException("Есть overyoutube.server, но нет overyoutube.token — см. android/README.md")
}

// Забыл local.properties — пусть это будет видно сразу, а не на телефоне.
if (server.isEmpty()) {
    logger.lifecycle("over_youtube: сборка без сервера" + if (pcKey.isEmpty()) " и без архива на ПК" else "")
}

/** Постоянный ключ для сборки, которую раздают: см. «Ключ подписи» в android/README.md. */
val releaseStore = localProp("overyoutube.release.storeFile")

android {
    namespace = "io.github.anatoliysolomichev.overyoutube"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.anatoliysolomichev.overyoutube"
        minSdk = 26
        targetSdk = 36
        versionCode = 13
        versionName = "0.10"

        buildConfigField("String", "SERVER_URL", "\"$server\"")
        buildConfigField("String", "API_TOKEN", "\"${localProp("overyoutube.token")}\"")
        // Без сервера: ключ домашнего ПК ([agent].lan_key) и где ПК искать
        // сначала (дальше приложение само ищет его в домашней сети).
        buildConfigField("String", "PC_KEY", "\"$pcKey\"")
        buildConfigField("String", "PC_URL", "\"${localProp("overyoutube.pc").trimEnd('/')}\"")
        // «Найти в архиве» в «Поделиться» — только если архиву есть где лежать.
        manifestPlaceholders["archive"] = server.isNotEmpty() || pcKey.isNotEmpty()
    }

    signingConfigs {
        if (releaseStore.isNotEmpty()) {
            create("release") {
                storeFile = file(releaseStore)
                storePassword = localProp("overyoutube.release.storePassword")
                keyAlias = localProp("overyoutube.release.keyAlias")
                keyPassword = localProp("overyoutube.release.keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Своя сборка, со своими ключами: ставится только на свой телефон. С отладочным
            // ключом релиз и отладочная сборка встают поверх друг друга.
            signingConfig = signingConfigs.getByName("debug")
        }
        // Для друзей: релиз без единого ключа, даже если они есть в local.properties, — ни
        // чужого сервера, ни чужого ПК в файле нет. Имя пакета своё, поэтому на телефоне
        // хозяина встаёт рядом с его сборкой, а не поверх неё.
        create("friends") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
            applicationIdSuffix = ".app"
            for (key in listOf("SERVER_URL", "API_TOKEN", "PC_KEY", "PC_URL")) {
                buildConfigField("String", key, "\"\"")
            }
            manifestPlaceholders["archive"] = false
            // Постоянный ключ: обновление встанет поверх, только если подписано им же. Нет
            // его (собирают из исходников) — отладочный.
            if (releaseStore.isNotEmpty()) signingConfig = signingConfigs.getByName("release")
        }
        // Релиз как есть — R8, сжатие ресурсов, — но с правом ходить по http на компьютер
        // с эмулятором (src/staging). Так видно, что R8 не сломал разбор ответов сервера,
        // раньше, чем это увидит телефон:
        // `./gradlew assembleStaging -Poveryoutube.server=http://10.0.2.2:8765 -Poveryoutube.token=…`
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
        // библиотеки нет — так же подтягивает её и сам NewPipe. Набор — полный
        // (…_nio): в обычном нет URLDecoder.decode(…, Charset) из Android 13, а им
        // разбираются адреса роликов — на Android 8–12 ничего бы не играло.
        isCoreLibraryDesugaringEnabled = true
    }
}

androidComponents {
    // Другу уходит файл с понятным именем: over_youtube-0.10.apk.
    onVariants(selector().withBuildType("friends")) { variant ->
        variant.outputs.forEach { out -> out.outputFileName.set(out.versionName.map { "over_youtube-$it.apk" }) }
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
