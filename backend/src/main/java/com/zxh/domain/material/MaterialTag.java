package com.zxh.domain.material;

public enum MaterialTag {
    LECTURE_NOTES("讲义/教材/课堂笔记"),
    EXERCISE_SET("练习题/作业/试卷"),
    MISTAKE_BOOK("错题本/错题整理"),
    CHEAT_SHEET("知识点总结/速记/复习提纲"),
    OTHER("其他学习资料");

    private final String description;

    MaterialTag(String description) {
        this.description = description;
    }

    public String description() {
        return description;
    }
}
