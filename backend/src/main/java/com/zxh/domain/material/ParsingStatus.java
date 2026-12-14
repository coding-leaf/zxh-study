package com.zxh.domain.material;

public enum ParsingStatus {
    QUEUED,
    EXTRACTING,
    CLASSIFYING,
    AWAITING_CONFIRM,
    CLASSIFICATION_READY,
    DECOMPOSING,
    EMBEDDING,
    COMPLETED,
    FAILED;

    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED;
    }
}
