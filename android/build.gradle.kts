// Top-level build file. Versions are pinned here so the whole project stays on
// Gradle 8.9 + AGP 8.7.3 + Kotlin 2.1.21 (Compose compiler plugin ships with Kotlin 2.x).
// Kotlin 2.1 (not 2.0) is required: ML Kit genai-prompt (Gemini Nano) is compiled with Kotlin 2.2
// metadata, which only a 2.1+ compiler can read.
plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.1.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.21" apply false
}
