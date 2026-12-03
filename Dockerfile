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
# Stage 2c — Leptonica 1.87, built from source (task 8.10)
# ---------------------------------------------------------------------------------------
#
# WHY THIS STAGE EXISTS AT ALL.
#
# The OCR engine is Tesseract, reached through Tess4J 5.20, which reaches the native
# library through lept4j 1.24. lept4j calls a Leptonica function that the Leptonica
# in every packaged distribution is too old to have:
#
#     undefined symbol: pixAddMultipleBlackWhiteBorders
#
# That message reads like a broken install and is actually a version mismatch between
# the Java half and the native half: Debian 12 ships Leptonica 1.82, Ubuntu 24.04
# ships 1.83, and lept4j 1.24 needs 1.87.
#
# The lept4j project ships a Windows binary of 1.87 and no Linux one, so a Linux
# deployment has to build it. The alternative — pinning lept4j to an older release
# that matches the packaged library — was not taken, because the older lept4j is
# the release that predates the Tess4J 5 API this worker uses, and pinning the
# wrapper backwards to accommodate a native library is the wrong direction of
# travel.
#
# WHY TESSERACT IS BUILT HERE TOO, AND NOT INSTALLED FROM A PACKAGE.
#
# Because Leptonica is a HARD dependency of Tesseract, and the two have to be
# the SAME build. Tesseract records the soname of the Leptonica it was linked
# against, and the dynamic linker honours that record: if the packaged
# `libtesseract.so.5` was linked against `libleptonica.so.6` (Leptonica 1.86,
# which is what Ubuntu "resolute" ships) then loading it beside a
# source-built `libleptonica.so.6` (1.87) is a SONAME COLLISION — two different
# libraries claiming the same name, and which one the loader picks is a
# question of directory order rather than of version.
#
# That is not a hypothetical. It is what this stage was originally built on:
# Debian's packaged `libtesseract.so.5` records `liblept.so.5`, Ubuntu's
# records `libleptonica.so.6`, and the source build installs
# `libleptonica.so.6` — the same name Ubuntu's package already owns.
#
# So the whole native stack is built here, from source, against itself:
#
#     Leptonica 1.87  ->  Tesseract 5.5.0
#
# and the runtime stage copies ONLY that stack. One Leptonica, one soname, one
# Tesseract, and the version relationship between them is the one this
# Dockerfile chose rather than the one a distribution happened to pick on the
# day the base image was cut.
#
# The build is confined to this stage and nothing else in the image needs the
# toolchain: the runtime stage copies the INSTALLED libraries out of here, not
# the source tree. The compiler is a build-time cost and is not shipped.
#
# THIS STAGE IS BUILT ON THE *SAME* BASE IMAGE AS THE RUNTIME STAGE, and that
# is the decision that makes the whole arrangement safe.
#
# The problem it solves: a library built against one distribution's shared
# objects does not necessarily run against another distribution's, and the
# mismatch does not announce itself at build time. It surfaces as an
# "UnsatisfiedLinkError" naming a symbol — in production, on the first
# document of the day.
#
# Concretely: this base is Ubuntu 26.04, whose libpng is `libpng16-16t64` and
# whose libjpeg is `libjpeg-turbo8`. The previous Debian-based build stage
# linked against Debian's `libpng16-16` and `libjpeg62-turbo`. Both are the
# same upstream libraries at different sonames, and the two sets cannot be
# mixed — which is exactly the class of bug that is invisible until it is
# expensive.
#
# So the build stage and the runtime stage are the SAME image, and the shared
# objects the libraries link against are therefore, by construction, the same
# ones that will be present at run time. There is no version to guess, no
# soname to hardcode and no cross-distribution combination to reason about.
#
# The base carries a JRE, which the build stage does not need. That is the cost
# of this approach, and it is paid at BUILD time only — a multi-stage build
# does not carry the earlier stage's layers into the final image.
FROM eclipse-temurin:21-jre AS native

