FROM --platform=$BUILDPLATFORM node:24.23.0-bookworm-slim@sha256:f3690d9da7fcdea20facb2f14f08cbd0f6e442164d8b4bae44f11e850597b48f AS build
WORKDIR /src
COPY web/package.json web/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY web/ .
ARG VITE_MAP_STYLE_URL
ARG VITE_DEMO_LOGIN=false
RUN npm run build && chmod -R a+rX dist

FROM nginx:1.30.8-alpine@sha256:8eb04fe3b385090e9aa02961f77398ad09b6bf33ab07f6669a5bb7acce22c0d3 AS runtime
RUN apk upgrade --no-cache
ENV RB_INGRESS_PROXY_IP=127.0.0.1 NGINX_ENVSUBST_FILTER=^RB_INGRESS_PROXY_IP$
COPY infra/nginx.conf /etc/nginx/templates/default.conf.template
COPY --from=build /src/dist /usr/share/nginx/html
EXPOSE 8080
