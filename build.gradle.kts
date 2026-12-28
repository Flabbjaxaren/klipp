plugins {
    id("com.android.application") version "9.2.1" apply false
    id("com.android.library") version "9.2.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    id("io.github.takahirom.roborazzi") version "1.76.0" apply false
    id("org.jetbrains.kotlinx.kover") version "0.9.11" apply false
}

val detektCli = configurations.create("detektCli") {
    isCanBeConsumed = false
    attributes { attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL)) }
}
dependencies { detektCli("io.gitlab.arturbosch.detekt:detekt-cli:1.23.8") }

fun detektTask(name: String, about: String, vararg more: String) = tasks.register<JavaExec>(name) {
    group = "verification"
    description = about
    classpath = detektCli
    mainClass = "io.gitlab.arturbosch.detekt.cli.Main"
    args("--input", "app/src/main/java", "--config", "tools/detekt/detekt.yml", "--baseline", "tools/detekt/baseline.xml", *more)
}
detektTask("detekt", "Kotlin functions and classes that are too large or complex, beside those in tools/detekt/baseline.xml.")
detektTask("detektBaseline", "Writes today's detekt findings to tools/detekt/baseline.xml.", "--create-baseline")
