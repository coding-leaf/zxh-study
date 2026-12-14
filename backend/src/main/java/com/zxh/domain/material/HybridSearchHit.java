package com.zxh.domain.material;

import java.util.List;

public record HybridSearchHit(
        long chunkId,
        long materialId,
        String materialTitle,
        long itemId,
        String sourceLocator,
        String chunkText,
        double vectorScore,
        double lexicalScore,
        double rrfScore,
        List<Long> mountedCourseNodeIds
) {

    public HybridSearchHit {
        mountedCourseNodeIds = mountedCourseNodeIds == null ? List.of() : List.copyOf(mountedCourseNodeIds);
    }

    public HybridSearchHit withMountedCourseNodeIds(List<Long> nodeIds) {
        return new HybridSearchHit(
                chunkId,
                materialId,
                materialTitle,
                itemId,
                sourceLocator,
                chunkText,
                vectorScore,
                lexicalScore,
                rrfScore,
                nodeIds
        );
    }
}
