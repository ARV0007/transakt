# ---- Stage 1: build ----
FROM maven:3.10.2-eclipse-temurin-27 AS build
WORKDIR /app

COPY pom.xml .
RUN mvn dependency:go-offline -B

COPY src ./src
RUN mvn clean package -DskipTests -B

# ---- Stage 2: run ----
FROM eclipse-temurin:21-jre
WORKDIR /app
# Not root: a hole in the app should not hand over the container as well.
RUN useradd --system --no-create-home --shell /usr/sbin/nologin transakt
COPY --from=build /app/target/*.jar app.jar
USER transakt
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]