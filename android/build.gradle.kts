// 版本与 ~/.gradle 里的离线缓存对齐：AGP 8.13.2 需要 Gradle 8.13+ / JDK 17，
// Kotlin 2.2.20 的 kotlin-compiler-embeddable 已在缓存中，无需联网。
plugins {
    id("com.android.application") version "8.13.2" apply false
    id("org.jetbrains.kotlin.android") version "2.2.20" apply false
}
