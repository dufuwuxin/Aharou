buildscript {
    repositories {
        maven { url = uri("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/") }
        google()
        mavenCentral()
    }
    dependencies {
        classpath("com.android.tools:r8:9.6.1")
        // App constraints do not cover AGP's buildscript dependencies.
        constraints {
            add("classpath", "org.bouncycastle:bcprov-jdk18on:1.87")
            add("classpath", "org.bouncycastle:bcpkix-jdk18on:1.87")
            add("classpath", "org.bouncycastle:bcutil-jdk18on:1.87")
            add("classpath", "com.google.guava:guava:33.7.2-jre")
            add("classpath", "org.bitbucket.b_c:jose4j:0.9.6")
            add("classpath", "org.jdom:jdom2:2.0.6.1")
            add("classpath", "org.apache.commons:commons-lang3:3.18.0")
        }
    }
}

plugins {
    id("com.android.application") version "9.5.3" apply false
    id("com.android.test") version "9.5.3" apply false
    id("com.android.kotlin.multiplatform.library") version "9.5.3" apply false
    id("androidx.baselineprofile") version "1.5.0" apply false
    kotlin("plugin.compose") version "2.5.0" apply false
    kotlin("multiplatform") version "2.5.0" apply false
    kotlin("jvm") version "2.5.0" apply false
    kotlin("plugin.serialization") version "2.5.0" apply false
    id("com.google.dagger.hilt.android") version "2.61" apply false
    id("com.google.devtools.ksp") version "2.3.15" apply false
}
