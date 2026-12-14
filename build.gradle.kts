// Build for RaftKV. One module: the Raft core, the simulator, the checkers and the real
// TCP runtime all live in src/main/java/raftkv, separated by package (see CLAUDE.md).

plugins {
    java
    application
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
    // Latency histograms for the benchmarks (Phase 8): exact percentiles without storing samples.
    implementation("org.hdrhistogram:HdrHistogram:2.2.2")

    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.assertj:assertj-core:3.27.7")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.5.1")
}

// ./gradlew installDist puts the jars in build/install/raftkv/lib, for scripts/cluster.sh and
// the Docker image. The other programs run with: java -cp 'build/install/raftkv/lib/*' <class>.
application {
    applicationName = "raftkv"
    mainClass = "raftkv.net.NodeMain"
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

// Phase 9: the visualizer's example traces, written to visualizer/traces/ (deterministic).
tasks.register<JavaExec>("demoTraces") {
    group = "documentation"
    description = "Records the visualizer's example traces into visualizer/traces/."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "raftkv.chaos.DemoTraces"
    javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) }
}

// Phase 8 benchmarks and checks against real node processes. Each starts its own local cluster.
fun registerBench(name: String, mainClassName: String, help: String, options: List<String>) {
    tasks.register<JavaExec>(name) {
        group = "benchmark"
        description = help
        classpath = sourceSets["main"].runtimeClasspath
        mainClass = mainClassName
        javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) }
        args(options.filter { project.hasProperty(it) }.map {
            val value = project.property(it).toString()
            if (value.isEmpty()) "--$it" else "--$it=$value"
        })
    }
}
registerBench("bench", "raftkv.bench.LoadBench",
    "Throughput and latency: -Pnodes=3|5 -Pclients=N -Pseconds=S -Pout=FILE",
    listOf("nodes", "clients", "seconds", "warmup", "out", "port", "max-batch", "snapshot-every", "repeat"))
registerBench("failover", "raftkv.bench.FailoverBench",
    "Kills the leader again and again and measures how long writes stall: -Pkills=N -Pout=FILE",
    listOf("kills", "out", "port", "reconnect-max-ms"))
registerBench("clusterCheck", "raftkv.bench.ClusterCheck",
    "Phase 8 check 1 with real processes: kill one, kill two, restart, no data lost",
    listOf("out", "port"))
registerBench("resultsTables", "raftkv.bench.ResultsTables",
    "Prints the README results tables from bench/results/*.json (-Pwrite rewrites README.md)",
    listOf("write"))
