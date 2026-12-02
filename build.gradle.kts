plugins {
    // 工具链升级（路线一 C0）：对齐 Inkvol 验证过的版本组合（AGP 9.4.1 / Kotlin 2.3.21 / Gradle 9.6）
    // AGP 9 起内置 Kotlin 编译器，不再单独 apply org.jetbrains.kotlin.android（会直接报错）
    id("com.android.application") version "9.4.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.21" apply false
}
