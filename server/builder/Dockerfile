FROM eclipse-temurin:21-jdk
RUN apt-get update && apt-get install -y --no-install-recommends curl zstd jq ca-certificates && rm -rf /var/lib/apt/lists/*
COPY build-photon.sh /build-photon.sh
RUN chmod +x /build-photon.sh
ENTRYPOINT ["/build-photon.sh"]
