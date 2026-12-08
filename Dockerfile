FROM eclipse-temurin:17-jdk-jammy AS build

WORKDIR /workspace

COPY gradlew gradlew.bat ./
COPY gradle ./gradle
COPY settings.gradle.kts build.gradle.kts gradle.properties ./
COPY prober/build.gradle.kts ./prober/build.gradle.kts
COPY prober/src ./prober/src
COPY src ./src

RUN chmod +x gradlew \
    && ./gradlew --no-daemon clean test buildFatJar


# SQLite must not extract executable native code into the noexec runtime tmpfs.
ARG TARGETARCH
RUN mkdir -p /workspace/sqlite-native \
    && cd /workspace/sqlite-native \
    && jar xf /workspace/build/libs/spd-vpn-backend-all.jar org/sqlite/native/Linux org/fusesource/jansi/internal/native/Linux \
    && case "$TARGETARCH" in \
         amd64) cp org/sqlite/native/Linux/x86_64/libsqlitejdbc.so libsqlitejdbc.so; cp org/fusesource/jansi/internal/native/Linux/x86_64/libjansi.so libjansi.so ;; \
         arm64) cp org/sqlite/native/Linux/aarch64/libsqlitejdbc.so libsqlitejdbc.so; cp org/fusesource/jansi/internal/native/Linux/arm64/libjansi.so libjansi.so ;; \
         *) echo "Unsupported SQLite image architecture" >&2; exit 1 ;; \
       esac


FROM eclipse-temurin:17-jre-jammy

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system spdvpn \
    && useradd --system \
        --gid spdvpn \
        --home-dir /app \
        --shell /usr/sbin/nologin \
        spdvpn

WORKDIR /app

COPY --from=build /workspace/sqlite-native/libsqlitejdbc.so /workspace/sqlite-native/libjansi.so /app/native/
ENV JDK_JAVA_OPTIONS="-Dorg.sqlite.lib.path=/app/native -Dlibrary.jansi.path=/app/native"

COPY --from=build \
    /workspace/build/libs/spd-vpn-backend-all.jar \
    /app/app.jar

RUN mkdir -p /app/data \
    && chown -R spdvpn:spdvpn /app \
    && chown -R root:root /app/native \
    && chmod 0555 /app/native /app/native/*.so

USER spdvpn

EXPOSE 8080
VOLUME ["/app/data"]

HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
    CMD curl --fail --silent --show-error \
    http://127.0.0.1:8080/health/live >/dev/null || exit 1

ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar"]
