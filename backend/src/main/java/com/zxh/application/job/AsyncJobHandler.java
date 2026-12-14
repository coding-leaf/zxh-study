package com.zxh.application.job;

import com.zxh.domain.job.AsyncJob;
import com.zxh.domain.job.JobType;

public interface AsyncJobHandler {

    JobType supportedType();

    void handle(AsyncJob job);

    default void onDeadLetter(AsyncJob job, String errorCode, String errorMessage) {
    }
}
