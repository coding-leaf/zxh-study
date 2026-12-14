package com.zxh.infrastructure.persistence;

import com.zxh.domain.common.NodeRef;
import com.zxh.domain.common.NodeType;
import com.zxh.domain.material.HybridSearchHit;
import com.zxh.domain.material.MaterialChunk;
import com.zxh.domain.port.MaterialChunkRepositoryPort;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Component
public class MyBatisMaterialChunkRepositoryAdapter implements MaterialChunkRepositoryPort {

    private static final int INSERT_BATCH_SIZE = 50;

    private final MaterialChunkMapper materialChunkMapper;
    private final MaterialItemMapper materialItemMapper;

    public MyBatisMaterialChunkRepositoryAdapter(
            MaterialChunkMapper materialChunkMapper,
            MaterialItemMapper materialItemMapper
    ) {
        this.materialChunkMapper = materialChunkMapper;
        this.materialItemMapper = materialItemMapper;
    }

    @Override
    public int deleteByMaterialId(long materialId) {
        return materialChunkMapper.deleteByMaterialId(materialId);
    }

    @Override
    public void insertBatch(List<MaterialChunk> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return;
        }
        List<MaterialChunkRecord> records = new ArrayList<>(chunks.size());
        for (MaterialChunk chunk : chunks) {
            Objects.requireNonNull(chunk, "chunk must not be null");
            MaterialChunkRecord record = new MaterialChunkRecord();
            record.setMaterialId(chunk.materialId());
            record.setItemId(chunk.itemId());
            record.setEnrollmentId(chunk.enrollmentId());
            record.setStudentId(chunk.studentId());
            record.setChunkIndex(chunk.chunkIndex());
            record.setChunkText(chunk.chunkText());
            record.setCharLength(chunk.charLength());
            record.setEmbedding(chunk.embedding());
            record.setEmbeddingModelVersion(chunk.embeddingModelVersion());
            records.add(record);
        }
        for (int start = 0; start < records.size(); start += INSERT_BATCH_SIZE) {
            int end = Math.min(start + INSERT_BATCH_SIZE, records.size());
            materialChunkMapper.insertBatch(records.subList(start, end));
        }
    }

    @Override
    public List<MaterialChunk> findByMaterialId(long materialId) {
        List<MaterialChunkRecord> records = materialChunkMapper.findByMaterialId(materialId);
        if (records == null || records.isEmpty()) {
            return List.of();
        }
        return records.stream().map(MyBatisMaterialChunkRepositoryAdapter::toDomain).toList();
    }

    @Override
    public List<HybridSearchHit> hybridSearch(
            long enrollmentId,
            String queryText,
            String escapedLikeQuery,
            float[] queryVector,
            int topK,
            Long materialId,
            NodeRef nodeFilter
    ) {
        if (queryText == null || queryText.isBlank()) {
            throw new IllegalArgumentException("queryText must not be blank");
        }
        if (queryVector == null) {
            throw new IllegalArgumentException("queryVector must not be null");
        }
        if (topK <= 0) {
            throw new IllegalArgumentException("topK must be positive, got: " + topK);
        }
        String normalizedQuery = queryText.trim();
        String effectiveEscapedLike = (escapedLikeQuery != null && !escapedLikeQuery.isEmpty())
                ? escapedLikeQuery
                : escapeLike(normalizedQuery);
        String targetNodeType = nodeFilter != null ? nodeFilter.type().name() : null;
        Long targetNodeId = nodeFilter != null ? nodeFilter.id() : null;

        List<HybridSearchHitRecord> records = materialChunkMapper.hybridSearch(
                enrollmentId,
                normalizedQuery,
                effectiveEscapedLike,
                queryVector,
                topK,
                materialId,
                targetNodeType,
                targetNodeId
        );
        if (records == null || records.isEmpty()) {
            return List.of();
        }

        Set<Long> itemIds = new LinkedHashSet<>();
        for (HybridSearchHitRecord record : records) {
            if (record.getItemId() != null && record.getItemId() > 0) {
                itemIds.add(record.getItemId());
            }
        }
        Map<Long, List<Long>> courseNodeIdsByItemId = loadMountedCourseNodeIds(List.copyOf(itemIds));

        List<HybridSearchHit> hits = new ArrayList<>(records.size());
        for (HybridSearchHitRecord record : records) {
            List<Long> mountedCourseNodeIds = courseNodeIdsByItemId.getOrDefault(record.getItemId(), List.of());
            hits.add(new HybridSearchHit(
                    record.getChunkId(),
                    record.getMaterialId(),
                    record.getMaterialTitle(),
                    record.getItemId(),
                    record.getSourceLocator(),
                    record.getChunkText(),
                    record.getVectorScore(),
                    record.getLexicalScore(),
                    record.getRrfScore(),
                    mountedCourseNodeIds
            ));
        }
        return List.copyOf(hits);
    }

    private Map<Long, List<Long>> loadMountedCourseNodeIds(List<Long> itemIds) {
        if (itemIds.isEmpty()) {
            return Map.of();
        }
        List<MaterialItemNodeRefRecord> refs = materialItemMapper.findNodeRefsByItemIds(itemIds);
        if (refs == null || refs.isEmpty()) {
            return Map.of();
        }
        Map<Long, Set<Long>> grouped = new LinkedHashMap<>();
        for (MaterialItemNodeRefRecord ref : refs) {
            if (NodeType.COURSE_NODE.name().equals(ref.getTargetNodeType())
                    && ref.getItemId() != null
                    && ref.getTargetNodeId() != null) {
                grouped.computeIfAbsent(ref.getItemId(), ignored -> new LinkedHashSet<>())
                        .add(ref.getTargetNodeId());
            }
        }
        Map<Long, List<Long>> result = new LinkedHashMap<>(grouped.size());
        for (Map.Entry<Long, Set<Long>> entry : grouped.entrySet()) {
            result.put(entry.getKey(), List.copyOf(entry.getValue()));
        }
        return result;
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }

    private static MaterialChunk toDomain(MaterialChunkRecord record) {
        return new MaterialChunk(
                record.getChunkId(),
                record.getMaterialId(),
                record.getItemId(),
                record.getEnrollmentId(),
                record.getStudentId(),
                record.getChunkIndex(),
                record.getChunkText(),
                record.getCharLength(),
                record.getEmbedding(),
                record.getEmbeddingModelVersion(),
                record.getCreatedAt()
        );
    }
}
