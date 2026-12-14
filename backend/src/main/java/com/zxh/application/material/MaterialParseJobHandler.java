package com.zxh.application.material;

import com.zxh.application.job.AsyncJobHandler;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.job.AsyncJob;
import com.zxh.domain.job.JobType;
import com.zxh.domain.port.MaterialRepositoryPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Fallback;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Fallback
@Component
public class MaterialParseJobHandler implements AsyncJobHandler {

    private static final Logger log = LoggerFactory.getLogger(MaterialParseJobHandler.class);
    private static final int MAX_REASON_LENGTH = 1000;

    private final MaterialIngestionGraph ingestionGraph;
    private final MaterialRepositoryPort materialRepositoryPort;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;

    public MaterialParseJobHandler(
            MaterialIngestionGraph ingestionGraph,
            MaterialRepositoryPort materialRepositoryPort,
            TransactionTemplate transactionTemplate,
            ObjectMapper objectMapper
    ) {
        this.ingestionGraph = ingestionGraph;
        this.materialRepositoryPort = materialRepositoryPort;
        this.transactionTemplate = transactionTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public JobType supportedType() {
        return JobType.MATERIAL_PARSE;
    }

    @Override
    public void handle(AsyncJob job) {
        long materialId = extractMaterialId(job);
        log.info("Starting MaterialIngestionGraph execution: jobId={}, bizKey={}, materialId={}, lockedBy={}, attemptCount={}",
                job.jobId(), job.bizKey(), materialId, job.lockedBy(), job.attemptCount());
        ingestionGraph.execute(materialId, job.jobId(), job.lockedBy(), job.attemptCount());
    }

    @Override
    public void onDeadLetter(AsyncJob job, String errorCode, String errorMessage) {
        long materialId = extractMaterialId(job);
        String effectiveCode = (errorCode != null && !errorCode.isBlank())
                ? errorCode.trim()
                : ErrorCode.SYS_INTERNAL_ERROR.code();
        String effectiveReason = truncate(
                (errorMessage != null && !errorMessage.isBlank())
                        ? errorMessage.trim()
                        : "Material ingestion job entered DEAD_LETTER",
                MAX_REASON_LENGTH
        );

        boolean updated = Boolean.TRUE.equals(transactionTemplate.execute(tx ->
                materialRepositoryPort.markFailedIfNotTerminal(materialId, effectiveCode, effectiveReason)
        ));
        log.error("Synchronized DEAD_LETTER job to material FAILED state: jobId={}, materialId={}, updated={}, errorCode={}",
                job.jobId(), materialId, updated, effectiveCode);
    }

    long extractMaterialId(AsyncJob job) {
        if (job.payloadJson() != null && !job.payloadJson().isBlank()) {
            try {
                JsonNode root = objectMapper.readTree(job.payloadJson());
                JsonNode idNode = root.get("materialId");
                if (idNode != null && idNode.canConvertToLong()) {
                    long parsed = idNode.asLong();
                    if (parsed > 0) {
                        return parsed;
                    }
                }
            } catch (RuntimeException ex) {
                log.warn("Failed to parse materialId from payloadJson for jobId={}", job.jobId(), ex);
            }
        }
        if (job.bizKey() != null && job.bizKey().startsWith("material:")) {
            String[] parts = job.bizKey().split(":");
            if (parts.length >= 2) {
                try {
                    long parsed = Long.parseLong(parts[1]);
                    if (parsed > 0) {
                        return parsed;
                    }
                } catch (NumberFormatException ignored) {
                    // fall through to non-retryable BizException
                }
            }
        }
        throw new BizException(
                ErrorCode.BAD_REQUEST,
                "异步任务载荷缺少有效 materialId",
                "Invalid MATERIAL_PARSE job payload/bizKey: jobId=" + job.jobId() + ", bizKey=" + job.bizKey()
        );
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }
}
