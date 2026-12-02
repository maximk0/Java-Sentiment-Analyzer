FROM eclipse-temurin:17-jdk-alpine AS builder

WORKDIR /app
COPY SentimentApp.java .

RUN javac SentimentApp.java

RUN jlink \
    --add-modules java.base,jdk.httpserver,java.management \
    --strip-debug \
    --no-man-pages \
    --no-header-files \
    --compress=2 \
    --output /opt/jre

FROM alpine:3.23

RUN apk add --no-cache libstdc++ libgcc

WORKDIR /app

COPY --from=builder /opt/jre /opt/jre
COPY --from=builder /app/*.class /app/

EXPOSE 8080

USER 10001

ENTRYPOINT ["/opt/jre/bin/java", "-Xms16m", "-Xmx64m", "-cp", "/app", "SentimentApp"]
