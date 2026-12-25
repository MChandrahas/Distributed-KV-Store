# Build stage
FROM gradle:8.5-jdk17 AS builder
WORKDIR /app
COPY . .
RUN gradle --no-daemon installDist

# Run stage
FROM eclipse-temurin:17-jre-alpine
WORKDIR /app
COPY --from=builder /app/app/build/install/app .

# 9090: gRPC for clients and other nodes. 8080: JSON status page.
EXPOSE 9090 8080

CMD ["./bin/app"]
