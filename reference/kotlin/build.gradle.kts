import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins { kotlin("jvm") version "2.3.21" }

// The library is this project. It depends on the Kotlin and Java standard libraries only.
allprojects {
    group = "dev.ballarch"
    version = "3.0.0-SNAPSHOT"
    apply(plugin = "org.jetbrains.kotlin.jvm")
    extensions.configure<KotlinJvmProjectExtension> { jvmToolchain(21) }
    dependencies {
        "testImplementation"(kotlin("test"))
        "testImplementation"("org.junit.jupiter:junit-jupiter:5.13.4")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }
    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        val traces = layout.buildDirectory.dir("traces")
        outputs.dir(traces)
        doFirst { delete(traces) }
    }
}

subprojects { dependencies { "implementation"(rootProject) } }

tasks.register<Exec>("judge") {
    dependsOn(":test", ":examples:test")
    commandLine("python3", "judge.py")
}
tasks.named("check") { dependsOn("judge") }
