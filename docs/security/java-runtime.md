# Java 27 runtime security

[Issue #71](https://github.com/stevdrey/pr-review-orchestrator/issues/71) covers CVE-2026-114938 (Java4Shell). Use a stable **Java 27** JDK at **27.0.1.1+4 or later** on every architecture. [Azul](https://support.azul.com/hc/en-us/articles/55793255806100-Java4Shell-for-Zulu-and-Zing-CVE-2026-114938) lists Zulu CA 27.30.201 and [Eclipse Adoptium](https://adoptium.net/news/2026/11/temurin-november-2026-cspu-java4shell) lists Temurin 27.0.1.1+4 as fixed. For other distributions confirm the vendor's advisory and the full runtime version. The numeric check alone cannot establish patch provenance.

[Azul's exposure assessment](https://support.azul.com/hc/en-us/articles/55793255806100-Java4Shell-for-Zulu-and-Zing-CVE-2026-114938) identifies the AVX-512 Base64 optimization on x86-64 CPUs. ARM64 is unaffected by this specific defect. The project applies the same patch requirement on all CPUs so that moving a build or service between machines never depends on CPU features. The inventory below does not establish exploitability.

## Before building or starting a service

**Verify the launcher before invoking the wrapper.** The wrapper starts on the JVM selected by `JAVA_HOME` or, if unset, `PATH`. The build can run in a different JVM selected by `org.gradle.java.home`. An old launcher with a patched daemon can pass `verifyJavaRuntime`. That combination is unsupported even when the task succeeds.

1. Install a vendor-confirmed fixed JDK. Point `JAVA_HOME`, the IDE's Gradle JVM and the service launcher at it. Put `$JAVA_HOME/bin` first on `PATH`.
2. Check both executables below. Stop if either reports an unverified vendor, an older build, a prerelease or a different Java feature version.

   ```sh
   java --version
   "$JAVA_HOME/bin/java" -XshowSettings:properties -version 2>&1 |
     grep -E 'java\.vendor =|java\.runtime\.version =|os\.arch ='
   ```

3. Run `./gradlew --version` from the repository root. Confirm the full **Launcher JVM** version and the **Daemon JVM** location. Then run `./gradlew verifyJavaRuntime`. The automatic gate checks the build JVM and requires the compiler, test and Java execution tasks (including `bootRun`) to use its installation and full build. It runs before compilation, testing and execution even when task outputs are cached. If it fails, check `org.gradle.java.home`, IDE settings and `./gradlew javaToolchains`. Restart stale daemons after switching JDKs.
4. Run `./gradlew clean build` with Docker available. For direct JAR launches use the verified executable. The service and operator entry point checks the runtime before dispatch. Restart any existing process after upgrading and verify its vendor, full build and architecture again.

On Windows, use `java --version` and `"%JAVA_HOME%\bin\java.exe" --version` in Command Prompt before `gradlew.bat --version` and `gradlew.bat verifyJavaRuntime`. In an IDE, inspect the selected Gradle client JDK and the project and run configuration JDKs directly. Verify each executable, restart the IDE and run `verifyJavaRuntime` from its Gradle panel. A terminal check only covers the terminal's configuration.

CI pins the Zulu version in [Java CI](../../.github/workflows/ci.yml), checks the provisioned JVM before starting Gradle and runs a fresh Gradle process on that JDK. When updating the pin, check the vendor release and the logged task versions. Keep a verified patched JDK during application rollback.

## Regression checks

`./gradlew test --tests '*JavaRuntimeTest' bootJar` runs both the Gradle and application predicates against [shared version boundaries](../../src/test/resources/java-runtime.csv). Run `python3 -B -m unittest discover -s ops/ci -v` after building the JAR. The packaged usage check expects exit 2 on the patched JDK.

Only on an isolated test host with an existing old Java 27 fixture, set `TEST_UNPATCHED_JAVA_HOME` for the Python command alone. It launches the JAR with no inherited environment in a temporary directory and checks exit 1, empty stdout and one `UNSUPPORTED_JAVA_RUNTIME` stderr line for the service and all three commands. CI leaves this negative control disabled. Never select the old fixture for normal use through SDKMAN, `JAVA_HOME`, `PATH`, IDE settings or Gradle toolchains. Remove unused old JDKs through the host owner's maintenance process.

## Inventory on 2026-12-14

| Scope | Observation |
| --- | --- |
| Local development and sandbox tests on Linux x86_64 | Eclipse Temurin 27.0.1.1+4 selected for the wrapper, Gradle, compiler and test JVM. SDKMAN also exposed Azul Zulu 27+35. It was used only for negative controls and rejected as a build JVM, test toolchain and packaged runtime. |
| Local service and sandbox | No running orchestrator JVM, matching systemd service or application container found. Compose defines PostgreSQL only. The sandbox profile is configuration for the same application. |
| Staging and production | No service deployment manifest or deployment workflow in the repository. GitHub listed no environments, deployments or releases. No deployed JVM was identified to upgrade in these sources. |

External hosts managed outside these sources remain unverified. Before enabling a sandbox or deployment, record its actual JVM vendor, runtime version, architecture and verification date. Replace older runtimes and recheck after restart.
