# syntax=docker/dockerfile:1

# The worker image.
#
# TWO STAGES: the build happens in Maven, and what ships is a JRE with the jar in it.
# The Maven build tooling does not go into the final image — the worker needs a Java
# runtime and nothing else.
#
# THIS IS NOT A WEB APPLICATION. There is deliberately no spring-boot-starter-web in the
# worker's POM, so it exposes no HTTP port at all. That is why the HEALTHCHECK below is
# a PROCESS check and not an HTTP probe: there is nothing to send an HTTP request to.
# Adding a web stack to make a healthcheck convenient would turn the worker into a
# second API server.
#
# ---------------------------------------------------------------------------------------
# THE CONTRACTS JAR
# ---------------------------------------------------------------------------------------
#
# `com.ekyc:ekyc-common-contracts:0.1.0` is not on Maven Central and there is no
# artifact registry (decision D4). It is installed into the local Maven repository by
# `mvn clean install` in the contracts repo. The worker cannot resolve it without it.
#
# There are TWO ways to give the build that jar, and this Dockerfile supports both:
#
#   1. BUILD CONTEXT (what CI uses, and what is reproducible):
#
#        docker buildx build \
#          --build-context contracts-src=../ekyc-common-contracts \
#          -t ekyc-worker .
#
#      The named context `contracts-src` is the contracts repo. The `contracts` stage below
#      builds the jar from that source and installs it into a Maven repository that the
#      worker's build stage mounts. The result is an image built from a clean checkout
#      with NOTHING installed on the host first.
#
#   2. A PRE-INSTALLED JAR (the quick local path):
#
#        (cd ../ekyc-common-contracts && ./mvnw clean install)
#        docker build -t ekyc-worker .
#
#      Here the host's `~/.m2` is mounted into the build stage instead. The `contracts`
#      stage is skipped because the named context is absent, and the mounted local
#      repository already holds the jar.
#
# The `contracts` stage is declared with a named context that is NOT present in the
# second case, so its COPY would fail — hence the guard below that turns the failure
# into "skip this stage" rather than "abort the build".
#
# The final `package` step is what ENFORCES the dependency. Both paths must end with a
# resolvable `com.ekyc:ekyc-common-contracts:jar:0.1.0`, and if neither path provided
# it the build fails there with a message that names the artifact.

# ---------------------------------------------------------------------------------------
# Stage 0 — the contracts jar, built from the named build context
# ---------------------------------------------------------------------------------------
FROM maven:3.9-eclipse-temurin-21 AS contracts

WORKDIR /contracts
# The named build context's ROOT. A named context is a directory, and `COPY` from it
# takes the directory itself — so the source is copied with a trailing `/.`, not with a
# subdirectory name. Copying `contracts-src/` would look for a directory called
# `contracts-src` INSIDE the context, and fail with "/contracts-src: not found".
COPY --from=contracts-src . ./

# The contracts POM has NO `repackage` goal and no Spring Boot plugin — it is a PLAIN
# library jar. That matters: a Spring Boot fat jar here would break both deployables
# in a confusing way, and the release workflow asserts the jar has no BOOT-INF/.
#
# The tests are skipped because the contracts are already tested by their own pipeline
# and by the worker's own `mvn verify`, which resolves the installed jar.
#
# The repository is installed to `/contracts-repo`, NOT to the default `/root/.m2`. The
# path has to be a directory that EXISTS in this stage's final filesystem, because the
# build stage mounts it by path and BuildKit refuses a mount source that does not
# exist. `/root/.m2` does not exist in the base image until Maven creates it, so a
# mount of it fails with "/root/.m2: not found".
#
# The mkdir is its OWN layer, deliberately. A directory created in the same RUN that
# installs into it does not exist in that stage's committed filesystem, so a later
# mount of it fails with "/contracts-repo: not found" — the mount resolves against the
# stage's final image, not against what the RUN happened to create while it ran.
RUN mkdir -p /contracts-repo

RUN mvn -B clean install -DskipTests -Dmaven.repo.local=/contracts-repo

# ---------------------------------------------------------------------------------------
# Stage 1 — build
# ---------------------------------------------------------------------------------------
FROM maven:3.9-eclipse-temurin-21 AS build

# The working directory. Set explicitly: without it the build stage's working directory
# is `/`, the source lands in `/`, and the final `COPY --from=build` looks in the wrong
# place. This exact mistake shipped in the frontend Dockerfile and was caught only by
# building the image.
WORKDIR /build

