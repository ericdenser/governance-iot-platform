package com.eric.governanceApi.governanceApi.error.service;

import java.time.Duration;
import org.springframework.dao.DataIntegrityViolationException;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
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
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import com.eric.governanceApi.governanceApi.error.dto.DeviceErrorDTO;
import com.fasterxml.jackson.databind.ObjectMapper;

// A database or Redis outage must not turn a device error into "poison" and drop it
@SuppressWarnings("unchecked")
class ErrorStreamConsumerTest {

    private static final String PAYLOAD = "{\"device_id\":\"dev-1\",\"error_code\":\"3\",\"resolved\":false}";

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final StreamOperations<String, Object, Object> streams = mock(StreamOperations.class);
    private final ErrorDispatcherService dispatcher = mock(ErrorDispatcherService.class);
    private ErrorStreamConsumer consumer;

    private final MapRecord<String, String, String> record = StreamRecords.newRecord()
            .in("stream:error").withId(RecordId.of("1-0")).ofMap(Map.of("payload", PAYLOAD));

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForStream()).thenReturn(streams);
        consumer = new ErrorStreamConsumer(mock(RedisConnectionFactory.class), redis, dispatcher,
                new ObjectMapper().findAndRegisterModules(), "0", 1);
    }

    @Test
    void databaseDownRetriesTheSameErrorUntilItIsSaved() {
        when(values.get("dedupe:error:1-0")).thenReturn(null);
        doThrow(new DataAccessResourceFailureException("db down"))
                .doThrow(new DataAccessResourceFailureException("db down"))
                .doNothing().when(dispatcher).dispatch(any(DeviceErrorDTO.class));

        consumer.handleRecord(record);

        verify(dispatcher, times(3)).dispatch(any(DeviceErrorDTO.class));
        verify(streams).acknowledge(eq("errorhandler-group"), eq(record));
    }

    @Test
    void redisDownBeforeTheCheckWaitsInsteadOfLeavingItToThePel() {
        when(values.get("dedupe:error:1-0"))
                .thenThrow(new RedisConnectionFailureException("redis down"))
                .thenReturn(null);
        doNothing().when(dispatcher).dispatch(any(DeviceErrorDTO.class));

        consumer.handleRecord(record);

        verify(dispatcher, times(1)).dispatch(any(DeviceErrorDTO.class));
        verify(streams).acknowledge(eq("errorhandler-group"), eq(record));
    }

    @Test
    void anErrorAlreadySavedIsOnlyAcknowledged() {
        when(values.get("dedupe:error:1-0")).thenReturn("1");

        consumer.handleRecord(record);

        verify(dispatcher, never()).dispatch(any(DeviceErrorDTO.class));
        verify(streams).acknowledge(eq("errorhandler-group"), eq(record));
    }

    @Test
    void savedErrorIsMarkedSoARedeliveryDoesNotSaveItTwice() {
        when(values.get("dedupe:error:1-0")).thenReturn(null);

        consumer.handleRecord(record);

        verify(values).set(eq("dedupe:error:1-0"), anyString(), any(java.time.Duration.class));
        verify(streams).acknowledge(eq("errorhandler-group"), eq(record));
    }

    // A value the database refuses is not an outage: waiting for it would stop every later error
    @Test
    void anErrorTheDatabaseRefusesDoesNotHoldTheOthers() {
        when(values.get("dedupe:error:1-0")).thenReturn(null);
        doThrow(new DataIntegrityViolationException("value too long")).when(dispatcher).dispatch(any(DeviceErrorDTO.class));

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> consumer.handleRecord(record));

        verify(streams, never()).acknowledge(anyString(), any(MapRecord.class));
    }

    @Test
    void unexpectedFailureIsLeftInThePel() {
        when(values.get("dedupe:error:1-0")).thenReturn(null);
        doThrow(new IllegalStateException("bug")).when(dispatcher).dispatch(any(DeviceErrorDTO.class));

        consumer.handleRecord(record);

        verify(dispatcher, times(1)).dispatch(any(DeviceErrorDTO.class));
        verify(streams, never()).acknowledge(anyString(), any(MapRecord.class));
    }
}
