package com.zxh.infrastructure.persistence;

public class NodeMountedCountRecord {

    private String targetNodeType;
    private Long targetNodeId;
    private int mountedItemCount;

    public NodeMountedCountRecord() {
    }

    public String getTargetNodeType() {
        return targetNodeType;
    }

    public void setTargetNodeType(String targetNodeType) {
        this.targetNodeType = targetNodeType;
    }

    public Long getTargetNodeId() {
        return targetNodeId;
    }

    public void setTargetNodeId(Long targetNodeId) {
        this.targetNodeId = targetNodeId;
    }

    public int getMountedItemCount() {
        return mountedItemCount;
    }

    public void setMountedItemCount(int mountedItemCount) {
        this.mountedItemCount = mountedItemCount;
    }
}
