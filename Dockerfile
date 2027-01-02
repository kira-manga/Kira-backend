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
    ./gradlew --no-daemon clean bootJar \
    && mkdir -p /workspace/probe \
    && cat <<'EOF' > /workspace/probe/HttpProbe.java
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;

public final class HttpProbe {
    public static void main(String[] args) throws Exception {
        if (args.length < 2 || args[1].isEmpty()) {
            System.exit(2);
        }
        String out = args[0];
        HttpURLConnection conn = (HttpURLConnection) URI.create(args[1]).toURL().openConnection();
        conn.setConnectTimeout(2500);
        conn.setReadTimeout(2500);
        conn.setInstanceFollowRedirects(false);
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            System.exit(1);
        }
        try (InputStream in = conn.getInputStream()) {
            if ("-".equals(out)) {
                in.transferTo(System.out);
            } else if ("/dev/null".equals(out)) {
                in.transferTo(OutputStream.nullOutputStream());
            } else {
                try (OutputStream fileOut = Files.newOutputStream(Path.of(out))) {
                    in.transferTo(fileOut);
                }
            }
        }
    }
}
EOF
RUN javac -d /workspace/probe /workspace/probe/HttpProbe.java \
    && rm -f /workspace/probe/HttpProbe.java

FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70 AS rootfs-builder
RUN apk add --no-cache dash gcc musl-dev \
    && mkdir -p /rootfs/bin /rootfs/usr/bin /rootfs/usr/local/bin /rootfs/etc/ssl/certs \
                /rootfs/opt/java /rootfs/app/probe /rootfs/var/lib/kira/tutorial-media \
                /rootfs/tmp /rootfs/usr/share /tmp/miniutils \
    && cat <<'EOF' > /tmp/miniutils/sleep.c
#include <errno.h>
#include <stdlib.h>
#include <time.h>
int main(int argc, char **argv) {
    if (argc < 2) return 2;
    double secs = strtod(argv[1], NULL);
    if (secs <= 0) return 0;
    struct timespec ts;
    ts.tv_sec = (time_t)secs;
    ts.tv_nsec = (long)((secs - (double)ts.tv_sec) * 1e9);
    while (nanosleep(&ts, &ts) == -1 && errno == EINTR) {}
    return 0;
}
EOF
    && cat <<'EOF' > /tmp/miniutils/chmod.c
#include <stdlib.h>
#include <sys/stat.h>
int main(int argc, char **argv) {
    if (argc < 3) return 2;
    char *end = NULL;
    unsigned long mode = strtoul(argv[1], &end, 8);
    if (!end || *end != '\0') return 2;
    for (int i = 2; i < argc; i++) {
        if (chmod(argv[i], (mode_t)mode) != 0) return 1;
    }
    return 0;
}
EOF
    && cat <<'EOF' > /tmp/miniutils/chown.c
