# Builds and runs the prototype without a local JDK or Maven.
# The build context is the prototype/ folder, because the app is built together with the json-rowmap library.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY json-rowmap/pom.xml json-rowmap/
COPY workflow-analytics-prototype/pom.xml workflow-analytics-prototype/
RUN --mount=type=cache,target=/root/.m2 mvn -q -B dependency:go-offline -DskipTests || true
COPY json-rowmap/src json-rowmap/src
COPY workflow-analytics-prototype/src workflow-analytics-prototype/src
RUN --mount=type=cache,target=/root/.m2 mvn -q -B package -DskipTests

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/workflow-analytics-prototype/target/workflow-analytics-prototype-*.jar app.jar
COPY workflow-analytics-prototype/metadata ./metadata
ENTRYPOINT ["java", "-jar", "app.jar"]
