package com.eric.governanceApi.governanceApi.shared.stream;

import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.stream.StreamListener;
import org.springframework.data.redis.stream.StreamMessageListenerContainer;
import org.springframework.data.redis.stream.StreamMessageListenerContainer.StreamReadRequest;
import org.springframework.data.redis.stream.Subscription;

import lombok.extern.slf4j.Slf4j;

@Slf4j
public final class StreamSubscriptions {

    private static final long RETRY_MS = 1000;

    private StreamSubscriptions() {}

    // receive() cancels the subscription on the first read error (a Redis outage) and never reads again
    public static Subscription subscribe(StreamMessageListenerContainer<String, MapRecord<String, String, String>> container,
                                         String stream, String group, String consumer,
                                         StreamListener<String, MapRecord<String, String, String>> listener) {
        var request = StreamReadRequest.builder(StreamOffset.create(stream, ReadOffset.lastConsumed()))
                .consumer(Consumer.from(group, consumer))
                .autoAcknowledge(false)
                .cancelOnError(e -> false)
                .errorHandler(e -> {
                    log.warn("Leitura de {} falhou, tentando de novo: {}", stream, e.getMessage());
                    pause();
                })
                .build();
        return container.register(request, listener);
    }

    private static void pause() {
        try {
            Thread.sleep(RETRY_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
