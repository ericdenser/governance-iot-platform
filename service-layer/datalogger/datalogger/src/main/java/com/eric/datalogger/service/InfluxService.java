package com.eric.datalogger.service;

import com.eric.datalogger.model.TelemetryDTO;
import com.influxdb.client.InfluxDBClient;
import com.influxdb.client.InfluxDBClientFactory;
import com.influxdb.client.WriteApiBlocking;
import com.influxdb.client.domain.WritePrecision;
import com.influxdb.client.write.Point;
import com.influxdb.exceptions.InfluxException;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Service
public class InfluxService {

    private static final Logger log = LoggerFactory.getLogger(InfluxService.class);

    @Value("${influxdb.url}")
    private String url;

    @Value("${influxdb.token}")
    private String token;

    @Value("${influxdb.org}")
    private String org;

    @Value("${influxdb.bucket}")
    private String bucket;

    private InfluxDBClient influxDBClient;
    private WriteApiBlocking writeApi;

    @PostConstruct
    public void init() {
        influxDBClient = InfluxDBClientFactory.create(url, token.toCharArray(), org, bucket);
        writeApi = influxDBClient.getWriteApiBlocking();
    }

    @PreDestroy
    public void close() {
        if (influxDBClient != null) influxDBClient.close();
    }

    // -------------------------------------------------------------------------
    //  Write
    // -------------------------------------------------------------------------

 
    public void writeTelemetryBatch(List<TelemetryDTO> dtos) {
        if (dtos == null || dtos.isEmpty()) return;

        Instant now = Instant.now();
        List<Point> points = new ArrayList<>(dtos.size());
        for (TelemetryDTO dto : dtos) {
            Point point = toPoint(dto, now);
            if (point != null) points.add(point);
        }
        if (points.isEmpty()) return;

        try {
            writeApi.writePoints(points);
        } catch (InfluxException e) {
            // 400/422 = ponto invalido (ex: conflito de tipo de field). O resto
            // (0 = sem conexao, 5xx, 401/403) e o Influx indisponivel.
            if (e.status() == 400 || e.status() == 422) throw e;
            throw new InfluxUnavailableException("Influx indisponivel (status " + e.status() + "): " + e.getMessage(), e);
        }
    }

    // One point per message; null when it carries no readings
    static Point toPoint(TelemetryDTO dto, Instant now) {
        if (dto.readings() == null || dto.readings().isEmpty()) return null;
        Point point = Point.measurement("telemetry")
            .addTag("device_id", dto.deviceId())
            .time(sanitizeTimestamp(dto.deviceTimestamp(), now), WritePrecision.NS);
        dto.readings().forEach((key, value) -> point.addField(key, value));
        // A field, not a tag: a tag would split the device's series and duplicate rows in aggregations
        if ("server".equals(dto.timeSource())) point.addField("time_source", "server");
        return point;
    }

    // ESP sem SNTP manda deviceTimestamp = uptime desde epoch 0 (pontos vão pra
    // 1970, quebram Data Explorer e "last seen"). Aceita só ts dentro de janela
    // sã; fora dela, usa o tempo do datalogger.
    private static final Instant MIN_VALID_TS = Instant.parse("2020-01-01T00:00:00Z");

    private static Instant sanitizeTimestamp(Instant deviceTs, Instant now) {
        if (deviceTs == null) return now;
        if (deviceTs.isBefore(MIN_VALID_TS)) return now;
        if (deviceTs.isAfter(now.plusSeconds(3600))) return now;
        return deviceTs;
    }

    // ping nao usa token: a busca do bucket confirma tambem token e bucket
    public boolean isUp() {
        try {
            return Boolean.TRUE.equals(influxDBClient.ping())
                && influxDBClient.getBucketsApi().findBucketByName(bucket) != null;
        } catch (Exception e) {
            return false;
        }
    }
}