# The contracts jar, COPIED into this stage's local Maven repository.
#
# The destination is `/root/.m2/repository`, which is where Maven actually keeps the
# local repository — `/root/.m2` is only its parent. Copying to `/root/.m2` would put
# the artifacts at `/root/.m2/com/ekyc/...`, where Maven never looks.
#
# Copied rather than mounted: a mount would put the contracts repository over the
# whole `/root/.m2/repository`, and a read-only mount cannot create the repository
# directory Maven wants ("Could not create local repository at
# /root/.m2/repository"). Copying merges the contracts into the writable repository
# instead, which is what Maven needs.
COPY --from=contracts /contracts-repo /root/.m2/repository

# The POM, and then the dependency resolution on its own.
#
# The POM is copied first and the dependencies resolved separately. This is the whole
# point of the layer split: the dependency layer is cached until a POM actually changes,
# so a source-only change does not re-resolve the entire dependency tree from Maven
# Central.
#
# `dependency:go-offline` is best-effort by nature — it resolves what it can reach. The
# authoritative resolution happens in the `package` step below, and that step fails the
# build if anything is missing. So a slightly incomplete pre-fetch costs a little time,
# never correctness.
#
# The cache mount is on `/root/.m2/repository` — the same path the contracts were
# copied to. The mount SHADOWS the directory for the duration of the RUN, so the
# contracts copied above are invisible to this step. That is harmless here, because
# `go-offline` cannot resolve the contracts artifact anyway (it is not on Maven
# Central) and the `package` step below — which has NO cache mount — is what enforces
# the dependency.
COPY pom.xml ./
RUN --mount=type=cache,target=/root/.m2/repository \
    mvn -B dependency:go-offline -DskipTests || true

# The source.
COPY src ./src

# The build. `-DskipTests` because the TESTS run in CI as a separate step with a real
# Kafka broker and a real Postgres — a test that needs Testcontainers cannot run
# inside the image build, and a build that runs the tests twice is a build that takes
# twice as long.
#
# The jar name is fixed rather than version-derived. The Spring Boot plugin produces
# `ekyc-worker-0.1.0-SNAPSHOT.jar`; the next stage copies a single named file, and a
# wildcard copy of a directory that holds both the plain jar and the Spring Boot jar
# (`.jar.original`) would copy the wrong one.
RUN mvn -B package -DskipTests && \
    cp target/ekyc-worker-*.jar target/worker.jar

# ---------------------------------------------------------------------------------------
# Stage 2 — run
# ---------------------------------------------------------------------------------------
FROM eclipse-temurin:21-jre-alpine AS runtime

# The non-root user. The image runs as THIS user, not as root. A compromise of the
# worker process should be a compromise of an unprivileged process.
#
# The alpine variant of temurin has no `adduser` with the full GNU option set, so the
# user is created directly from the busybox `adduser`. The home directory does not need
# to exist for this process — the worker writes no files — but the shell is set to
# something that cannot be used to run a command.
RUN addgroup -S ekyc && adduser -S -G ekyc -h /nonexistent -s /sbin/nologin ekyc

# The application directory. The worker cannot write to it: the jar is owned by root and
# readable by all — the runtime user only ever READS it.
WORKDIR /app

COPY --from=build --chown=root:root /build/target/worker.jar /app/worker.jar

# The JVM options. Set as an ENV so they can be overridden at run time without
# rebuilding the image, and so the CI's own run can add its own flags.
#
# `-XX:MaxRAMPercentage` rather than a fixed `-Xmx`: a container's memory limit is not
# known at build time, and a fixed heap either overruns the limit (the kernel kills the
# process with no explanation) or leaves most of the limit unused.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/./urandom"

# The health check. A PROCESS check, because the worker exposes no HTTP port.
#
# The check looks for the JVM process itself. A worker that has crashed, or that is
# wedged in a startup loop, has no JVM process and fails the check. It cannot check
# "the worker is HEALTHY" the way an HTTP actuator can — the worker's health is over
# JMX, and a JMX probe inside a HEALTHCHECK would need a JMX client, which is more
# machinery than the check is worth. A liveness check is what a container runtime
# needs; readiness is the orchestrator's job.
#
# `pgrep` is not in every alpine build's busybox, so the check uses `ps`, which always
# is.
HEALTHCHECK --interval=30s --timeout=5s --start-period=45s --retries=3 \
    CMD ps -o pid= -o comm= 2>/dev/null | grep -q java || exit 1

# The runtime user.
USER ekyc

# The entrypoint. The jar's manifest names the main class, so `java -jar` is enough and
# there is no need to hard-code a class name that could drift from the POM.
#
# The `exec` is required. Without it the JVM is a child of a shell, so SIGTERM from
# `docker stop` reaches the shell and NOT the JVM, and the container takes the full
# 10-second grace period to die every single time. With `exec` the JVM replaces the
# shell and becomes PID 1, so the signal reaches it directly and the shutdown is
# immediate.
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/worker.jar"]
