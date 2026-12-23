// Stand-alone build (no Android SDK needed): `./gradlew -p core test`
pluginManagement { repositories { gradlePluginPortal(); mavenCentral() } }
dependencyResolutionManagement { repositories { mavenCentral() } }
rootProject.name = "core"
