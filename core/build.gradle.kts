plugins {
    kotlin("jvm") version "2.2.20"
    `java-library`
}

group = "app.ytprojector"
version = "0.1"

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

tasks.test { useJUnitPlatform() }

// Serves a local or remote file to a browser without a phone: see DevServer.kt
tasks.register<JavaExec>("devServer") {
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("app.ytprojector.core.DevServerKt")
    standardInput = System.`in`
    args((findProperty("media") as String? ?: "").split(",").filter { it.isNotEmpty() })
}
