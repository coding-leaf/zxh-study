package com.zxh.domain.job;

public record EnqueueResult(AsyncJob job, boolean created) {
}
