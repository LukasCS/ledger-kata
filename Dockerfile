FROM maven:3.9.16-eclipse-temurin-25 AS build
WORKDIR /src
COPY pom.xml .
# Its own layer: the libraries are downloaded once, not on every change of the code.
RUN mvn -B -q -DskipTests dependency:resolve dependency:resolve-plugins
COPY src ./src
RUN mvn -B -q -DskipTests package

# The tests need a running PostgreSQL (see compose.yaml, service "tests").
FROM build AS tests
CMD ["mvn", "-B", "test"]

FROM eclipse-temurin:25-jre-alpine
RUN adduser -D -u 10001 ledger
COPY --from=build /src/target/ledger-kata.jar /app/ledger-kata.jar
USER ledger
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-jar", "/app/ledger-kata.jar"]
