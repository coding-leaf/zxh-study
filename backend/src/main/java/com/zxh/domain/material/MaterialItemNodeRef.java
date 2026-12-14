package com.zxh.domain.material;

import com.zxh.domain.common.NodeRef;
import com.zxh.domain.common.NodeType;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;

public record MaterialItemNodeRef(
        long refId,
        long itemId,
        long enrollmentId,
        NodeRef targetNode,
        NodeRelationSource relationSource,
        BigDecimal relevanceWeight,
        Instant createdAt,
        Instant updatedAt
) {

    public MaterialItemNodeRef {
        Objects.requireNonNull(targetNode, "targetNode must not be null");
        Objects.requireNonNull(relationSource, "relationSource must not be null");
        Objects.requireNonNull(relevanceWeight, "relevanceWeight must not be null");
        if (relevanceWeight.compareTo(BigDecimal.ZERO) < 0 || relevanceWeight.compareTo(BigDecimal.ONE) > 0) {
            throw new IllegalArgumentException("relevanceWeight must be in [0, 1], got: " + relevanceWeight);
        }
    }

    public NodeType targetNodeType() {
        return targetNode.type();
    }

    public long targetNodeId() {
        return targetNode.id();
    }
}
