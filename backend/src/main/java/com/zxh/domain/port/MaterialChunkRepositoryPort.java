package com.zxh.domain.port;

import com.zxh.domain.common.NodeRef;
import com.zxh.domain.material.HybridSearchHit;
import com.zxh.domain.material.MaterialChunk;

import java.util.List;

public interface MaterialChunkRepositoryPort {

    /**
     * Deletes all chunks belonging to the given materialId.
     */
    int deleteByMaterialId(long materialId);

    /**
     * Batch inserts material chunks (including 1024-dim pgvector embeddings).
     */
    void insertBatch(List<MaterialChunk> chunks);

    /**
     * Atomically replaces all chunks for materialId within the caller's active transaction.
     */
    default void replaceByMaterialId(long materialId, List<MaterialChunk> chunks) {
        deleteByMaterialId(materialId);
        if (chunks != null && !chunks.isEmpty()) {
            insertBatch(chunks);
        }
    }

    /**
     * Finds all chunks belonging to the given materialId ordered by item_id ASC, chunk_index ASC.
     */
    List<MaterialChunk> findByMaterialId(long materialId);

    /**
     * Executes single-CTE hybrid RRF search (HNSW cosine vector + tsvector/ILIKE/word_similarity)
     * scoped strictly to enrollmentId, with optional materialId and optional NodeRef (EXISTS) filters.
     */
    List<HybridSearchHit> hybridSearch(
            long enrollmentId,
            String queryText,
            String escapedLikeQuery,
            float[] queryVector,
            int topK,
            Long materialId,
            NodeRef nodeFilter
    );
}
