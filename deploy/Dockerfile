# syntax=docker/dockerfile:1
#
# Builds the taxi fork of Traccar (this repository) together with the taxi web app
# (marouaneunix/traccar-web) into one runtime image laid out like /opt/traccar.
#
# Build from the repository root:
#   docker build -f deploy/Dockerfile -t traccar-taxi:local .
# or use deploy/build.sh, which pins the web commit and tags the image.
#
# No credentials are baked into this image: database settings and the Wallet token
# come from the mounted conf/traccar.xml or from environment variables at run time.

ARG WEB_REPO=https://github.com/marouaneunix/traccar-web.git
# Branch, tag or full commit hash of traccar-web to build.
ARG WEB_REF=master

# ---------------------------------------------------------------- server (Java)
FROM eclipse-temurin:25-jdk AS server
WORKDIR /src
COPY gradlew settings.gradle build.gradle ./
COPY gradle gradle
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon --quiet --version
COPY src src
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon assemble

# ---------------------------------------------------------------- web (React)
FROM node:24-bookworm AS web
ARG WEB_REPO
ARG WEB_REF
# BuildKit resolves the ref on every build, so a new commit on the branch is picked up.
ADD --keep-git-dir=true ${WEB_REPO}#${WEB_REF} /web
WORKDIR /web
RUN git rev-parse HEAD > /web-commit
RUN --mount=type=cache,target=/root/.npm npm ci --no-audit --no-fund && npm run build

# ---------------------------------------------------------------- runtime JRE
FROM eclipse-temurin:25-jdk-alpine AS jre
RUN jlink --add-modules java.se,jdk.charsets,jdk.crypto.ec,jdk.net,jdk.unsupported \
    --strip-debug --no-header-files --no-man-pages --compress=zip-6 --output /jre

# ---------------------------------------------------------------- runtime image
FROM alpine:3.22
ARG WEB_REPO
ARG WEB_REF
ARG SERVER_COMMIT=unknown

WORKDIR /opt/traccar
COPY --from=jre /jre jre
COPY --from=server /src/target/tracker-server.jar tracker-server.jar
COPY --from=server /src/target/lib lib
COPY schema schema
COPY templates templates
COPY setup/traccar.xml conf/traccar.xml
COPY --from=web /web/build web
COPY --from=web /web/src/resources/l10n templates/translations
COPY --from=web /web-commit /tmp/web-commit
RUN mkdir -p logs data media \
    && printf 'server_commit=%s\nweb_repo=%s\nweb_ref=%s\nweb_commit=%s\n' \
       "$SERVER_COMMIT" "$WEB_REPO" "$WEB_REF" "$(cat /tmp/web-commit)" > build-info.txt \
    && rm /tmp/web-commit

LABEL org.opencontainers.image.title="traccar-taxi" \
      org.opencontainers.image.source="https://github.com/marouaneunix/traccar" \
      org.opencontainers.image.revision="${SERVER_COMMIT}"

# 8082 is the web UI and API, 5027 is Teltonika. Other device ports are opened in compose.
EXPOSE 8082 5027

ENTRYPOINT ["/opt/traccar/jre/bin/java", "-XX:+ExitOnOutOfMemoryError"]
CMD ["-jar", "tracker-server.jar", "conf/traccar.xml"]
