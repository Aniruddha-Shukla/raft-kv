// Build for RaftKV. One module: the Raft core, the simulator, the checkers and the real
// TCP runtime all live in src/main/java/raftkv, separated by package (see CLAUDE.md).

plugins {
    java
    id("com.diffplug.spotless") version "8.12.0"
}

group = "raftkv"
version = "0.1.0"

java {
    // The newest Java LTS installed on the author's machine (ADR 0001).
    toolchain { languageVersion = JavaLanguageVersion.of(25) }
}

repositories { mavenCentral() }

dependencies {
    implementation("tools.jackson.core:jackson-databind:3.3.1")

    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.assertj:assertj-core:3.27.7")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.5.1")
}

tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.addAll(listOf("-Xlint:unchecked", "-Xlint:deprecation"))
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "2g"
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

spotless {
    java {
        target("src/**/*.java")
        googleJavaFormat("2.0.0")
    }
}

// Chaos runs (Phase 6): ./gradlew simulate -Pseeds=N, or -Pseed=S -Ptrace to replay one seed.
// Optional: -Pfirst=K, -Pthreads=T, -Pmutation=NAME, -Pout=FILE. See raftkv.chaos.ChaosMain.
tasks.register<JavaExec>("simulate") {
    group = "verification"
    description = "Runs randomized chaos seeds and checks invariants and linearizability."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "raftkv.chaos.ChaosMain"
    javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) }
    maxHeapSize = "4g"
    val names = listOf("seeds", "seed", "first", "threads", "trace", "mutation", "out")
    args(names.filter { project.hasProperty(it) }.map {
        val value = project.property(it).toString()
        if (value.isEmpty()) "--$it" else "--$it=$value"
    })
}
