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
        List<Long> mountedCourseNodeIds,
        List<Long> mountedExtensionNodeIds
) {

    public HybridSearchHit {
        mountedCourseNodeIds = mountedCourseNodeIds == null ? List.of() : List.copyOf(mountedCourseNodeIds);
        mountedExtensionNodeIds = mountedExtensionNodeIds == null ? List.of() : List.copyOf(mountedExtensionNodeIds);
    }

    public HybridSearchHit(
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
        this(
                chunkId,
                materialId,
                materialTitle,
                itemId,
                sourceLocator,
                chunkText,
                vectorScore,
                lexicalScore,
                rrfScore,
                mountedCourseNodeIds,
                List.of()
        );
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
                nodeIds,
                mountedExtensionNodeIds
        );
    }

    public HybridSearchHit withMountedNodeIds(List<Long> courseNodeIds, List<Long> extensionNodeIds) {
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
                courseNodeIds,
                extensionNodeIds
        );
    }
}
