package com.zxh.domain.common;

import java.util.Objects;

public record NodeRef(NodeType type, long id) {

    public NodeRef {
        Objects.requireNonNull(type, "NodeRef.type must not be null");
        if (id <= 0) {
            throw new IllegalArgumentException("NodeRef.id must be positive, got: " + id);
        }
    }
}
