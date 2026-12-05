FROM maven:3.9.11-eclipse-temurin-21@sha256:6fdc855a6ed81d288ca7ca37ac6ff5e9308b612485c0801d70b25a858c83d237 AS build
WORKDIR /src
COPY backend/pom.xml pom.xml
RUN mvn -B -ntp dependency:go-offline
COPY backend/src src
RUN mvn -B -ntp package

FROM eclipse-temurin:21-jre@sha256:6685f53f44eb3e4878625c6995e05384066e9d400df2eb18fcc7888740492ec7
WORKDIR /app
# The container starts Java directly and does not use the base image supervisor.
RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get -y --with-new-pkgs --no-install-recommends upgrade \
    && rm -rf /var/lib/apt/lists/* \
    && rm -f /usr/bin/pebble \
    && mkdir /app/proofs && chown 10001:10001 /app/proofs
COPY --from=build /src/target/routebridge-0.1.0.jar /app/routebridge.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java","-jar","/app/routebridge.jar"]
