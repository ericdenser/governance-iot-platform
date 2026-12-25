package com.eric.governanceApi.governanceApi.firmware.storage;

import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.eric.governanceApi.governanceApi.shared.exception.InfrastructureException;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;

import lombok.extern.slf4j.Slf4j;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;

@Service
@Slf4j
public class S3FirmwareStorageService implements FirmwareStorageService {

    // retries included: a screen waits for this answer
    private static final Duration EXISTS_LIMIT = Duration.ofSeconds(4);

    private final S3Client s3Client;
    private final S3Presigner s3Presigner;

    @Value("${minio.bucket}")
    private String bucket;

    public S3FirmwareStorageService(S3Client s3Client, S3Presigner s3Presigner) {
        this.s3Client = s3Client;
        this.s3Presigner = s3Presigner;
    }


    @Override
    public void store(String key, InputStream data, long size) {
        PutObjectRequest req = PutObjectRequest.builder()
                .bucket(bucket)
                .key(key)
                .contentLength(size)
                .contentType("application/octet-stream")
                .build();
        s3Client.putObject(req, RequestBody.fromInputStream(data, size));
        log.info("MinIO: {} gravado ({} bytes)", key, size);
    }

    @Override
    public Map<String, Instant> listAllObjects() {
        Map<String, Instant> objects = new HashMap<>();
        s3Client.listObjectsV2Paginator(ListObjectsV2Request.builder().bucket(bucket).build())
                .contents()
                .forEach(obj -> objects.put(obj.key(), obj.lastModified()));
        return objects;
    }

    @Override
    public String presignDownloadUrl(String key, Duration ttl) {
        GetObjectRequest getReq = GetObjectRequest.builder()
            .bucket(bucket)
            .key(key)
            .build();
        GetObjectPresignRequest presignReq = GetObjectPresignRequest.builder()
            .signatureDuration(ttl)
            .getObjectRequest(getReq)
            .build();
        return s3Presigner.presignGetObject(presignReq).url().toString();
    }

    @Override
    public boolean exists(String key) {
        try {
            s3Client.headObject(HeadObjectRequest.builder().bucket(bucket).key(key)
                    .overrideConfiguration(o -> o.apiCallTimeout(EXISTS_LIMIT)).build());
            return true;
        } catch (NoSuchKeyException e) {
            return false;
        } catch (S3Exception e) {
            if (e.statusCode() == 404) return false;
            throw e;
        }
    }
    

    @Override
    public void delete(String key) {
        s3Client.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key).build());
        log.info("MinIO: {} apagado", key);
    }

    @Override
    public InputStream open(String key) {
        try {
            return s3Client.getObject(GetObjectRequest.builder()
                           .bucket(bucket)
                            .key(key)
                            .build());
        } catch (NoSuchKeyException e) {
            throw new ResourceNotFoundException(ErrorCode.FIRMWARE_NOT_FOUND,
                    "Binário" + key + "not found in storage");
        } catch (SdkException e) {
            throw new InfrastructureException(ErrorCode.STORAGE_UNAVAILABLE,
                "Firmware storage unavaiable: " + e.getMessage()
            );
        }
    }
}
