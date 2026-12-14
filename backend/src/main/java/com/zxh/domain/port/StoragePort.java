package com.zxh.domain.port;

import com.zxh.domain.material.StoredObject;

import java.io.InputStream;
import java.util.Optional;

public interface StoragePort {

    StoredObject storeStreamWithSha256(String objectKey, InputStream content, long maxAllowedBytes);

    InputStream openStream(String objectKey);

    boolean exists(String objectKey);

    void writeText(String objectKey, String textContent);

    Optional<String> readText(String objectKey);

    void deleteQuietly(String objectKey);
}
