package com.zxh.infrastructure.persistence;

public class HybridSearchHitRecord {

    private Long chunkId;
    private Long materialId;
    private String materialTitle;
    private Long itemId;
    private String sourceLocator;
    private String chunkText;
    private double vectorScore;
    private double lexicalScore;
    private double rrfScore;

    public HybridSearchHitRecord() {
    }

    public Long getChunkId() {
        return chunkId;
    }

    public void setChunkId(Long chunkId) {
        this.chunkId = chunkId;
    }

    public Long getMaterialId() {
        return materialId;
    }

    public void setMaterialId(Long materialId) {
        this.materialId = materialId;
    }

    public String getMaterialTitle() {
        return materialTitle;
    }

    public void setMaterialTitle(String materialTitle) {
        this.materialTitle = materialTitle;
    }

    public Long getItemId() {
        return itemId;
    }

    public void setItemId(Long itemId) {
        this.itemId = itemId;
    }

    public String getSourceLocator() {
        return sourceLocator;
    }

    public void setSourceLocator(String sourceLocator) {
        this.sourceLocator = sourceLocator;
    }

    public String getChunkText() {
        return chunkText;
    }

    public void setChunkText(String chunkText) {
        this.chunkText = chunkText;
    }

    public double getVectorScore() {
        return vectorScore;
    }

    public void setVectorScore(double vectorScore) {
        this.vectorScore = vectorScore;
    }

    public double getLexicalScore() {
        return lexicalScore;
    }

    public void setLexicalScore(double lexicalScore) {
        this.lexicalScore = lexicalScore;
    }

    public double getRrfScore() {
        return rrfScore;
    }

    public void setRrfScore(double rrfScore) {
        this.rrfScore = rrfScore;
    }
}
