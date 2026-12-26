# syntax=docker/dockerfile:1.7
FROM eclipse-temurin:21-jdk-alpine@sha256:c07bb82e004a166b5d3d63b84ad70e2e822f228505e2e0c0b8dfdc2890d22f13 AS builder

ARG KIRA_PACKAGES_USER
WORKDIR /workspace
COPY gradle gradle
COPY gradlew settings.gradle.kts build.gradle.kts gradle.lockfile settings-gradle.lockfile ./
COPY src src
COPY config config
RUN --mount=type=cache,target=/root/.gradle \
    --mount=type=secret,id=github_token,required=true \
    KIRA_PACKAGES_USER="$KIRA_PACKAGES_USER" \
    KIRA_PACKAGES_READ_TOKEN="$(cat /run/secrets/github_token)" \
    ./gradlew --no-daemon clean bootJar

FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70 AS runtime
ARG VERSION=1.0.0
ARG VCS_REF=unknown
ARG BUILD_DATE=unknown

LABEL org.opencontainers.image.title="Kira backend" \
      org.opencontainers.image.description="Signed source-config authority and Kira API" \
      org.opencontainers.image.source="https://github.com/kira-manga/Kira-backend" \
      org.opencontainers.image.version="${VERSION}" \
      org.opencontainers.image.revision="${VCS_REF}" \
      org.opencontainers.image.created="${BUILD_DATE}" \
      org.opencontainers.image.licenses="Apache-2.0"

RUN apk upgrade --no-cache \
    && apk del --no-cache gnupg gnupg-keyboxd sqlite-libs \
    && addgroup -S -g 10001 kira && adduser -S -D -H -u 10001 -G kira kira \
    && mkdir -p /var/lib/kira/tutorial-media \
    && chown -R kira:kira /var/lib/kira
WORKDIR /app
COPY --from=builder --chown=kira:kira /workspace/build/libs/kira-backend-*.jar /app/app.jar

USER 10001:10001
EXPOSE 8080 9090
ENV SPRING_PROFILES_ACTIVE=prod \
    KIRA_TUTORIAL_MEDIA_DIRECTORY=/tmp/kira/tutorial-media \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/urandom"

HEALTHCHECK --interval=30s --timeout=3s --start-period=30s --retries=3 \
  CMD wget -q -O /dev/null http://127.0.0.1:9090/actuator/health/liveness || exit 1

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
