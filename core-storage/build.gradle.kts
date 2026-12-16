import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    // KMP 与 KSP 的版本都来自根 classpath，不在模块里重复声明
    kotlin("multiplatform")
    id("com.android.kotlin.multiplatform.library")
    id("com.google.devtools.ksp")
    id("androidx.room") version "2.8.5"
}

// 数据库定义已搬到本模块，schema 也要跟着导出，否则迁移对账失去参照
room {
    schemaDirectory("$projectDir/schemas")
}

kotlin {
    android {
        namespace = "com.aharou.core.storage"
        compileSdk = 36
        minSdk = 26
        withJava()
        buildToolsVersion = "36.0.0"
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
            // D8's generated lambda name collides with Room's AgentMessageDao_Impl$1 adapter.
            freeCompilerArgs.add("-Xlambdas=class")
        }
    }
    jvm()

    sourceSets {
        commonMain.dependencies {
            api(project(":core-agent"))
            api("androidx.room:room-runtime:2.8.5")
            implementation("androidx.sqlite:sqlite-bundled:2.5.0")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
        }
    }
}

dependencies {
    add("kspAndroid", "androidx.room:room-compiler:2.8.5")
    add("kspJvm", "androidx.room:room-compiler:2.8.5")
    constraints {
        add("kspAndroid", "com.google.guava:guava:33.7.2-jre")
        add("kspJvm", "com.google.guava:guava:33.7.2-jre")
    }
}
