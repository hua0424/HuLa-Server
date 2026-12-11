FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY src src
RUN mvn -B -ntp package

FROM eclipse-temurin:21-jre
ARG VCS_REF=unknown
LABEL org.opencontainers.image.revision="${VCS_REF}" io.huaaichat.role="all"
WORKDIR /app
COPY --from=build /build/target/aichat-server-v2.jar app.jar
USER 10001:10001
EXPOSE 8080 8081
ENTRYPOINT ["java", "-Drocketmq.client.logUseSlf4j=true", "-jar", "/app/app.jar"]
