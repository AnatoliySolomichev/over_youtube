plugins {
    alias(libs.plugins.android.application) apply false
    // Kotlin в AGP 9 встроен, модулю сам плагин не нужен. Строка лишь задаёт его версию:
    // иначе AGP взял бы свою, и с ней разошёлся бы плагин Compose с той же версией.
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
