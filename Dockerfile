# syntax=docker/dockerfile:1
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /app

COPY pom.xml .
RUN mvn -B dependency:go-offline

COPY src ./src
RUN mvn -B package -DskipTests

FROM eclipse-temurin:17-jre-alpine
WORKDIR /app

COPY --from=build /app/target/evora-1.0.0.jar /app/evora.jar
COPY --from=build /app/target/libs /app/libs

EXPOSE 8080
ENTRYPOINT ["java", "-cp", "/app/evora.jar:/app/libs/*", "com.evora.EvoraApplication"]
