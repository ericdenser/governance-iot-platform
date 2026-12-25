package com.eric.agentmqtt.service;

import com.eric.agentmqtt.model.AgentBroadcastRequest;
import com.eric.agentmqtt.model.DeviceCommandMessage;
import com.eric.agentmqtt.model.AgentBroadcastResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.eclipse.paho.client.mqttv3.MqttException;

@Slf4j
@Service
public class AgentBroadcastService {

    private final MqttAgent mqttAgent;
    private final ObjectMapper objectMapper;
    private final ScheduledExecutorService waveScheduler = Executors.newSingleThreadScheduledExecutor();

    // Above threshold broadcast is divided in waves to not overload broker/MinIO
    @Value("${broadcast.wave-threshold:100}")
    private int waveThreshold;

    @Value("${broadcast.wave-size:50}")
    private int waveSize;

    @Value("${broadcast.wave-interval-ms:10000}")
    private long waveIntervalMs;

    public AgentBroadcastService(MqttAgent mqttAgent, ObjectMapper objectMapper) {
        this.mqttAgent = mqttAgent;
        this.objectMapper = objectMapper;
    }

    public AgentBroadcastResult broadcast(AgentBroadcastRequest request) {
        List<String> targets = request.targetDevices();
        MDC.put("cmd", request.command());

        if (targets.size() <= waveThreshold) {
            List<String> published = new ArrayList<>();
            List<String> failed    = new ArrayList<>();
            publishWave(request, targets, published, failed);

            log.info("Comando {} publicado para {} device(s), {} com falha", request.command(), published.size(), failed.size());

            return new AgentBroadcastResult(request.command(), published, failed);
        }

        // Rollout em waves: First wave synchronous (feedback real pro govApi), demais agendadas.
        // Fail on async wave -> device stays as COMMAND_PENDING, timeout at govApi
        List<List<String>> waves = partition(targets, waveSize);
        List<String> published = new ArrayList<>();
        List<String> failed    = new ArrayList<>();

        publishWave(request, waves.get(0), published, failed);

        for (int i = 1; i < waves.size(); i++) {
            List<String> wave = waves.get(i);
            int waveNum = i + 1;
            int totalWaves = waves.size();
            // the later waves run on another thread and keep the id of the request
            Map<String, String> context = MDC.getCopyOfContextMap();
            waveScheduler.schedule(() -> {
                MDC.setContextMap(context);
                List<String> ok  = new ArrayList<>();
                List<String> nok = new ArrayList<>();
                publishWave(request, wave, ok, nok);
                log.info("Comando {}, onda {} de {}: publicado para {} device(s), {} com falha",
                         request.command(), waveNum, totalWaves, ok.size(), nok.size());
                MDC.clear();
            }, (long) i * waveIntervalMs, TimeUnit.MILLISECONDS);
            published.addAll(wave);  // aceitos: publicação agendada
        }

        log.info("Comando {} dividido em {} ondas de até {} devices a cada {}s; onda 1: {} publicado(s), {} com falha",
                 request.command(), waves.size(), waveSize, waveIntervalMs / 1000,
                 published.size() - (targets.size() - waves.get(0).size()), failed.size());

        return new AgentBroadcastResult(request.command(), published, failed);
    }

    private void publishWave(AgentBroadcastRequest request, List<String> wave,
                             List<String> published, List<String> failed) {
        for (String targetDev : wave) {
            MDC.put("device", targetDev);
            String topic = "commands/" + targetDev;
            DeviceCommandMessage message = new DeviceCommandMessage(
                request.command(), request.payload(), targetDev
            );
            try {
                String json = objectMapper.writeValueAsString(message);
                mqttAgent.publish(topic, json, 1, false);
                published.add(targetDev);
            } catch (Exception e) {
                // an outage is one line; anything else is a bug and keeps its stack trace
                boolean outage = e instanceof IllegalStateException || e.getCause() instanceof MqttException;
                log.error("Comando não publicado no broker: {}", e.getMessage(), outage ? null : e);
                failed.add(targetDev);
            }
        }
        MDC.remove("device");
    }

    private static List<List<String>> partition(List<String> list, int size) {
        List<List<String>> parts = new ArrayList<>();
        for (int i = 0; i < list.size(); i += size) {
            parts.add(list.subList(i, Math.min(i + size, list.size())));
        }
        return parts;
    }

    @PreDestroy
    void shutdown() {
        waveScheduler.shutdown();
    }
}
