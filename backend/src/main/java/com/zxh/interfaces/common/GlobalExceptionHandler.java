package com.zxh.interfaces.common;

import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.stream.Collectors;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(BizException.class)
    public ResponseEntity<ApiResponse<Void>> handleBizException(BizException ex) {
        ErrorCode errorCode = ex.errorCode();
        if (errorCode.httpStatus() >= 500) {
            log.error(
                    "Business 5xx exception [code={}, status={}, retryable={}, detail={}]",
                    errorCode.code(),
                    errorCode.httpStatus(),
                    errorCode.retryable(),
                    ex.detailMessage(),
                    ex
            );
        } else {
            log.warn(
                    "Business 4xx exception [code={}, status={}, retryable={}, detail={}]",
                    errorCode.code(),
                    errorCode.httpStatus(),
                    errorCode.retryable(),
                    ex.detailMessage()
            );
        }
        return ResponseEntity
                .status(errorCode.httpStatus())
                .body(ApiResponse.error(errorCode, ex.userMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodArgumentNotValid(MethodArgumentNotValidException ex) {
        String fieldSummary = ex.getBindingResult().getFieldErrors().stream()
                .map(err -> err.getField() + ": " + err.getDefaultMessage())
                .collect(Collectors.joining("; "));
        log.warn("Validation failed [fields={}]", fieldSummary);
        return ResponseEntity
                .status(ErrorCode.VALIDATION_FAILED.httpStatus())
                .body(ApiResponse.error(ErrorCode.VALIDATION_FAILED));
    }

    @ExceptionHandler({
            ConstraintViolationException.class,
            HandlerMethodValidationException.class
    })
    public ResponseEntity<ApiResponse<Void>> handleConstraintValidation(Exception ex) {
        log.warn("Request constraint validation failed: {}", ex.getMessage());
        return ResponseEntity
                .status(ErrorCode.VALIDATION_FAILED.httpStatus())
                .body(ApiResponse.error(ErrorCode.VALIDATION_FAILED));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleMaxUploadSizeExceeded(MaxUploadSizeExceededException ex) {
        log.warn("Uploaded file exceeded servlet multipart size limit: {}", ex.getMessage());
        return ResponseEntity
                .status(ErrorCode.MATERIAL_TOO_LARGE.httpStatus())
                .body(ApiResponse.error(ErrorCode.MATERIAL_TOO_LARGE));
    }

    @ExceptionHandler({
            MissingServletRequestParameterException.class,
            MissingServletRequestPartException.class,
            MethodArgumentTypeMismatchException.class,
            HttpMessageNotReadableException.class,
            MultipartException.class
    })
    public ResponseEntity<ApiResponse<Void>> handleBadRequest(Exception ex) {
        if (containsMaxUploadSizeCause(ex)) {
            log.warn("Multipart upload exceeded size limit: {}", ex.getMessage());
            return ResponseEntity
                    .status(ErrorCode.MATERIAL_TOO_LARGE.httpStatus())
                    .body(ApiResponse.error(ErrorCode.MATERIAL_TOO_LARGE));
        }
        log.warn("Malformed request [type={}, detail={}]", ex.getClass().getSimpleName(), ex.getMessage());
        return ResponseEntity
                .status(ErrorCode.BAD_REQUEST.httpStatus())
                .body(ApiResponse.error(ErrorCode.BAD_REQUEST));
    }

    private static boolean containsMaxUploadSizeCause(Throwable ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            if (cursor instanceof MaxUploadSizeExceededException) {
                return true;
            }
            String className = cursor.getClass().getSimpleName();
            if (className.contains("FileSizeLimitExceeded") || className.contains("SizeLimitExceeded")) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNotFound(NoResourceFoundException ex) {
        log.warn("Resource not found: {}", ex.getResourcePath());
        return ResponseEntity
                .status(ErrorCode.NOT_FOUND.httpStatus())
                .body(ApiResponse.error(ErrorCode.NOT_FOUND));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnhandledException(Exception ex) {
        log.error("Unhandled internal server error", ex);
        return ResponseEntity
                .status(ErrorCode.SYS_INTERNAL_ERROR.httpStatus())
                .body(ApiResponse.error(ErrorCode.SYS_INTERNAL_ERROR));
    }
}
