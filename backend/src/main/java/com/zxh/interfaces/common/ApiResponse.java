package com.zxh.interfaces.common;

import com.zxh.domain.common.ErrorCode;
import org.slf4j.MDC;

public record ApiResponse<T>(
        String code,
        String message,
        T data,
        String traceId
) {
    public static final String TRACE_ID_MDC_KEY = "traceId";

    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(
                ErrorCode.OK.code(),
                ErrorCode.OK.userMessage(),
                data,
                currentTraceId()
        );
    }

    public static ApiResponse<Void> ok() {
        return ok(null);
    }

    public static ApiResponse<Void> error(ErrorCode errorCode) {
        return error(errorCode, errorCode.userMessage());
    }

    public static ApiResponse<Void> error(ErrorCode errorCode, String userMessage) {
        String safeMessage = (userMessage == null || userMessage.isBlank())
                ? errorCode.userMessage()
                : userMessage;
        return new ApiResponse<>(
                errorCode.code(),
                safeMessage,
                null,
                currentTraceId()
        );
    }

    public static String currentTraceId() {
        return MDC.get(TRACE_ID_MDC_KEY);
    }
}
