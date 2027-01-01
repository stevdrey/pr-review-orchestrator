import org.springframework.boot.gradle.plugin.SpringBootPlugin

buildscript {
    configurations.classpath { resolutionStrategy.activateDependencyLocking() }
}

plugins {
    java
    id("org.springframework.boot") version "4.1.2"
}

group = "io.github.stevdrey"
version = "0.1.0-SNAPSHOT"

java {
    toolchain { languageVersion = JavaLanguageVersion.of(27) }
}

object JavaRuntimePolicy {
    val minimum = Runtime.Version.parse("27.0.1.1+4")

    fun accepts(version: Runtime.Version) = version.feature() == 27 && version.pre().isEmpty &&
        version.compareToIgnoreOptional(minimum) >= 0
}

// Runtime.version() runs in the build JVM. Check the wrapper launcher separately before starting Gradle.
val verifyJavaRuntime = tasks.register("verifyJavaRuntime") {
    group = "verification"
    description = "Check the Gradle build JVM and toolchains. Verify the wrapper launcher separately."
    val toolchains = tasks.withType<JavaCompile>().associate { it.name to it.javaCompiler.get().metadata } +
        tasks.withType<Test>().associate { it.name to it.javaLauncher.get().metadata } +
        tasks.withType<JavaExec>().associate { it.name to it.javaLauncher.get().metadata }
    doLast {
        val version = Runtime.version()
        logger.lifecycle("Gradle build JVM: ${System.getProperty("java.vendor")} $version (${System.getProperty("os.arch")})")
        logger.lifecycle("Verify the wrapper launcher separately with gradlew --version (Launcher JVM).")
        check(JavaRuntimePolicy.accepts(version)) {
            "CVE-2026-114938 requires a stable Java 27 JDK >= ${JavaRuntimePolicy.minimum}. Check JAVA_HOME and org.gradle.java.home."
        }
        val home = File(System.getProperty("java.home")).canonicalFile
        toolchains.forEach { (task, jdk) ->
            logger.lifecycle("$task JDK: ${jdk.vendor} ${jdk.javaRuntimeVersion}")
            check(jdk.installationPath.asFile.canonicalFile == home && jdk.javaRuntimeVersion == version.toString()) {
                "$task must use the verified Gradle JDK. Check your Gradle Java installations."
            }
        }
    }
}

tasks.withType<JavaCompile>().configureEach { dependsOn(verifyJavaRuntime) }
tasks.withType<JavaExec>().configureEach { dependsOn(verifyJavaRuntime) }

// JavaRuntimeTest exercises the application guard against these same boundaries.
val checkJavaRuntimePolicy = tasks.register("checkJavaRuntimePolicy") {
    group = "verification"
    val cases = layout.projectDirectory.file("src/test/resources/java-runtime.csv")
    inputs.file(cases)
    doLast {
        cases.asFile.forEachLine { line ->
            val (version, expected) = line.split(',')
            check(JavaRuntimePolicy.accepts(Runtime.Version.parse(version)) == expected.toBooleanStrict()) {
                "Unexpected Gradle runtime policy result for $version"
            }
        }
    }
}

repositories { mavenCentral() }

dependencyLocking { lockAllConfigurations() }

dependencies {
    val bom = platform(SpringBootPlugin.BOM_COORDINATES)
    implementation(bom)
    annotationProcessor(bom)
    developmentOnly(bom)
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// compose.yaml is the single source for the PostgreSQL image used by local development and tests.
val composeFile = layout.projectDirectory.file("compose.yaml")
val postgresImage = providers.fileContents(composeFile).asText.map { compose ->
    Regex("""(?m)^\s*image:\s*(postgres\S*@sha256:[0-9a-f]{64})\s*$""").find(compose)?.groupValues?.get(1)
        ?: throw GradleException("compose.yaml must pin the postgres image by digest")
}
val decisionsSpikeCapture = layout.projectDirectory.file("docs/spikes/evidence/issue-29-decisions-2026-11-29.json")
val reviewObservabilityDashboard = layout.projectDirectory.file("docs/development/review-observability-dashboard.sql")

tasks.withType<Test> {
    dependsOn(verifyJavaRuntime, checkJavaRuntimePolicy)
    useJUnitPlatform()
    inputs.file(layout.projectDirectory.file("ops/ci-repair/verify_ci_fix.py"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(layout.projectDirectory.file("docs/development/ci-repair-handoff.sql"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(layout.projectDirectory.file("docs/development/recover-preparing-publication.sql"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(layout.projectDirectory.file("docs/development/recover-rejected-advance.sql"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(layout.projectDirectory.file("docs/operations/recovery-check.sql"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(composeFile)
    inputs.file(decisionsSpikeCapture).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(reviewObservabilityDashboard).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("test.postgres.image", postgresImage.get())
}

tasks.register<JavaExec>("decisionsRoutingSpike") {
    group = "verification"
    description = "Evaluate advisory review routing on synthetic fixtures without provider calls."
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "io.github.stevdrey.prrevieworchestrator.spikes.DecisionsRoutingSpike"
    javaLauncher = javaToolchains.launcherFor(java.toolchain)
}

tasks.withType<AbstractArchiveTask> {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
