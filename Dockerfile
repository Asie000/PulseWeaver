# PulseWeaver single-JAR multi-stage build (Java 21 + Spring Boot 4 + React dist)
FROM maven:3.9.11-eclipse-temurin-21 AS backend-deps
WORKDIR /build
COPY pom.xml .
RUN mvn -B -q dependency:go-offline

FROM node:22-alpine AS frontend-build
WORKDIR /fe
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY frontend/ ./
RUN npm run build

FROM backend-deps AS package-stage
WORKDIR /build
COPY src ./src
RUN rm -rf ./src/main/resources/static
COPY --from=frontend-build /fe/dist ./src/main/resources/static
RUN mvn -B -q package -DskipTests

FROM eclipse-temurin:21-jre
WORKDIR /app
ENV TZ=Asia/Shanghai
ENV SERVER_PORT=8080
RUN groupadd --system app && useradd --system --gid app --home-dir /app --shell /usr/sbin/nologin app \
    && mkdir -p /app/data/exports && chown -R app:app /app
COPY --from=package-stage --chown=app:app /build/target/pulseweaver-1.0.0.jar /app/pulseweaver.jar
USER app
EXPOSE 8080
VOLUME ["/app/data"]
HEALTHCHECK --interval=30s --timeout=5s --start-period=25s --retries=3 \
  CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/'"${SERVER_PORT:-8080}"' && printf "GET /api/v1/health HTTP/1.0\r\nHost: localhost\r\n\r\n" >&3 && cat <&3 | grep -q UP' || exit 1
ENTRYPOINT ["java", "-Xms256m", "-Xmx512m", "-XX:+UseG1GC", "-Dfile.encoding=UTF-8", "-jar", "/app/pulseweaver.jar"]
