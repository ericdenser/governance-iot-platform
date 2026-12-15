FROM golang:1.26-alpine AS builder

# VM MackCloud: downloads only through the authenticated proxy
ARG PROXY_ACTIVE=false
ARG PROXY_HOST=
ARG PROXY_PORT=
ARG PROXY_USER=
ARG PROXY_PASSWORD=

WORKDIR /build
COPY go.mod go.sum ./
RUN if [ "$PROXY_ACTIVE" = "true" ]; then \
      export HTTPS_PROXY="http://${PROXY_USER}:${PROXY_PASSWORD}@${PROXY_HOST}:${PROXY_PORT}" HTTP_PROXY="http://${PROXY_USER}:${PROXY_PASSWORD}@${PROXY_HOST}:${PROXY_PORT}"; \
    fi && go mod download
COPY *.go ./
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /mqtt-auth .

# No shell, no package manager; runs as uid 65532
FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=builder /mqtt-auth /mqtt-auth
EXPOSE 8093
ENTRYPOINT ["/mqtt-auth"]
