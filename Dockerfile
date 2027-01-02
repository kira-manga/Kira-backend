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

FROM eclipse-temurin:21-jre-ubi10-minimal@sha256:5faf62660779a85efe252977588f8c46b5c77fb0fe4da65688e33087773fc70d AS runtime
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

RUN microdnf upgrade -y --setopt=install_weak_deps=0 \
    && (command -v curl >/dev/null 2>&1 || microdnf install -y --setopt=install_weak_deps=0 curl-minimal) \
    && microdnf clean all \
    && rm -rf /var/cache/yum /var/cache/dnf /var/lib/dnf \
    && printf 'kira:x:10001:\n' >> /etc/group \
    && printf 'kira:x:10001:10001:Kira:/app:/sbin/nologin\n' >> /etc/passwd \
    && mkdir -p /var/lib/kira/tutorial-media \
    && chown -R 10001:10001 /var/lib/kira \
    && printf '#!/bin/sh\nset -eu\nout="-"\nurl=""\nwhile [ "$#" -gt 0 ]; do\n  case "$1" in\n    -q|--quiet) shift ;;\n    -O) out="$2"; shift 2 ;;\n    -O*) out="${1#-O}"; shift ;;\n    http://*|https://*) url="$1"; shift ;;\n    *) shift ;;\n  esac\ndone\nexec curl -fsS -o "$out" "$url"\n' > /usr/local/bin/wget \
    && chmod 0755 /usr/local/bin/wget
WORKDIR /app
COPY --from=builder --chown=10001:10001 /workspace/build/libs/kira-backend-*.jar /app/app.jar

USER 10001:10001
EXPOSE 8080 9090
ENV SPRING_PROFILES_ACTIVE=prod \
    KIRA_TUTORIAL_MEDIA_DIRECTORY=/tmp/kira/tutorial-media \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/urandom"

HEALTHCHECK --interval=30s --timeout=3s --start-period=30s --retries=3 \
  CMD wget -q -O /dev/null http://127.0.0.1:9090/actuator/health/liveness || exit 1

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
