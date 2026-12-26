FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY src/main src/main
RUN mvn -q -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/target/app.jar .
COPY --from=build /src/target/lib lib
COPY db db
USER 10001
ENTRYPOINT ["java","-cp","app.jar:lib/*","tomato.Main"]
