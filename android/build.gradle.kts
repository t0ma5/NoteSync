// AGP 9 brings its own Kotlin support, so there is no Kotlin Android plugin here
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
}
