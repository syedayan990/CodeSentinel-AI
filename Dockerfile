# syntax=docker/dockerfile:1
# CodeSentinel AI backend (Phase N3). Build: docker build -t codesentinel-backend .
# Tests are not run here (CI runs them); no secret is baked in: every key comes from the environment at run time.

# --- build: Maven wrapper on a full JDK ---------------------------------------------------------------------------
FROM eclipse-temurin:21-jdk AS build
WORKDIR /workspace

COPY mvnw pom.xml ./
COPY .mvn .mvn
COPY src/main src/main

# The Maven repository (and the Maven download of the wrapper) live in a build cache, so rebuilds are fast.
# maven.test.skip: test sources are not even in the build context (see .dockerignore).
RUN --mount=type=cache,target=/root/.m2 \
    chmod +x mvnw \
    && ./mvnw -B -q package -Dmaven.test.skip=true \
    && cp target/*.jar app.jar \
    && java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

# --- run: JRE only, non-root, layered (dependencies change rarely, the application often) -------------------------
FROM eclipse-temurin:21-jre
WORKDIR /app

RUN groupadd --system codesentinel && useradd --system --gid codesentinel --no-create-home --shell /usr/sbin/nologin codesentinel

COPY --from=build /workspace/extracted/dependencies/ ./
COPY --from=build /workspace/extracted/spring-boot-loader/ ./
COPY --from=build /workspace/extracted/snapshot-dependencies/ ./
COPY --from=build /workspace/extracted/application/ ./

USER codesentinel

# 8080: the application (reached only through the "web" nginx container). 8081: management (health, Prometheus);
# never published to the host.
EXPOSE 8080 8081
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"

# Readiness on the management port, from inside the container (Flyway runs at startup, so allow time).
HEALTHCHECK --interval=15s --timeout=5s --start-period=120s --retries=5 \
    CMD curl -fsS http://localhost:8081/actuator/health/readiness > /dev/null || exit 1

ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
