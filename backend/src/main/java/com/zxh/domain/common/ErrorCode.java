package com.zxh.domain.common;

public enum ErrorCode {

    OK("OK", 200, "成功", false),
    BAD_REQUEST("BAD_REQUEST", 400, "请求参数不正确", false),
    VALIDATION_FAILED("VALIDATION_FAILED", 400, "输入参数校验失败", false),
    UNAUTHORIZED("AUTH_UNAUTHORIZED", 401, "未登录或登录状态已失效，请重新登录", false),
    FORBIDDEN("AUTH_FORBIDDEN", 403, "无权限执行该操作", false),
    NOT_FOUND("NOT_FOUND", 404, "请求的资源不存在", false),
    CONFLICT("CONFLICT", 409, "资源状态冲突，请刷新后重试", false),
    MATERIAL_TOO_LARGE("MATERIAL_TOO_LARGE", 413, "上传资料超过大小限制", false),
    MATERIAL_SCANNED_PDF_UNSUPPORTED("MATERIAL_SCANNED_PDF_UNSUPPORTED", 422, "暂不支持无可选中文本的扫描版 PDF，请上传可复制文本的文档", false),
    MATERIAL_UNREADABLE_OR_CORRUPTED("MATERIAL_UNREADABLE_OR_CORRUPTED", 422, "文档损坏、格式不受支持或已加密，请上传可正常打开的无密码文档", false),
    INFRA_UNAVAILABLE("INFRA_UNAVAILABLE", 503, "系统基础服务暂不可用，请稍后重试", true),
    AI_UPSTREAM_TIMEOUT("AI_UPSTREAM_TIMEOUT", 504, "智能服务响应超时，请稍后重试", true),
    AI_UPSTREAM_RATE_LIMITED("AI_UPSTREAM_RATE_LIMITED", 429, "智能服务当前请求过多，请稍后重试", true),
    AI_UPSTREAM_ERROR("AI_UPSTREAM_ERROR", 502, "智能服务暂时异常，请稍后重试", true),
    AI_CIRCUIT_OPEN("AI_CIRCUIT_OPEN", 503, "智能服务暂不可用，请稍后重试", true),
    JOB_LEASE_EXPIRED("JOB_LEASE_EXPIRED", 504, "异步任务执行超时，系统正在重试", true),
    SYS_INTERNAL_ERROR("SYS_INTERNAL_ERROR", 500, "系统内部开小差了，请稍后重试", false);

    private final String code;
    private final int httpStatus;
    private final String userMessage;
    private final boolean retryable;

    ErrorCode(String code, int httpStatus, String userMessage, boolean retryable) {
        this.code = code;
        this.httpStatus = httpStatus;
        this.userMessage = userMessage;
        this.retryable = retryable;
    }

    public String code() {
        return code;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String userMessage() {
        return userMessage;
    }

    public boolean retryable() {
        return retryable;
    }
}
