package com.zxh.domain.material;

public record StoredObject(
        String objectKey,
        String sha256Hex,
        long sizeBytes
) {
}
