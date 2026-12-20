# ---- Build stage ----
FROM eclipse-temurin:25-jdk-alpine@sha256:22edbb1021420ae6e248519d1af07577742314d67d4c60fcbb2e285b7e47fa78 AS build
WORKDIR /workspace
# Copy the Gradle wrapper + build definition first so dependency resolution is
# cached in its own layer and only re-runs when the build files change.
COPY gradlew ./
COPY gradle gradle
COPY settings.gradle.kts build.gradle.kts gradle.properties ./
RUN ./gradlew --no-daemon dependencies > /dev/null 2>&1 || true
COPY src src
RUN ./gradlew --no-daemon -x test clean bootJar

# ---- busybox, built from Alpine's own recipe ----
# aports 3.24-stable, its test suite included. Alpine has published 1.37.0-r35
# for x86_64 only so far, the ARM64 package is still r32. Drop this stage and
# the mount below once Alpine 3.24 ships r35 or later for aarch64.
FROM docker.io/library/alpine:3.24@sha256:f59abe656b692d901e184be3445e084786602108599d2a51d229c0f5a48c71bf AS busybox
RUN apk update && apk upgrade && apk add alpine-sdk && adduser -D -G abuild build
USER build
WORKDIR /home/build
RUN abuild-keygen -a -n -q \
 && mkdir keys && find . -path ./keys -prune -o -name '*.rsa.pub' -exec cp {} keys/ \;
USER root
RUN cp keys/*.rsa.pub /etc/apk/keys/
USER build
RUN git init -q aports && cd aports \
 && git remote add origin https://github.com/alpinelinux/aports.git \
 && git sparse-checkout set main/busybox \
 && git fetch -q --depth 1 --filter=blob:none origin 6886ccb041fe43c9cf0f1a76ad3d9a1f2a24785c \
 && git checkout -q FETCH_HEAD \
 && cd main/busybox && REPODEST=/home/build/packages abuild -r

# ---- Runtime stage ----
FROM eclipse-temurin:25-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89
# Run the container in UTC so timestamps are timezone-deterministic (the app also
# pins the JVM default zone to UTC in code; this keeps OS-level tools aligned).
ENV TZ=UTC
# Pick up Alpine security fixes published after the base image was built.
# apk takes the highest version on offer, so a newer package from Alpine wins
# over the one built above.
RUN --mount=type=bind,from=busybox,source=/home/build,target=/mnt/busybox \
    cp /mnt/busybox/keys/*.rsa.pub /etc/apk/keys/ \
 && apk upgrade --no-cache --repository /mnt/busybox/packages/main \
 && (cd /mnt/busybox/keys && for key in *.rsa.pub; do rm "/etc/apk/keys/$key"; done)
# A PDF export has to draw the reader's script itself, and the base-14 PDF
# fonts hold Latin-1 only — without a Unicode face a Chinese export arrives
# correctly laid out and completely blank. Noto is OFL, so it ships with the
# image rather than living in the source tree (the CJK face alone is ~10 MB).
RUN apk add --no-cache font-noto font-noto-cjk
# Fixed UID/GID so an orchestrator can enforce a non-root user by number.
RUN addgroup -S -g 10001 hinata && adduser -S -u 10001 -G hinata hinata
USER hinata:hinata
WORKDIR /app
COPY --from=build /workspace/build/libs/hinata-server-*.jar app.jar
EXPOSE 8080
# The first start after an update builds the indexes it brought; on a large instance that takes
# minutes, so the start period leaves room for it. A healthy answer ends it at once.
HEALTHCHECK --interval=30s --timeout=5s --start-period=180s \
  CMD wget -qO- http://127.0.0.1:8080/actuator/health | grep -q '"status":"UP"' || exit 1
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]
