FROM --platform=$BUILDPLATFORM debian:trixie-slim@sha256:8aa5a7bf5a1955bddbe7d74fcdd0b91ab30e74362a8b73af672b0481b35b44a0 AS build
ARG BUILDARCH
ARG TARGETARCH
RUN if [ "$BUILDARCH" != "$TARGETARCH" ]; then dpkg --add-architecture "$TARGETARCH"; fi \
    && apt-get update -qq \
    && apt-get install --no-install-recommends -y bash ca-certificates cmake curl g++ git ninja-build unzip \
    && if [ "$BUILDARCH" = "$TARGETARCH" ]; then \
         apt-get install --no-install-recommends -y zlib1g-dev libbz2-dev; \
       else \
         case "$TARGETARCH" in \
           amd64) triplet=x86-64-linux-gnu ;; \
           arm64) triplet=aarch64-linux-gnu ;; \
           *) exit 1 ;; \
         esac; \
         apt-get install --no-install-recommends -y "g++-$triplet" qemu-user \
         && mkdir /target-deps /target-debs \
         && cd /target-debs \
         && apt-get download "zlib1g-dev:$TARGETARCH" "zlib1g:$TARGETARCH" "libbz2-dev:$TARGETARCH" "libbz2-1.0:$TARGETARCH" \
         && for deb in ./*.deb; do dpkg-deb -x "$deb" /target-deps || exit 1; done \
         && rm -rf /target-debs; \
       fi \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY optimizer/native ./native
RUN bash native/build.sh

FROM cgr.dev/chainguard/wolfi-base@sha256:cc7d4006ee760d035bbfb8475cabbed324d2ee400bfce8972742a318608d31fd AS runtime
RUN apk upgrade --no-cache && apk add --no-cache libstdc++ zlib libbz2-1
WORKDIR /app
RUN --mount=type=bind,from=build,source=/out,target=/build \
    --mount=type=bind,source=optimizer/native/pack-runtime.sh,target=/tmp/pack-runtime.sh \
    sh /tmp/pack-runtime.sh
USER 10001:10001
EXPOSE 8090
ENTRYPOINT ["/app/routebridge-optimizer"]
