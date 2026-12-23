# Stage 1: build the Spring Boot application
FROM maven:3.9.6-eclipse-temurin-21 AS build
WORKDIR /app

# Dependencies resolve in their own layer, so a source-only change does not
# re-download the world on every image build. core is this build's own module,
# not yet built, so it is left out of the download.
COPY pom.xml .
COPY core/pom.xml core/
COPY server/pom.xml server/
COPY cli/pom.xml cli/
RUN mvn -B -pl server -am dependency:go-offline -DexcludeGroupIds=com.promptscanner

# Only the server is built: the image is the web API
COPY core/src core/src
COPY server/src server/src
RUN mvn -B -pl server -am clean package -DskipTests

# Stage 2: runtime with Tesseract for the OCR fallback
FROM eclipse-temurin:21-jre-jammy
WORKDIR /app

RUN apt-get update && apt-get install -y --no-install-recommends \
    tesseract-ocr \
    tesseract-ocr-eng \
    && rm -rf /var/lib/apt/lists/*

# The service parses hostile PDFs by design, so the process that does it should
# not be root. It writes nothing outside the JVM's temp dir.
RUN useradd --system --create-home --shell /usr/sbin/nologin scanner

# Wildcard so a version bump in pom.xml doesn't silently break the copy.
COPY --from=build /app/server/target/server-*.jar app.jar

USER scanner

# Without this, OCR cannot find its language data and libtesseract segfaults,
# which takes the whole server down on the first scanned PDF.
ENV TESSDATA_PREFIX=/usr/share/tesseract-ocr/4.00/tessdata

EXPOSE 8080
# The JVM's default heap is a quarter of the container's memory, too little for
# several scans at once. The rest is left for Tesseract and other native memory.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=60", "-jar", "app.jar"]
