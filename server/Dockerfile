# Build it from the root of the repository: docker build -f server/Dockerfile .
FROM eclipse-temurin:21-jdk-noble AS build
WORKDIR /overdub
COPY . .
RUN cd server && ./gradlew :backend:installDist --no-daemon --console=plain

FROM eclipse-temurin:21-jre-noble
RUN useradd --uid 10001 --create-home overdub && mkdir /data && chown overdub /data
ENV HOST=0.0.0.0 PORT=3000 DATABASE_URL=jdbc:sqlite:/data/overdub.db
COPY --from=build /overdub/server/backend/build/install/backend /app
COPY LICENSE /app/LICENSE
COPY server/web/src/wasmJsMain/resources/barlow-license.txt /app/barlow-license.txt
USER 10001
VOLUME /data
EXPOSE 3000
CMD ["/app/bin/backend"]