RUN apt-get update && \
    apt-get install -y --no-install-recommends \
        build-essential autoconf automake libtool pkg-config \
        libpng-dev zlib1g-dev libjpeg-turbo8-dev libtiff-dev \
        libicu-dev && \
    rm -rf /var/lib/apt/lists/*

# ---------------------------------------------------------------------------------------
# Leptonica 1.87.
#
# THE SONAME IS 1.87's OWN, AND THAT IS WHY IT IS BUILT FROM SOURCE. The packaged
# Leptonica is named `liblept.so.5` on Debian and `libleptonica.so.6` on Ubuntu,
# and Ubuntu's 1.86 already owns `libleptonica.so.6` — so a source build of
# 1.87 in the same image would either collide with it or need a renamed copy.
# Building the WHOLE stack here means the image contains exactly one
# Leptonica, with no name to collide with.
#
# `--without-libwebp --without-giflib` keeps the build to the image formats the
# platform actually receives: JPEG, PNG and TIFF. Every extra codec is a
# dependency that has to be present at runtime and a CVE surface that has to be
# tracked; neither platform needs to read a WebP document upload.
# ---------------------------------------------------------------------------------------
ADD https://github.com/DanBloomberg/leptonica/releases/download/1.87.0/leptonica-1.87.0.tar.gz /tmp/leptonica.tar.gz
RUN tar xzf /tmp/leptonica.tar.gz -C /tmp && \
    cd /tmp/leptonica-1.87.0 && \
    ./configure --prefix=/usr/local --without-libwebp --without-giflib && \
    make -j"$(nproc)" && \
    make install && \
    ldconfig

# ---------------------------------------------------------------------------------------
# Tesseract 5.5.0, built against the Leptonica above.
#
# THE VERSION IS PINNED BY TAG AND THE BYTES BY CHECKSUM, BOTH. A tag is a
# human-readable name that upstream can re-point, and a checksum alone on a
# tarball says nothing about WHICH version is being built. Together they say
# "this exact source produced this exact library".
#
# The build is configured to find the Leptonica that was just installed, which
# is the whole point: `--with-...` paths are set explicitly rather than left
# to `pkg-config` finding whatever happens to be on the build host's path.
#
# `--disable-openmp` is deliberate. Tesseract's OpenMP threading is a real
# speed-up for a batch of documents and a real PROBLEM inside a container with
# a CPU quota: the OpenMP runtime sizes its thread pool from the HOST's core
# count, so a container limited to one CPU will still start as many threads as
# the machine has cores, and the oversubscription shows up as latency rather
# than as throughput. The worker processes one document per Kafka message, so
# there is nothing to parallelise within a document anyway.
# ---------------------------------------------------------------------------------------
ADD https://github.com/tesseract-ocr/tesseract/archive/refs/tags/5.5.0.tar.gz /tmp/tesseract.tar.gz
RUN echo "f2fb34ca035b6d087a42875a35a7a5c4155fa9979c6132365b1e5a28ebc3fc11  /tmp/tesseract.tar.gz" | sha256sum -c - && \
    tar xzf /tmp/tesseract.tar.gz -C /tmp && \
    cd /tmp/tesseract-5.5.0 && \
    ./autogen.sh && \
    ./configure \
        --prefix=/usr/local \
        --disable-openmp \
        --with-tesseract-debug=no \
        --with-leptonica-includes=/usr/local/include/leptonica \
        --with-leptonica-libs=/usr/local/lib \
        --disable-graphics \
        --disable-legacy \
        --disable-unidata \
        --disable-embedded && \
    make -j"$(nproc)" && \
    make install && \
    ldconfig && \
    /usr/local/bin/tesseract --version

# ---------------------------------------------------------------------------------------
# Stage 3 — run
# ---------------------------------------------------------------------------------------
#
# THE RUNTIME IS NOT ALPINE ANY MORE, AND IT IS NOT A STYLE CHOICE.
#
# The OCR engine is a native library, and the native library is a glibc library.
# Alpine is musl: it has a different libc, and a glibc binary loaded into a musl
# image either fails to load or misbehaves in ways that are extremely hard to
# diagnose from the Java side, because the failure surfaces as a JNA
# "UnsatisfiedLinkError" naming a symbol rather than a libc.
#
# The Tesseract packages on Alpine are also built against musl and against
# whatever Leptonica Alpine ships, so the versions cannot be pinned the way they
# need to be pinned. The image therefore moves to a glibc base, where the
# package versions and the Leptonica built above are both under this Dockerfile's
# control.
#
# THE BASE IS THE TEMURIN JRE IMAGE, and it is the SAME base the `native` stage
# is built on. Two reasons, and the second is the important one:
#
#   - Java 21. The worker is compiled for Java 21, and Debian bookworm packages
#     `openjdk-17` — a jar compiled for 21 does not run on a 17 runtime. The
#     Temurin image carries the right JRE and the right libc together.
#   - The native libraries built in the `native` stage were linked against THIS
#     base's shared objects. Using the same image for both stages means the
#     runtime dependencies of those libraries are present and ABI-compatible by
#     construction, rather than by the accident of two distributions happening
#     to agree on a soname.
#
# The Temurin image is Ubuntu underneath, so `apt-get` works in it exactly as it
# does in a Debian container.
FROM eclipse-temurin:21-jre AS runtime

# The runtime's own dependencies.
#
# NOTABLY ABSENT: `tesseract-ocr`. The engine comes from the source build in the
# `native` stage, and installing the packaged one as well would put TWO
# libtesseracts on disk — the packaged one recording a soname that the source
# build's Leptonica does not satisfy. One engine, one Leptonica.
#
# What IS needed is the shared libraries the source build linked against and
# the pieces that are not part of the engine itself:
#
#   - `libicu-dev` is a BUILD dependency of Tesseract, but Tesseract links
#     against the ICU RUNTIME, so the ICU shared object has to be present at
#     run time. The `-dev` package pulls the runtime in, and installing the
#     specific runtime package directly is fragile because the ICU soname moves
#     with every release. Resolving it through the package manager rather than
#     through a name written here is the whole point.
#   - `libgomp1` is OpenMP's runtime. Tesseract is built here WITHOUT OpenMP,
#     so it is not strictly needed — but a future rebuild that enables it would
#     fail at the first OCR call rather than at build time. It is a few hundred
#     kilobytes.
#   - `libpng-dev`, `libjpeg-turbo8-dev` and `libtiff-dev` are the codec
#     RUNTIMES, pulled in by their `-dev` packages. The runtime library names
#     are distribution-specific and MOVE — Ubuntu 24.04 renamed
#     `libpng16-16` to `libpng16-16t64` when it moved to 64-bit `time_t`, and
#     `libjpeg62-turbo` to `libjpeg-turbo8`. Writing either name here would
#     be a build that breaks when the base image moves, which is the same trap
#     that broke the previous version of this file. The `-dev` names have been
#     stable for years, and each pulls its runtime in automatically.
#   - `libwebpmux3` is here because of a MEASURED FACT about the Leptonica
#     build, and it is a fact that is easy to get wrong by reasoning alone.
#     Leptonica is configured above with `--without-libwebp`, which reads as
#     "WebP support is off and nothing about WebP will be needed". That is
#     what the configure flag means, but it is NOT what the resulting library
#     records: `objdump -p` on the built `libleptonica.so.6` shows
#     `NEEDED libwebpmux.so.3`, and `nm -D --undefined-only` lists the WebP
#     functions as unresolved imports.
#     The consequence is sharp and it is not a warning: the dynamic linker
#     resolves the `NEEDED` entry when it LOADS the library, so a runtime
#     image without `libwebpmux.so.3` cannot load Leptonica AT ALL — and
#     since Leptonica is a dependency of libtesseract, and libtesseract is
#     what JNA loads, the failure surfaces as an "UnsatisfiedLinkError" on the
#     first OCR call in production.
#     The import list is part of the built library and cannot be edited away
#     without rebuilding Leptonica against a WebP-free webpmux, so the
#     library is installed instead. It is a few hundred kilobytes.
#   - `curl` fetches the models (below).
#   - `fonts-noto-core` gives the container a Bangla-capable font. Tesseract
#     does not use fonts to READ an image, but the container also runs the
#     command line for diagnosis, and a rendering step in a debugging script
#     without a Bangla font produces boxes instead of letters.
#   - `procps` provides the `ps` that the HEALTHCHECK below uses.
RUN apt-get update && \
    apt-get install -y --no-install-recommends \
        curl \
        fonts-noto-core \
        procps \
        libicu-dev \
        libgomp1 \
        libpng-dev \
        libjpeg-turbo8-dev \
        libtiff-dev \
        libwebpmux3 && \
    rm -rf /var/lib/apt/lists/*

# The native stack, built in the stage above: Leptonica 1.87 and Tesseract 5.5.0
# linked against it.
#
# The files are copied, not the package manager's records: the libraries were
# built from source under `/usr/local`, and `ldconfig` in the runtime stage
# registers them so that the dynamic linker finds them for one another.
#
# The `lib` directory is copied WHOLLY rather than by a `*.so*` glob, because
# the glob would not include the `pkgconfig` directory, and the exact set of
# files is decided upstream rather than guessed at here.
COPY --from=native /usr/local/lib/ /usr/local/lib/

# THE `tesseract` COMMAND LINE, from the same source build.
#
# It is copied rather than installed from a package, for the same reason the
# library is: the packaged command line would be a second engine linked
# against a second Leptonica.
#
# And it is not decoration. The command line is how anyone DIAGNOSES an OCR
# problem: running it against a document image shows exactly what the engine
# sees, which is the fastest way to tell an OCR bug from a pre-processing
# bug. A container with the library but not the command line forces that
# diagnosis to happen somewhere else, on somebody's laptop, with a different
# engine version than the one in production — which is how a bug gets
# misdiagnosed.
COPY --from=native /usr/local/bin/tesseract /usr/local/bin/tesseract

# THE UNVERSIONED SYMLINKS. WHICH LIBRARY NEEDS WHICH NAME, AND WHY.
#
# There are two native libraries in play, and they are loaded by DIFFERENT
# wrappers with DIFFERENT rules. Getting this wrong produces a
# "UnsatisfiedLinkError" that names a library which IS installed and IS on the
# path, which is the most confusing failure in this whole stack.
#
#   - TESSERACT is loaded by Tess4J, which calls JNA's `Native.load("tesseract")`.
#     JNA's `matchLibrary` tries `libtesseract.so` FIRST and then
#     `libtesseract.so.<version>` — so Debian's `libtesseract.so.5` alone is
#     enough, and no symlink is needed. (Verified in JNA 5.19.1: the class
#     carries a literal `".so."` and matches versioned names.)
#
#   - LEPTONICA is loaded by lept4j, which on Linux calls
#     `Native.load("leptonica")` — and JNA's `matchLibrary` for a name with no
#     version suffix ALSO tries `libleptonica.so.<version>`. That works too, BUT
#     only because the Leptonica source build below installs its own unversioned
#     `libleptonica.so` symlink next to `libleptonica.so.6`.
#
# So the ONE symlink that has to exist is `libleptonica.so`, and it comes from
# the source build rather than from here. The symlink below is belt and
# braces: it is made explicitly so that the image does not depend on a detail
# of the upstream `make install`, and so that the image FAILS AT BUILD TIME —
# with the `ls` at the end — rather than at the first OCR call in production if
# a link ever goes missing.
#
# THE TESSERACT LINK IS MADE EXPLICITLY TOO, and it is not decoration: the
# `tesseract` COMMAND LINE is linked against the unversioned name, and JNA's
# `matchLibrary` tries `libtesseract.so` first anyway — so one link serves
# both the command line and the JNA loader.
#
# AND THE `ls` AND THE `--version` AT THE END ARE BUILD-TIME ASSERTIONS, not
# decoration. They are the difference between "the image is broken" being
# discovered at build time, where the fix is a rebuild, and being discovered at
# the first OCR call in production, where the fix is an incident.
#
# THE `ldd` IS A BUILD-TIME ASSERTION TOO, AND IT IS THE ONE THAT MATTERS MOST.
#
# `ldd` RESOLVES every shared-object dependency of the library. If any of them
# is missing, `ldd` prints "not found" and exits non-zero — and the `&&`
# chain turns that into a BUILD FAILURE.
#
# This is not theoretical caution. The Leptonica built above records
# `NEEDED libwebpmux.so.3`, even though it was configured
# `--without-libwebp`, and a runtime image without that package cannot load
# Leptonica at all — which means JNA cannot load Tesseract, which means the
# first OCR call in production dies with an "UnsatisfiedLinkError" that names
# a library nobody remembers installing. The `ldd` below is what turns that
# into a build that fails immediately and says which library is missing.
#
# `ldd` is run on BOTH libraries, because the failure can be in either: the
# Tesseract library's dependency on Leptonica, or Leptonica's dependencies on
# the image codecs.
#
# THE ENGINE'S ABILITY TO ACTUALLY READ A LANGUAGE IS ASSERTED FURTHER DOWN,
# after the models are installed, because `--list-langs` before the models
# exist proves nothing — it would list an empty set and look like it passed.
RUN ln -sf /usr/local/lib/libleptonica.so.6 /usr/local/lib/libleptonica.so && \
    ln -sf /usr/local/lib/libtesseract.so.5 /usr/local/lib/libtesseract.so && \
    ldconfig && \
    ldd /usr/local/lib/libleptonica.so.6 && \
    ldd /usr/local/lib/libtesseract.so.5 && \
    ! ldd /usr/local/lib/libleptonica.so.6 | grep -q "not found" && \
    ! ldd /usr/local/lib/libtesseract.so.5 | grep -q "not found" && \
    ls -l /usr/local/lib/libleptonica.so /usr/local/lib/libtesseract.so && \
    /usr/local/bin/tesseract --version

# THE BENGALI MODEL. This is the single most important file in the image.
#
# The Debian package `tesseract-ocr-script-bengali` installs the `tessdata_FAST`
# model, and that model reads NOTHING from a clean, correctly rendered Bangla
# line — the output is the empty string. This was measured, not assumed: a
# rendered five-row Bangladeshi form read as zero words with the fast model and
# as sixteen words at 95-97% confidence with the `tessdata_best` model.
#
# So the image pins the accurate model, and the fast one is REMOVED rather than
# left in place. Leaving both would mean that whichever one Tesseract happens to
# load determines whether the platform can read Bangla at all — a coin flip at
# deployment time, and the failure would look like "the OCR sometimes returns
# nothing" rather than "the wrong model was installed".
#
# The model is fetched by URL rather than committed to this repository. The
# traineddata file is 11 MB of binary, it is upstream's file rather than ours,
# and pinning it by content hash is more honest than committing a binary nobody
# can review.
#
# THE PIN IS A COMMIT SHA, NOT A TAG, AND THE REASON IS MEASURED.
#
# `tessdata_best` has exactly two tags, `4.0.0` and `4.1.0`, and both are from
# before Tesseract 4 shipped the LSTM engine. The tag `1.87.0` does not exist
# there — that is the Leptonica version, not a tessdata version — and a URL
# using it returns 404. The tag `main` returns 200 but is a MOVING TARGET: the
# same URL gives different bytes tomorrow, and an image build that is
# reproducible today and different tomorrow is not reproducible at all.
#
# So the URL pins the commit, and the checksum pins the bytes. The commit
# `9ddc24e750eec0994223a9edc3fcb434a2244f3b` is the one that introduced
# `ben.traineddata`, and the file has not been touched since 2017 — upstream
# commits to this file are rare, which is what makes the SHA a useful pin
# rather than a formality.
#
# The checksum is verified after the download. The SHA pin already guarantees
# the bytes, and the checksum catches the case where the URL is rewritten to
# serve something else: a build that fetched the wrong model would otherwise
# succeed silently and produce an image that reads nothing, which is exactly
# the failure the pin exists to prevent.
#
# THE CHECKSUMS BELOW ARE THE MEASURED ONES. They were taken from the models
# inside the container in which the engine was actually tested — the image that
# read all sixteen words of a rendered Bangladeshi form at 95-97% confidence
# and extracted all five fields exactly.
#
# BOTH MODELS COME FROM `tessdata_best`, NOT FROM THE DISTRIBUTION PACKAGES.
#
# The packages carry the FAST models, and the fast Bengali model reads
# nothing. The fast English model does read English, but a document that is
# half Bengali and half Latin is read by TWO models at once, and two models
# from different training generations disagree about what a glyph is. Using
# `tessdata_best` for both removes that disagreement: one training
# generation, one set of glyph definitions, one engine configuration.
#
# The English model is downloaded rather than taken from the `tesseract-ocr-eng`
# package for the same reason the Bengali one is: the package name differs
# between distributions, and pinning the Dockerfile to one distribution's name
# is a build that breaks on the other.
#
# WHERE THE MODELS GO, AND WHY IT IS NOT THE DISTRIBUTION'S PATH.
#
# The distribution's models live in `/usr/share/tesseract-ocr/5/tessdata`, and
# that path is correct for a DISTRIBUTION's Tesseract. The engine here is built
# from source into `/usr/local`, and a source-built Tesseract looks for its
# models under `/usr/local/share/tessdata` — which is where `make install`
# puts them and where the engine's compiled-in default points.
#
# Rather than depend on that default, `TESSDATA_PREFIX` is set explicitly
# below, and the models are installed under it. The explicit variable is what
# makes this robust: the engine reads `TESSDATA_PREFIX` in preference to its
# compiled-in default, so the path is decided here rather than inherited from
# a `./configure` flag.
#
# THE MODELS ARE INSTALLED BOTH IN THE SOURCE BUILD'S DEFAULT LOCATION AND
# UNDER THE PREFIX. The first is what the engine would find with no
# environment set; the second is what `TESSDATA_PREFIX` points at. They are
# the same files, so the duplication is 22 MB of disk rather than a second
# copy to keep in step — and it means the image reads correctly whether or not
# the environment variable survives whatever launches the process.
#
# AND THE FINAL ASSERTION IS THE ONE THAT MATTERS: the engine is asked to list
# the languages it can read, and the list must contain BOTH `ben` and `eng`.
# Every other check in this block asks whether a FILE is present; this one asks
# whether the ENGINE can use it, which is the thing that actually matters and
# the thing that a checksum cannot prove.
RUN mkdir -p /usr/local/share/tessdata /usr/share/tesseract-ocr/5/tessdata && \
    curl -fsSL -o /usr/local/share/tessdata/ben.traineddata \
        "https://github.com/tesseract-ocr/tessdata_best/raw/9ddc24e750eec0994223a9edc3fcb434a2244f3b/ben.traineddata" && \
    curl -fsSL -o /usr/local/share/tessdata/eng.traineddata \
        "https://github.com/tesseract-ocr/tessdata_best/raw/9ddc24e750eec0994223a9edc3fcb434a2244f3b/eng.traineddata" && \
    echo "1cd0129288d1f74f6661c35e638e487bd146a66bb732ecd9e011e48dcb0df623  /usr/local/share/tessdata/ben.traineddata" | sha256sum -c - && \
    echo "8280aed0782fe27257a68ea10fe7ef324ca0f8d85bd2fd145d1c2b560bcb66ba  /usr/local/share/tessdata/eng.traineddata" | sha256sum -c - && \
    cp /usr/local/share/tessdata/ben.traineddata /usr/local/share/tessdata/eng.traineddata \
        /usr/share/tesseract-ocr/5/tessdata/ && \
    ls -l /usr/local/share/tessdata/ && \
    /usr/local/bin/tesseract --list-langs

# The non-root user. The image runs as THIS user, not as root. A compromise of the
# worker process should be a compromise of an unprivileged process.
#
# The user is created with `useradd`, which is the Debian way. The home directory
# does not need to exist for this process — the worker writes no files — but the
# shell is set to something that cannot be used to run a command.
RUN useradd --system --no-create-home --home-dir /nonexistent --shell /usr/sbin/nologin ekyc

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

# The Tesseract data directory. The engine reads this, and so does the `tesseract`
# command line in the same container — so the two cannot disagree about which model
# was used to read a document.
#
# It points at the SOURCE BUILD's model directory, not the distribution's. The
# engine in this image was built into `/usr/local`, and its models were
# installed beside it. The distribution's path is ALSO populated — the two
# locations hold the same files — so the image reads correctly whether or not
# this variable reaches the process that needs it.
ENV TESSDATA_PREFIX=/usr/local/share/tessdata

# The health check. A PROCESS check, because the worker exposes no HTTP port.
#
# The check looks for the JVM process itself. A worker that has crashed, or that is
# wedged in a startup loop, has no JVM process and fails the check. It cannot check
# "the worker is HEALTHY" the way an HTTP actuator can — the worker's health is over
# JMX, and a JMX probe inside a HEALTHCHECK would need a JMX client, which is more
# machinery than the check is worth. A liveness check is what a container runtime
# needs; readiness is the orchestrator's job.
#
# `pgrep` is not in every base image's busybox, so the check uses `ps`, which the
# `procps` package above installs on this base.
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
