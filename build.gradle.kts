plugins {
    // AGP 9 compiles Kotlin itself (built-in Kotlin); no org.jetbrains.kotlin.android plugin.
    id("com.android.application") version "9.4.1" apply false
    // Must match the Kotlin version AGP builds with.
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.21" apply false
}
