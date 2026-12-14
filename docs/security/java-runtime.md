# Java 27 runtime security

[Issue #71](https://github.com/stevdrey/pr-review-orchestrator/issues/71) covers CVE-2026-114938 (Java4Shell). Use a stable **Java 27** JDK at **27.0.1.1+4 or later** on every architecture. [Azul](https://support.azul.com/hc/en-us/articles/55793255806100-Java4Shell-for-Zulu-and-Zing-CVE-2026-114938) lists Zulu CA 27.30.201 and [Eclipse Adoptium](https://adoptium.net/news/2026/11/temurin-november-2026-cspu-java4shell) lists Temurin 27.0.1.1+4 as fixed. For other distributions confirm the vendor's advisory and the full runtime version. The numeric check alone cannot establish patch provenance.

## Before building or starting a service

1. Install a vendor-confirmed fixed JDK. Point `JAVA_HOME`, the IDE's Gradle JVM and the service launcher at it. Put `$JAVA_HOME/bin` first on `PATH`.
2. Inspect both launchers before running the wrapper. On Windows use `%JAVA_HOME%\bin\java.exe` and `gradlew.bat`.

   ```sh
   java --version
   "$JAVA_HOME/bin/java" -XshowSettings:properties -version 2>&1 |
     grep -E 'java\.vendor =|java\.runtime\.version =|os\.arch ='
   ```

3. From the repository root run `./gradlew --version` to check the launcher and daemon selection, then `./gradlew verifyJavaRuntime`. The verification task reports the running Gradle JVM and requires the compiler, test and Java execution tasks (including `bootRun`) to use the same installation and full build. It runs before compilation, testing and execution even when task outputs are cached. If it fails, check `org.gradle.java.home`, IDE settings and `./gradlew javaToolchains`. Restart stale daemons after switching JDKs.
4. Run `./gradlew clean build` with Docker available. For direct JAR launches use the verified executable. The service and operator entry point checks the runtime before dispatch. Restart any existing process after upgrading and verify its vendor, full build and architecture again.

CI pins the Zulu version in [Java CI](../../.github/workflows/ci.yml), checks the provisioned JVM before starting Gradle and runs a fresh Gradle process on that JDK. When updating the pin, check the vendor release and the logged task versions. Keep a verified patched JDK during application rollback.

## Inventory on 2026-12-14

| Scope | Observation |
| --- | --- |
| Local development and sandbox tests on Linux x86_64 | Eclipse Temurin 27.0.1.1+4 selected for the wrapper, Gradle, compiler and test JVM. An inactive SDKMAN installation of Azul Zulu 27+35 was also detected. It failed the Gradle and packaged launch checks. |
| Local service and sandbox | No running orchestrator JVM, matching systemd service or application container found. Compose defines PostgreSQL only. The sandbox profile is configuration for the same application. |
| Staging and production | No service deployment manifest or deployment workflow in the repository. GitHub listed no environments, deployments or releases. No deployed JVM was identified to upgrade in these sources. |

External hosts managed outside these sources remain unverified. Before enabling a sandbox or deployment, record its actual JVM vendor, runtime version, architecture and verification date. Replace older runtimes and recheck after restart.
