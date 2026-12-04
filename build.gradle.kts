import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import org.gradle.api.tasks.testing.logging.TestExceptionFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.shadow)
    alias(libs.plugins.vaadin)
    alias(libs.plugins.ktlint)
    application
}

ktlint {
    version.set(libs.versions.ktlint.get())
    filter {
        exclude { element ->
            element.file.invariantSeparatorsPath.contains("/build/generated/")
        }
    }
}

defaultTasks("clean", "build")

repositories {
    mavenCentral()
    maven("https://repo.styx.moe/releases")
    maven("https://repo.styx.moe/snapshots")
    maven("https://jitpack.io")
    maven("https://maven.vaadin.com/vaadin-addons")
}

tasks.withType<Test> {
    useJUnitPlatform()
    testLogging {
        exceptionFormat = TestExceptionFormat.FULL
    }
}

dependencies {
    // Kotlin Stuff
    implementation(kotlin("stdlib-jdk8"))
    implementation(kotlin("reflect"))

    // Vaadin Stuff
    implementation(libs.vaadin.core)
    if (!vaadin.effective.productionMode.get()) {
        implementation(libs.vaadin.dev)
    }
    implementation(libs.vaadin.boot)
    implementation(libs.karibu.dsl)
    implementation(libs.lineawesome)

    // Misc
    implementation(libs.postgres)
    implementation(libs.slf4j.simple)
    implementation(libs.jsoup)
    implementation(libs.semver)

    // Custom
    implementation(libs.styx.common)
    implementation(libs.styx.db)
    implementation(libs.styx.downloader)
    implementation(libs.styx.mal)
    implementation(libs.anilistkmp)
    implementation(libs.anitomy)

    // Image Processing
    implementation(libs.scrimage.core)
    implementation(libs.scrimage.webp)
    implementation(libs.scrimage.extra)

    // test support
    testImplementation(libs.karibu.testing)
    testImplementation(libs.dynatest)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    jvmToolchain(21)
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

application {
    mainClass = "moe.styx.web.MainKt"
}

tasks.named<Jar>("jar") {
    doFirst {
        manifest {
            attributes(
                "Main-Class" to application.mainClass.get(),
                "Class-Path" to configurations.runtimeClasspath.get().joinToString(" ") { it.name }
            )
        }
    }
    duplicatesStrategy = DuplicatesStrategy.INHERIT
}

tasks.withType<ShadowJar> {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    mergeServiceFiles()
    filesMatching(listOf("META-INF/services/**", "META-INF/*.kotlin_module")) {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
}

tasks.register("shadow-ci") {
    dependsOn("shadowJar")
    doLast {
        val buildDir = File(projectDir, "build")
        buildDir.walk().find { it.extension == "jar" && it.name.contains("-all") }?.copyTo(File(projectDir, "app.jar"), overwrite = true)
    }
}
