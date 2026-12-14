package com.zxh.infrastructure.persistence;

import org.apache.ibatis.annotations.Param;

import java.util.List;

public interface MaterialChunkMapper {

    int deleteByMaterialId(@Param("materialId") long materialId);

    int insertBatch(@Param("chunks") List<MaterialChunkRecord> chunks);

    List<MaterialChunkRecord> findByMaterialId(@Param("materialId") long materialId);

    List<HybridSearchHitRecord> hybridSearch(
            @Param("enrollmentId") long enrollmentId,
            @Param("queryText") String queryText,
            @Param("escapedLikeQuery") String escapedLikeQuery,
            @Param("queryVector") float[] queryVector,
            @Param("topK") int topK,
            @Param("materialId") Long materialId,
            @Param("targetNodeType") String targetNodeType,
            @Param("targetNodeId") Long targetNodeId
    );
}
