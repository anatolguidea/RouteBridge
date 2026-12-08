FROM --platform=$BUILDPLATFORM maven:3.9.11-eclipse-temurin-21@sha256:6fdc855a6ed81d288ca7ca37ac6ff5e9308b612485c0801d70b25a858c83d237 AS build
WORKDIR /src
COPY backend/pom.xml pom.xml
RUN mvn -B -ntp dependency:go-offline
COPY backend/src src
RUN mvn -B -ntp package

FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70 AS runtime
WORKDIR /app
RUN apk upgrade --no-cache \
    && mkdir -m 700 /app/proofs && chown 10001:10001 /app/proofs
COPY --from=build /src/target/routebridge-0.1.0.jar /app/routebridge.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java","-jar","/app/routebridge.jar"]
