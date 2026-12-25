# Build stage
FROM golang:1.25-alpine AS builder
WORKDIR /app
COPY go.mod go.sum ./
RUN go mod download
COPY *.go ./
RUN CGO_ENABLED=0 go build -o exporter .

# Run stage
FROM alpine:3.22
COPY --from=builder /app/exporter /exporter
EXPOSE 9100
CMD ["/exporter"]