#include <grp.h>
#include <pwd.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
static int parse_uid(const char *s, uid_t *out) {
    char *end = NULL;
    unsigned long v = strtoul(s, &end, 10);
    if (end && *end == '\0' && *s != '\0') { *out = (uid_t)v; return 0; }
    struct passwd *pw = getpwnam(s);
    if (!pw) return -1;
    *out = pw->pw_uid;
    return 0;
}
static int parse_gid(const char *s, gid_t *out) {
    char *end = NULL;
    unsigned long v = strtoul(s, &end, 10);
    if (end && *end == '\0' && *s != '\0') { *out = (gid_t)v; return 0; }
    struct group *gr = getgrnam(s);
    if (!gr) return -1;
    *out = gr->gr_gid;
    return 0;
}
int main(int argc, char **argv) {
    if (argc < 3) return 2;
    char *spec = strdup(argv[1]);
    if (!spec) return 1;
    uid_t uid = (uid_t)-1;
    gid_t gid = (gid_t)-1;
    char *colon = strchr(spec, ':');
    int ok = 0;
    if (colon) {
        *colon = '\0';
        if (*spec && parse_uid(spec, &uid) != 0) ok = -1;
        if (ok == 0 && *(colon + 1) && parse_gid(colon + 1, &gid) != 0) ok = -1;
    } else if (*spec && parse_uid(spec, &uid) != 0) {
        ok = -1;
    }
    free(spec);
    if (ok != 0) return 1;
    for (int i = 2; i < argc; i++) {
        if (chown(argv[i], uid, gid) != 0) return 1;
    }
    return 0;
}
EOF
    && gcc -O2 -s -o /rootfs/usr/bin/sleep /tmp/miniutils/sleep.c \
    && gcc -O2 -s -o /rootfs/usr/bin/chmod /tmp/miniutils/chmod.c \
    && gcc -O2 -s -o /rootfs/usr/bin/chown /tmp/miniutils/chown.c \
    && rm -rf /tmp/miniutils \
    && cp -a /opt/java/openjdk /rootfs/opt/java/openjdk \
    && cp -a /etc/ssl/certs/ca-certificates.crt /rootfs/etc/ssl/certs/ca-certificates.crt \
    && cp -a /usr/share/zoneinfo /rootfs/usr/share/zoneinfo \
    && cp -L "$(which dash)" /rootfs/bin/sh \
    && copy_deps() { \
         ldd "$1" 2>/dev/null | awk '{for(i=1;i<=NF;i++) if($i ~ /^\//) print $i}' | sort -u | while read -r lib; do \
           [ -e "$lib" ] || continue; \
           dest="/rootfs$lib"; \
           if [ ! -e "$dest" ]; then \
             mkdir -p "$(dirname "$dest")"; \
             cp -L "$lib" "$dest"; \
           fi; \
         done; \
       } \
    && copy_deps /rootfs/bin/sh \
    && for bin in chown chmod sleep; do copy_deps "/rootfs/usr/bin/$bin"; done \
    && copy_deps /rootfs/opt/java/openjdk/bin/java \
    && find /rootfs/opt/java/openjdk/lib -maxdepth 2 -name '*.so' | while read -r so; do copy_deps "$so"; done \
    && forbidden="$(find /rootfs -name '*busybox*' -o -name '*libcrypto*' -o -name '*libssl*')" \
    && if [ -n "$forbidden" ]; then echo "Forbidden files in rootfs: $forbidden" >&2; exit 1; fi \
    && printf 'root:x:0:\nkira:x:10001:\n' > /rootfs/etc/group \
    && printf 'root:x:0:0:root:/root:/bin/sh\nkira:x:10001:10001:Kira:/app:/sbin/nologin\n' > /rootfs/etc/passwd \
    && printf 'hosts: files dns\n' > /rootfs/etc/nsswitch.conf \
    && printf '#!/bin/sh\nset -eu\nunset JAVA_TOOL_OPTIONS\nout="-"\nurl=""\nwhile [ "$#" -gt 0 ]; do\n  case "$1" in\n    -q|--quiet) shift ;;\n    -O) out="$2"; shift 2 ;;\n    -O*) out="${1#-O}"; shift ;;\n    http://*|https://*) url="$1"; shift ;;\n    *) shift ;;\n  esac\ndone\nexec /opt/java/openjdk/bin/java -XX:TieredStopAtLevel=1 -XX:CICompilerCount=1 -Xmx32m -cp /app/probe HttpProbe "$out" "$url"\n' > /rootfs/usr/local/bin/wget \
    && chmod 0755 /rootfs/usr/local/bin/wget /rootfs/bin/sh /rootfs/usr/bin/chown /rootfs/usr/bin/chmod /rootfs/usr/bin/sleep \
    && chmod 1777 /rootfs/tmp \
    && chown -R 10001:10001 /rootfs/var/lib/kira /rootfs/app

FROM scratch AS runtime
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

COPY --from=rootfs-builder /rootfs /
COPY --from=builder --chown=10001:10001 /workspace/build/libs/kira-backend-*.jar /app/app.jar
COPY --from=builder --chown=10001:10001 /workspace/probe/HttpProbe.class /app/probe/HttpProbe.class

WORKDIR /app
USER 10001:10001
EXPOSE 8080 9090
ENV JAVA_HOME=/opt/java/openjdk \
    PATH=/opt/java/openjdk/bin:/usr/local/bin:/usr/bin:/bin \
    SPRING_PROFILES_ACTIVE=prod \
    KIRA_TUTORIAL_MEDIA_DIRECTORY=/tmp/kira/tutorial-media \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/urandom"

HEALTHCHECK --interval=30s --timeout=3s --start-period=30s --retries=3 \
  CMD wget -q -O /dev/null http://127.0.0.1:9090/actuator/health/liveness || exit 1

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
