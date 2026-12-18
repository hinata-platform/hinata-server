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

# ---- Runtime stage ----
FROM eclipse-temurin:25-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89
# Run the container in UTC so timestamps are timezone-deterministic (the app also
# pins the JVM default zone to UTC in code; this keeps OS-level tools aligned).
ENV TZ=UTC
# A PDF export has to draw the reader's script itself, and the base-14 PDF
# fonts hold Latin-1 only — without a Unicode face a Chinese export arrives
# correctly laid out and completely blank. Noto is OFL, so it ships with the
# image rather than living in the source tree (the CJK face alone is ~10 MB).
# Pick up Alpine security fixes published after the base image was built.
# busybox comes from edge until Alpine 3.24 ships the fixed busybox
# (3.24 is at 1.37.0-r32, the fix is r33). Drop that line once 3.24 has it.
RUN apk upgrade --no-cache && apk add --no-cache font-noto font-noto-cjk \
  && apk add --no-cache --upgrade --repository=https://dl-cdn.alpinelinux.org/alpine/edge/main \
     busybox busybox-binsh ssl_client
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
