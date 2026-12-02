FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY . .
# Leaves the Android modules out, so that no Android SDK is needed to build the server.
ENV KITHLINE_SERVER_ONLY=true
RUN ./gradlew --no-daemon :server:installDist

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 kithline && mkdir /data && chown kithline /data
COPY --from=build /src/server/build/install/kithline-server /app
USER kithline
ENV KITHLINE_DATA_DIR=/data
EXPOSE 8443
VOLUME /data
ENTRYPOINT ["/app/bin/kithline-server"]
