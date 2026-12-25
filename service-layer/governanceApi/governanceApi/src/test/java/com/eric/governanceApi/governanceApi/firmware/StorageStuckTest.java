package com.eric.governanceApi.governanceApi.firmware;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.eric.governanceApi.governanceApi.firmware.storage.S3Config;
import com.eric.governanceApi.governanceApi.firmware.storage.S3FirmwareStorageService;

import software.amazon.awssdk.core.exception.SdkException;

// MinIO accepting connections but never answering must not hold the Hardware screen
class StorageStuckTest {

    @Test
    void askingForAFileGivesUpInAFewSeconds() throws Exception {
        try (var stuck = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            S3Config config = new S3Config();
            ReflectionTestUtils.setField(config, "endpoint", "http://127.0.0.1:" + stuck.getLocalPort());
            ReflectionTestUtils.setField(config, "accessKey", "a");
            ReflectionTestUtils.setField(config, "secretKey", "b");
            ReflectionTestUtils.setField(config, "region", "us-east-1");
            try (var client = config.s3Client()) {
                var storage = new S3FirmwareStorageService(client, null);
                ReflectionTestUtils.setField(storage, "bucket", "firmwares");
                assertTimeoutPreemptively(Duration.ofSeconds(8),
                        () -> assertThrows(SdkException.class, () -> storage.exists("x")));
            }
        }
    }
}
