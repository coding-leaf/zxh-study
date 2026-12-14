package com.zxh.domain.port;

import java.time.Duration;

public interface UploadDedupLockPort {

    boolean tryAcquire(String dedupKey, Duration ttl);

    void releaseQuietly(String dedupKey);
}
