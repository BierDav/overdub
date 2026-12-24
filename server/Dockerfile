# From the root of the repository, after `./gradlew :backend:installDist` in `server`:
# docker build -f server/Dockerfile -t overdub-server . && server/try-image.sh overdub-server
FROM eclipse-temurin:21-jre-noble
LABEL org.opencontainers.image.source=https://github.com/BierDav/overdub \
      org.opencontainers.image.licenses=Apache-2.0
RUN useradd --uid 10001 --create-home overdub && mkdir /data && chown overdub /data
ENV HOST=0.0.0.0 PORT=3000 DATABASE_URL=jdbc:sqlite:/data/overdub.db
COPY server/backend/build/install/backend /app
COPY LICENSE /app/LICENSE
COPY server/web/src/wasmJsMain/resources/barlow-license.txt /app/barlow-license.txt
USER 10001
VOLUME /data
EXPOSE 3000
CMD ["/app/bin/backend"]
