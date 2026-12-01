buildscript {
    dependencies {
        // AGP 9 内置 Kotlin，不再应用 org.jetbrains.kotlin.android 插件；
        // 这里显式把内置 Kotlin 的 KGP 版本固定到最新稳定版。
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    }
}

plugins {
    id("com.android.application") version "9.5.3" apply false
}
