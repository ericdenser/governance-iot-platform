# Same major version as the server: pg_dump refuses a newer one
FROM postgres:15-alpine
# The base image is rebuilt less often than its packages get security fixes
RUN apk upgrade --no-cache
# It runs with the uid of whoever owns the backup folder on the host, any uid. initdb refuses one without a name,
# so the empty Postgres of the restore test is made here
RUN mkdir /work /repo && chmod 1777 /work \
    && install -d -o postgres /usr/share/pg-empty \
    && su-exec postgres initdb -D /usr/share/pg-empty -U postgres --auth=trust >/dev/null \
    && chmod -R a+rX /usr/share/pg-empty \
    && rm /usr/local/bin/gosu /usr/local/bin/su-exec
COPY --from=restic/restic:0.20.0 /usr/bin/restic /usr/local/bin/restic
COPY --from=rclone/rclone:1.76.1 /usr/local/bin/rclone /usr/local/bin/rclone
COPY --from=influxdb:2.10-alpine /usr/local/bin/influx /usr/local/bin/influx
COPY stack-backup.sh /usr/local/bin/stack-backup

USER 1000:1000
ENTRYPOINT ["stack-backup"]
CMD ["loop"]
