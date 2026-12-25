package com.eric.eventhandler.event_handler.service;

import java.time.Duration;
import org.springframework.dao.DataIntegrityViolationException;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.eric.eventhandler.event_handler.repository.EventLogRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

// The database or Redis of the event-handler going down must not turn a status into "poison" and drop it
class StatusStreamConsumerTest {

    final EventLogRepository repo = mock(EventLogRepository.class);
    final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    final StreamOperations<String, Object, Object> stream = mock(StreamOperations.class);
    final EventManagerService manager = mock(EventManagerService.class);
    StatusStreamConsumer consumer;

    static final MapRecord<String, String, String> STATUS = StreamRecords.newRecord().in("stream:status")
            .withId(RecordId.of("1000-0"))
            .ofMap(Map.of("payload", "{\"deviceId\":\"d1\",\"status\":\"8\"}"));

    @BeforeEach
    void setUp() {
        when(redis.opsForStream()).thenReturn(stream);
        consumer = new StatusStreamConsumer(repo, mock(RedisConnectionFactory.class), redis, manager, new ObjectMapper(), "0", 1);
    }

    @Test
    void infrastructureFailureIsRetriedInPlaceUntilItWorks() {
        doThrow(new DataAccessResourceFailureException("db down"))
            .doThrow(new DataAccessResourceFailureException("db down"))
            .doNothing().when(manager).handleStatus(any(), anyString());

        consumer.handleRecord(STATUS);

        verify(manager, times(3)).handleStatus(any(), eq("1000-0"));
        verify(stream).acknowledge(eq("eventhandler-group"), eq(STATUS));
    }

    @Test
    void databaseDownWhileCheckingForRepeatsIsRetried() {
        when(repo.existsBySourceMessageId("1000-0"))
            .thenThrow(new DataAccessResourceFailureException("db down")).thenReturn(false);

        consumer.handleRecord(STATUS);

        verify(manager).handleStatus(any(), eq("1000-0"));
        verify(stream).acknowledge(eq("eventhandler-group"), eq(STATUS));
    }

    // A value the database refuses is not an outage: waiting for it would stop the status of every device
    @Test
    void aStatusTheDatabaseRefusesDoesNotHoldTheOthers() {
        doThrow(new DataIntegrityViolationException("value too long")).when(manager).handleStatus(any(), anyString());

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> consumer.handleRecord(STATUS));

        verify(stream, never()).acknowledge(anyString(), any(MapRecord.class));
    }

    // A bug is not retried forever: the message stays in the PEL for the sweep
    @Test
    void unexpectedErrorIsLeftForTheSweep() {
        doThrow(new IllegalStateException("bug")).when(manager).handleStatus(any(), anyString());

        consumer.handleRecord(STATUS);

        verify(manager, times(1)).handleStatus(any(), anyString());
        verify(stream, never()).acknowledge(anyString(), any(MapRecord.class));
    }
}
