FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
# Resolve dependencies in their own layer so source edits don't re-download them.
COPY pom.xml ./
RUN mvn -B -q dependency:go-offline
COPY src ./src
# Packaged onto the classpath by pom.xml. Forgetting this line builds a jar
# that dies at boot looking for its schema.
COPY migrations ./migrations
RUN mvn -B -q package -DskipTests

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=build /src/target/idempotent-payments.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]
