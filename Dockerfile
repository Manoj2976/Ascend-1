# ---- build ----
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
# Use Google's mirror of Maven Central: repo.maven.apache.org downloads
# during the package step repeatedly failed on Render (MojoFailure in ~7s
# per attempt), while the mirror serves identical artifacts reliably.
RUN mkdir -p /root/.m2 && printf '%s\n' \
  '<settings><mirrors><mirror>' \
  '<id>google-maven-central</id>' \
  '<name>Google Maven Central mirror</name>' \
  '<url>https://maven-central.storage-download.googleapis.com/maven2</url>' \
  '<mirrorOf>central</mirrorOf>' \
  '</mirror></mirrors></settings>' > /root/.m2/settings.xml
COPY pom.xml .
# go-offline + resolve-plugins fetch project dependencies AND every build
# plugin (declared in pom.xml) with their dependencies, so the package
# step below needs no network. Resolver retries guard transient failures.
RUN mvn -B -Daether.connector.http.retryHandler.count=5 \
      dependency:go-offline dependency:resolve-plugins
COPY src ./src
RUN mvn -B -o package -Dmaven.test.skip=true \
 || mvn -B -Daether.connector.http.retryHandler.count=5 package -Dmaven.test.skip=true \
 || mvn -B -Daether.connector.http.retryHandler.count=5 package -Dmaven.test.skip=true

# ---- run ----
FROM eclipse-temurin:21-jre
WORKDIR /app
RUN useradd --system --create-home ascend
COPY --from=build /app/target/ascend-backend.jar app.jar
USER ascend
ENV JAVA_OPTS="-XX:MaxRAMPercentage=70 -XX:+UseSerialGC -Xss512k"
EXPOSE 8080
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
