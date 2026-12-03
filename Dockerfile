# syntax=docker/dockerfile:1

# Set BUILD_UI=false when building before ui/ exists or for backend-only images.
ARG BUILD_UI=true

# Stage 1a: empty static output used when BUILD_UI=false.
FROM node:22.14.0-alpine3.21 AS ui-false
RUN mkdir -p /out/dist

# Stage 1b: build the Studio UI when BUILD_UI=true.
FROM node:22.14.0-alpine3.21 AS ui-true
WORKDIR /ui
COPY ui/package.json ui/package-lock.json ./
RUN npm ci
COPY ui/ ./
RUN npm run build && mkdir -p /out/dist && cp -r dist/. /out/dist/

# Selected UI stage.
FROM ui-${BUILD_UI} AS ui

# Stage 2: compile and package statehelm-app with embedded UI assets.
FROM maven:3.10.0-eclipse-temurin-27-alpine AS build
WORKDIR /workspace

# Cache Maven dependencies before copying source trees.
COPY pom.xml ./
COPY statehelm-core/pom.xml statehelm-core/pom.xml
COPY statehelm-asl/pom.xml statehelm-asl/pom.xml
COPY statehelm-engine/pom.xml statehelm-engine/pom.xml
COPY statehelm-targets/pom.xml statehelm-targets/pom.xml
COPY statehelm-api/pom.xml statehelm-api/pom.xml
COPY statehelm-app/pom.xml statehelm-app/pom.xml
RUN mvn -pl statehelm-app -am dependency:go-offline -B

COPY statehelm-core/src statehelm-core/src
COPY statehelm-asl/src statehelm-asl/src
COPY statehelm-engine/src statehelm-engine/src
COPY statehelm-targets/src statehelm-targets/src
COPY statehelm-api/src statehelm-api/src
COPY statehelm-app/src statehelm-app/src

# Copy built UI assets (empty directory when BUILD_UI=false) into static resources.
COPY --from=ui /out/dist/ statehelm-app/src/main/resources/static/

RUN mvn -pl statehelm-app -am package -DskipTests -B \
    && cp statehelm-app/target/statehelm-app-*.jar /workspace/app.jar

# Stage 3: slim JRE 21 runtime as non-root user.
FROM eclipse-temurin:21.0.6_7-jre-alpine AS runtime

RUN addgroup -S statehelm && adduser -S -G statehelm statehelm

WORKDIR /app
COPY --from=build --chown=statehelm:statehelm /workspace/app.jar /app/app.jar

USER statehelm

ENV JAVA_OPTS="-XX:MaxRAMPercentage=75.0"

EXPOSE 8080

HEALTHCHECK --interval=15s --timeout=5s --start-period=30s --retries=5 \
    CMD wget --no-verbose --tries=1 --spider http://127.0.0.1:8080/actuator/health || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
