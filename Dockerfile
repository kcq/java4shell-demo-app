FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY src src
RUN mvn -B package

FROM eclipse-temurin:25.0.5_8-jdk-jammy
WORKDIR /app
COPY --from=build /src/target/classes ./classes
COPY --from=build /src/target/dependency ./lib
EXPOSE 8080
ENTRYPOINT ["java", "-cp", "classes:lib/*", "Demo"]
