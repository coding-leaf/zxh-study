package com.zxh.domain.common;

import java.util.Objects;

public class BizException extends RuntimeException {

    private final ErrorCode errorCode;
    private final String userMessage;
    private final String detailMessage;

    public BizException(ErrorCode errorCode) {
        this(errorCode, null, null, null);
    }

    public BizException(ErrorCode errorCode, String detailMessage) {
        this(errorCode, null, detailMessage, null);
    }

    public BizException(ErrorCode errorCode, String userMessage, String detailMessage) {
        this(errorCode, userMessage, detailMessage, null);
    }

    public BizException(ErrorCode errorCode, String userMessage, String detailMessage, Throwable cause) {
        super(formatInternalMessage(errorCode, userMessage, detailMessage), cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
        this.userMessage = (userMessage == null || userMessage.isBlank())
                ? errorCode.userMessage()
                : userMessage;
        this.detailMessage = detailMessage;
    }

    private static String formatInternalMessage(ErrorCode errorCode, String userMessage, String detailMessage) {
        String code = errorCode != null ? errorCode.code() : "UNKNOWN";
        if (detailMessage != null && !detailMessage.isBlank()) {
            return "[" + code + "] " + detailMessage;
        }
        if (userMessage != null && !userMessage.isBlank()) {
            return "[" + code + "] " + userMessage;
        }
        return "[" + code + "] " + (errorCode != null ? errorCode.userMessage() : "");
    }

    public ErrorCode errorCode() {
        return errorCode;
    }

    public String userMessage() {
        return userMessage;
    }

    public String detailMessage() {
        return detailMessage;
    }
}
