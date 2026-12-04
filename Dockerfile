# syntax=docker/dockerfile:1
FROM node:24.13.0-alpine AS web
WORKDIR /web
COPY frontend/package*.json ./
RUN --mount=type=cache,target=/root/.npm npm ci --no-audit --no-fund
COPY frontend/ ./
RUN npm run build

FROM maven:3.9.12-eclipse-temurin-21 AS build
WORKDIR /build
COPY . .
COPY --from=web /web/dist/ agent-app/src/main/resources/static/
ARG MAVEN_MIRROR_URL
RUN --mount=type=cache,target=/root/.m2/repository \
    set -eu; \
    if [ -n "${MAVEN_MIRROR_URL}" ]; then \
      printf '<settings><mirrors><mirror><id>configured-central</id><mirrorOf>central</mirrorOf><url>%s</url></mirror></mirrors></settings>\n' \
        "${MAVEN_MIRROR_URL}" > /tmp/maven-settings.xml; \
      set -- -s /tmp/maven-settings.xml; \
    fi; \
    mvn "$@" -B -ntp -pl agent-app -am -DskipTests package

FROM eclipse-temurin:21-jre-jammy
WORKDIR /app
RUN apt-get update \
    && apt-get install -y --no-install-recommends tesseract-ocr tesseract-ocr-chi-sim \
    && rm -rf /var/lib/apt/lists/*
COPY --from=build /build/agent-app/target/agent-app.jar /app/agent-app.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/agent-app.jar"]
