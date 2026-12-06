package com.eric.dataaccess.telemetry;

import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import com.eric.dataaccess.web.DataAccessLimits;
import com.influxdb.client.InfluxDBClient;
import com.influxdb.client.InfluxDBClientFactory;
import com.influxdb.client.InfluxDBClientOptions;
import com.influxdb.exceptions.InfluxException;
import com.influxdb.query.FluxRecord;
import com.influxdb.query.FluxTable;

import jakarta.annotation.PreDestroy;
import okhttp3.OkHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// Runs queries with the read-only token; a few at a time so heavy reads never starve the datalogger's writes
@Component
public class InfluxReader {

    public record Metric(double value, Instant time) {}

    private static final Logger log = LoggerFactory.getLogger(InfluxReader.class);

    private final InfluxDBClient client;
    private final String org;
    private final FluxQueries queries;
    private final DataAccessLimits limits;
    private final Semaphore slots;

    @Autowired
    public InfluxReader(@Value("${influxdb.url}") String url, @Value("${influxdb.token}") String token,
                        @Value("${influxdb.org}") String org, @Value("${influxdb.bucket}") String bucket,
                        DataAccessLimits limits) {
        OkHttpClient.Builder http = new OkHttpClient.Builder()
                .connectTimeout(java.time.Duration.ofSeconds(5))
                .readTimeout(java.time.Duration.ofSeconds(30))
                .writeTimeout(java.time.Duration.ofSeconds(10))
                .callTimeout(limits.influxCallTimeout());
        this.client = InfluxDBClientFactory.create(InfluxDBClientOptions.builder()
                .url(url).authenticateToken(token.toCharArray()).org(org).bucket(bucket).okHttpClient(http).build());
        this.org = org;
        this.queries = new FluxQueries(bucket);
        this.limits = limits;
        this.slots = new Semaphore(limits.influxMaxConcurrent(), true);
    }

    @PreDestroy
    public void close() {
        client.close();
    }

    public List<FluxRecord> run(String flux) {
        boolean acquired;
        try {
            acquired = slots.tryAcquire(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable("Consulta interrompida");
        }
        if (!acquired) throw unavailable("Serviço de dados ocupado, tente de novo em instantes");
        try {
            List<FluxRecord> out = new ArrayList<>();
            for (FluxTable t : client.getQueryApi().query(flux, org)) out.addAll(t.getRecords());
            return out;
        } catch (InfluxException e) {
            if (e.status() == 401 || e.status() == 403)
                log.error("InfluxDB refused the read token (status {}); create it again with make influx-read-token and restart data-access", e.status());
            else
                log.warn("Influx query failed: {}", e.getMessage());
            throw unavailable("Banco de séries indisponível");
        } catch (UncheckedIOException e) {
            log.warn("Influx query failed: {}", e.getMessage());
            throw unavailable("Banco de séries indisponível");
        } finally {
            slots.release();
        }
    }

    public Map<String, Metric> latest(String deviceId) {
        Map<String, Metric> out = new LinkedHashMap<>();
        for (FluxRecord r : run(queries.latest(deviceId, limits.latestLookbackDays()))) {
            if (r.getField() != null && r.getValue() instanceof Number n) out.put(r.getField(), new Metric(n.doubleValue(), r.getTime()));
        }
        return out;
    }

    private static ResponseStatusException unavailable(String reason) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, reason);
    }
}
