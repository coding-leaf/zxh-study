package com.zxh.interfaces;

import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.common.NodeRef;
import com.zxh.domain.common.NodeType;
import com.zxh.interfaces.common.ApiResponse;
import com.zxh.interfaces.common.GlobalExceptionHandler;
import com.zxh.interfaces.common.TraceIdFilter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = ErrorHandlingAndTraceTest.DummyErrorController.class)
@Import({
        GlobalExceptionHandler.class,
        TraceIdFilter.class,
        ErrorHandlingAndTraceTest.DummyErrorController.class
})
class ErrorHandlingAndTraceTest {

    private static final String SECRET_4XX_DETAIL = "INTERNAL_PDF_PATH=/srv/secret/exam-2026.pdf;ocr_token=sk-live-secret";
    private static final String SECRET_5XX_DETAIL = "INTERNAL_PG_HOST=10.10.0.8:5432;db_user=zxh_admin";
    private static final String SECRET_RAW_MESSAGE = "RAW_SQL_EXCEPTION_PASSWORD_LEAK_XYZ987";

    private final MockMvc mockMvc;

    @Autowired
    ErrorHandlingAndTraceTest(MockMvc mockMvc) {
        this.mockMvc = mockMvc;
    }

    @Test
    void shouldPropagateProvidedTraceIdAndClearMdcOnSuccess() throws Exception {
        String traceId = "trace-client-20261213-ok";

        mockMvc.perform(get("/test/errors/ok")
                        .header(TraceIdFilter.TRACE_ID_HEADER, traceId))
                .andExpect(status().isOk())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, traceId))
                .andExpect(jsonPath("$.code").value(ErrorCode.OK.code()))
                .andExpect(jsonPath("$.message").value(ErrorCode.OK.userMessage()))
                .andExpect(jsonPath("$.data").value("pong"))
                .andExpect(jsonPath("$.traceId").value(traceId));

        assertThat(MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY)).isNull();
    }

    @Test
    void shouldGenerate32HexTraceIdWhenMissing() throws Exception {
        MvcResult result = mockMvc.perform(get("/test/errors/ok"))
                .andExpect(status().isOk())
                .andExpect(header().exists(TraceIdFilter.TRACE_ID_HEADER))
                .andReturn();

        String headerTraceId = result.getResponse().getHeader(TraceIdFilter.TRACE_ID_HEADER);
        assertThat(headerTraceId).matches("^[a-f0-9]{32}$");
        assertThat(result.getResponse().getContentAsString()).contains("\"traceId\":\"" + headerTraceId + "\"");
        assertThat(MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY)).isNull();
    }

    @Test
    void shouldReturn4xxBizExceptionWithoutLeakingDetailMessage() throws Exception {
        String traceId = "trace-422-biz-check";

        MvcResult result = mockMvc.perform(get("/test/errors/biz-4xx")
                        .header(TraceIdFilter.TRACE_ID_HEADER, traceId))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, traceId))
                .andExpect(jsonPath("$.code").value(ErrorCode.MATERIAL_SCANNED_PDF_UNSUPPORTED.code()))
                .andExpect(jsonPath("$.message").value(ErrorCode.MATERIAL_SCANNED_PDF_UNSUPPORTED.userMessage()))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.traceId").value(traceId))
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body).doesNotContain(SECRET_4XX_DETAIL);
        assertThat(body).doesNotContain("sk-live-secret");
        assertThat(MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY)).isNull();
    }

    @Test
    void shouldReturn5xxBizExceptionWithoutLeakingDetailMessage() throws Exception {
        String traceId = "trace-503-biz-check";

        MvcResult result = mockMvc.perform(get("/test/errors/biz-5xx")
                        .header(TraceIdFilter.TRACE_ID_HEADER, traceId))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, traceId))
                .andExpect(jsonPath("$.code").value(ErrorCode.INFRA_UNAVAILABLE.code()))
                .andExpect(jsonPath("$.message").value(ErrorCode.INFRA_UNAVAILABLE.userMessage()))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.traceId").value(traceId))
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body).doesNotContain(SECRET_5XX_DETAIL);
        assertThat(body).doesNotContain("10.10.0.8");
        assertThat(MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY)).isNull();
    }

    @Test
    void shouldReturn500SafeResponseOnUnhandledRuntimeException() throws Exception {
        String traceId = "trace-500-raw-check";

        MvcResult result = mockMvc.perform(get("/test/errors/raw-500")
                        .header(TraceIdFilter.TRACE_ID_HEADER, traceId))
                .andExpect(status().isInternalServerError())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, traceId))
                .andExpect(jsonPath("$.code").value(ErrorCode.SYS_INTERNAL_ERROR.code()))
                .andExpect(jsonPath("$.message").value(ErrorCode.SYS_INTERNAL_ERROR.userMessage()))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.traceId").value(traceId))
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body).doesNotContain(SECRET_RAW_MESSAGE);
        assertThat(body).doesNotContain("RuntimeException");
        assertThat(MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY)).isNull();
    }

    @Test
    void shouldReturn400OnValidationFailure() throws Exception {
        String traceId = "trace-400-validation-check";

        mockMvc.perform(post("/test/errors/validate")
                        .header(TraceIdFilter.TRACE_ID_HEADER, traceId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, traceId))
                .andExpect(jsonPath("$.code").value(ErrorCode.VALIDATION_FAILED.code()))
                .andExpect(jsonPath("$.message").value(ErrorCode.VALIDATION_FAILED.userMessage()))
                .andExpect(jsonPath("$.traceId").value(traceId));

        assertThat(MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY)).isNull();
    }

    @Test
    void shouldEnforceDomainValueObjectAndErrorCodeContracts() {
        NodeRef ref = new NodeRef(NodeType.COURSE_NODE, 42L);
        assertThat(ref.type()).isEqualTo(NodeType.COURSE_NODE);
        assertThat(ref.id()).isEqualTo(42L);

        assertThatNullPointerException().isThrownBy(() -> new NodeRef(null, 1L));
        assertThatIllegalArgumentException().isThrownBy(() -> new NodeRef(NodeType.PERSONAL_EXT_NODE, 0L));
        assertThatIllegalArgumentException().isThrownBy(() -> new NodeRef(NodeType.PERSONAL_EXT_NODE, -5L));

        assertThat(ErrorCode.MATERIAL_TOO_LARGE.httpStatus()).isEqualTo(413);
        assertThat(ErrorCode.MATERIAL_TOO_LARGE.retryable()).isFalse();
        assertThat(ErrorCode.MATERIAL_SCANNED_PDF_UNSUPPORTED.httpStatus()).isEqualTo(422);
        assertThat(ErrorCode.MATERIAL_SCANNED_PDF_UNSUPPORTED.retryable()).isFalse();
        assertThat(ErrorCode.INFRA_UNAVAILABLE.httpStatus()).isEqualTo(503);
        assertThat(ErrorCode.INFRA_UNAVAILABLE.retryable()).isTrue();
        assertThat(ErrorCode.AI_UPSTREAM_TIMEOUT.httpStatus()).isEqualTo(504);
        assertThat(ErrorCode.AI_UPSTREAM_TIMEOUT.retryable()).isTrue();
    }

    record DummyRequest(@NotBlank String title) {
    }

    @RestController
    @RequestMapping("/test/errors")
    static class DummyErrorController {

        @GetMapping("/ok")
        ApiResponse<String> ok() {
            return ApiResponse.ok("pong");
        }

        @GetMapping("/biz-4xx")
        ApiResponse<Void> biz4xx() {
            throw new BizException(
                    ErrorCode.MATERIAL_SCANNED_PDF_UNSUPPORTED,
                    ErrorCode.MATERIAL_SCANNED_PDF_UNSUPPORTED.userMessage(),
                    SECRET_4XX_DETAIL
            );
        }

        @GetMapping("/biz-5xx")
        ApiResponse<Void> biz5xx() {
            throw new BizException(
                    ErrorCode.INFRA_UNAVAILABLE,
                    ErrorCode.INFRA_UNAVAILABLE.userMessage(),
                    SECRET_5XX_DETAIL
            );
        }

        @GetMapping("/raw-500")
        ApiResponse<Void> raw500() {
            throw new RuntimeException(SECRET_RAW_MESSAGE);
        }

        @PostMapping("/validate")
        ApiResponse<String> validate(@Valid @RequestBody DummyRequest request) {
            return ApiResponse.ok(request.title());
        }
    }
}
