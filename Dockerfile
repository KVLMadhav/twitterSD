# Stage 1: compile and build one runnable jar.
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build
COPY pom.xml .
COPY src src
RUN mvn -B -q package

# Stage 2: only a Java runtime and the jar. No Maven, no source code.
FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /build/target/twitter.jar /app/twitter.jar
# Do not run as root inside the container.
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/twitter.jar"]
