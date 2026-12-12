# Compose builds from source. CI supplies the output of Maven verify.
ARG JAR_SOURCE=build
FROM eclipse-temurin:21-jdk AS build
WORKDIR /workspace
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN chmod +x mvnw
COPY src/main/ src/main/
RUN --mount=type=cache,target=/root/.m2 \
    ./mvnw -B -Daether.connector.requestTimeout=60000 package && mv target/application.jar /application.jar

FROM ${JAR_SOURCE} AS artifact

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=artifact --chown=10001:10001 /application.jar application.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/application.jar"]
