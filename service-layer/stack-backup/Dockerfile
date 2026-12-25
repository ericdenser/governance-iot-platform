FROM influxdb:2.7-alpine AS influx

# Downloads happen in this stage only, so the proxy password never reaches the final image
FROM alpine:3.23 AS tools
ARG PROXY_ACTIVE=false
ARG PROXY_HOST=
ARG PROXY_PORT=
ARG PROXY_USER=
ARG PROXY_PASSWORD=
RUN if [ "$PROXY_ACTIVE" = "true" ]; then \
      export HTTPS_PROXY="http://${PROXY_USER}:${PROXY_PASSWORD}@${PROXY_HOST}:${PROXY_PORT}" HTTP_PROXY="http://${PROXY_USER}:${PROXY_PASSWORD}@${PROXY_HOST}:${PROXY_PORT}"; \
    fi && apk add --no-cache restic rclone

# Same major version as the server: pg_dump refuses a newer one
FROM postgres:15-alpine
# Same uid as whoever owns the backup folder on the host
ARG BACKUP_UID=1000
RUN { getent passwd "$BACKUP_UID" >/dev/null || adduser -D -H -u "$BACKUP_UID" backup; } \
    && mkdir /work /repo && chown "$BACKUP_UID" /work /repo
COPY --from=tools /usr/bin/restic /usr/bin/rclone /usr/local/bin/
COPY --from=influx /usr/local/bin/influx /usr/local/bin/influx
COPY stack-backup.sh /usr/local/bin/stack-backup

USER $BACKUP_UID
ENTRYPOINT ["stack-backup"]
CMD ["loop"]
