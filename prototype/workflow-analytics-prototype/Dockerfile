# Builds and runs the prototype without a local JDK or Maven.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN --mount=type=cache,target=/root/.m2 mvn -q -B dependency:go-offline -DskipTests || true
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -q -B package -DskipTests

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/target/workflow-analytics-prototype-*.jar app.jar
COPY metadata ./metadata
ENTRYPOINT ["java", "-jar", "app.jar"]
