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
# THE SECOND PATH DOES NOT ACTUALLY WORK WITH THIS DOCKERFILE, AND THE COMMENT ABOVE
# WAS WRONG ABOUT THAT.
#
# It used to say there was "a guard below that turns the failure into 'skip this
# stage' rather than 'abort the build'". There is no such guard, and there cannot
# be: an absent named context is a HARD error in BuildKit. It tries to resolve the
# name as a Docker image and fails with "pull access denied" — measured, not
# assumed, on buildx 0.38.0:
#
#   COPY --from=missing-src . ./
#   ERROR: failed to solve: missing-src: failed to resolve source metadata for
#          docker.io/library/missing-src:latest: pull access denied
#
# So the `contracts` stage's COPY is a hard requirement: the named context MUST be
# supplied, or the build must use a Dockerfile that does not reference it. What
# this means in practice:
#
#   - CI (and the reproducible path) passes `--build-context contracts-src=...`.
#   - A plain `docker build -t ekyc-worker .` FAILS at the contracts stage.
#
# That is a sharper failure than the one the old comment described: the build
# stops immediately, before anything is published, with a message that names the
# missing context. The alternative — a build that silently used whatever was in
# the local `~/.m2` — would let an image be built from a jar that nobody pinned.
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
# Stage 2 — the JMX exporter (task 9.13)
# ---------------------------------------------------------------------------------------
#
# The worker is not a web application, so Prometheus cannot scrape it over HTTP.
# The Prometheus JMX exporter is a java agent that reads the Micrometer MBeans
# from inside the JVM and serves them as Prometheus text on port 9404. This
# stage fetches the agent jar; the config file is copied in from the platform
# infra repo so the two sides cannot drift.
#
# The version is PINNED. An unpinned `latest` would change the exported metric
# names underneath the dashboards without any change to this repository, and a
# dashboard that silently starts showing different numbers is worse than one
# that shows an error.
#
# The artifact is `io.prometheus.jmx:jmx_prometheus_javaagent` — a plain jar on
# Maven Central. It is NOT the `io.prometheus.jmx:jmx_exporter` tarball: that
# artifact does not exist, and a build that fetches it fails with a 404. The
# tarball was the shape of the exporter in its 0.x releases; the Maven
# coordinates above are the current one.
FROM alpine:3.20 AS jmx-exporter

ARG JMX_EXPORTER_VERSION=0.20.0

RUN apk add --no-cache curl && \
    mkdir -p /opt/jmx-exporter && \
    curl -fsSL -o /opt/jmx-exporter/jmx_exporter.jar \
        "https://repo1.maven.org/maven2/io/prometheus/jmx/jmx_prometheus_javaagent/${JMX_EXPORTER_VERSION}/jmx_prometheus_javaagent-${JMX_EXPORTER_VERSION}.jar" && \
    ls -l /opt/jmx-exporter/jmx_exporter.jar

# ---------------------------------------------------------------------------------------
# Stage 2b — the exporter's CONFIG
# ---------------------------------------------------------------------------------------
#
# The config lives in THIS repo, at `observability/jmx-exporter.yml`, and is
# copied from the build context.
#
# WHY IT IS HERE AND NOT IN THE INFRA REPO.
#
# The file describes the WORKER's JMX MBeans — which MBeans exist, which
# attributes they have, how they map onto Prometheus metric names. That is a
# description of the worker, so it belongs beside the worker. The infra repo
# holds the scrape config that CONSUMES the result, and that is the right place
# for a Prometheus-side file.
#
# A copy in each repo would be two files with one meaning, and the two would
# drift: someone would add a rule to one of them, the worker would export a
# different set of names than the dashboards query, and the dashboards would
# quietly show "no data" instead of failing.
#
# It was also tried the other way — a second named build context pointing at the
# infra repo — and that does not work. An absent named context is a HARD build
# error in BuildKit: it tries to pull the name as a Docker image and fails with
# "pull access denied". There is no "skip this stage" behaviour, whatever a
# Dockerfile comment may claim.

# ---------------------------------------------------------------------------------------
# Stage 3 — run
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

# The JMX exporter's agent jar and its config (task 9.13).
#
# This is how the worker's metrics reach Prometheus WITHOUT giving the worker an
# HTTP port. The agent runs inside the JVM, reads the Micrometer MBeans and serves
# Prometheus text on port 9404.
#
# The config comes from the build context — `observability/jmx-exporter.yml` in this
# repo. It describes THIS worker's MBeans, so it belongs here; the infra repo holds
# the scrape config that consumes the result.
COPY --from=jmx-exporter --chown=root:root /opt/jmx-exporter/jmx_exporter.jar /opt/jmx-exporter/jmx_exporter.jar
COPY --chown=root:root observability/jmx-exporter.yml /opt/jmx-exporter/jmx-exporter.yml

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
#
# THE JMX EXPORTER AGENT (task 9.13).
#
# The agent is attached only when the jar is actually present. The worker MUST be
# able to start without it: the exporter is an observability convenience, and a
# worker that refuses to start because a metrics agent is missing is a platform
# that is down because a dashboard is broken. That is the wrong dependency
# direction.
#
# So the flag is assembled conditionally. When the jar is absent the worker runs
# exactly as it did before task 9.13, and Prometheus reports the worker's target
# as DOWN — which is the honest reading of "this worker is not exporting metrics".
#
# The port is fixed at 9404 because Prometheus's scrape config points at it.
# `JMX_EXPORTER_PORT` exists so a developer running two workers locally can move
# the second one, and it must be changed on BOTH sides together.
ENTRYPOINT ["sh", "-c", "\
if [ -f /opt/jmx-exporter/jmx_exporter.jar ]; then \
  JMX_OPTS=\"-javaagent:/opt/jmx-exporter/jmx_exporter.jar=${JMX_EXPORTER_PORT:-9404}:/opt/jmx-exporter/jmx-exporter.yml\"; \
else \
  echo 'WARN: the JMX exporter jar is not present; this worker will export no metrics to Prometheus'; \
  JMX_OPTS=\"\"; \
fi; \
exec java $JAVA_OPTS $JMX_OPTS -jar /app/worker.jar"]
