package com.zxh.domain.algorithm;

import com.zxh.domain.algorithm.TextChunker.ConceptDraft;
import com.zxh.domain.algorithm.TextChunker.SectionRangePlan;
import com.zxh.domain.material.MaterialFileType;
import com.zxh.domain.material.MaterialItemType;
import com.zxh.domain.material.ParsedDocument;
import com.zxh.domain.material.ParsedSection;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TextChunkerTest {

    @Test
    void shouldHandleBlankAndShortTextWithoutEmptyChunks() {
        assertThat(TextChunker.chunk(null)).isEmpty();
        assertThat(TextChunker.chunk("")).isEmpty();
        assertThat(TextChunker.chunk("   \n\t\r\n  ")).isEmpty();

        String shortText = "二叉树前序遍历顺序为根-左-右，时间复杂度 O(n)。";
        assertThat(TextChunker.chunk(shortText)).containsExactly(shortText);

        assertThatThrownBy(() -> TextChunker.chunk("abc", 0, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TextChunker.chunk("abc", 100, -1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TextChunker.chunk("abc", 100, 100))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldChunkLongContinuousTextWithExact80CharOverlap() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 1200; i++) {
            sb.append((char) ('a' + (i % 26)));
        }
        String text = sb.toString();

        List<String> chunks = TextChunker.chunk(text);

        assertThat(chunks).hasSize(3);
        assertThat(chunks).allSatisfy(c -> {
            assertThat(c).isNotBlank();
            assertThat(c.length()).isLessThanOrEqualTo(TextChunker.DEFAULT_TARGET_CHARS);
        });
        // chunk 0: [0, 500), chunk 1: [420, 920), chunk 2: [840, 1200)
        assertThat(chunks.get(0)).isEqualTo(text.substring(0, 500));
        assertThat(chunks.get(1)).isEqualTo(text.substring(420, 920));
        assertThat(chunks.get(2)).isEqualTo(text.substring(840, 1200));
        assertThat(chunks.get(1)).startsWith(chunks.get(0).substring(chunks.get(0).length() - 80));
        assertThat(chunks.get(2)).startsWith(chunks.get(1).substring(chunks.get(1).length() - 80));
    }

    @Test
    void shouldPreferParagraphAndSentenceBoundariesOverMidWordCut() {
        String para1 = "第一段介绍顺序表与链表在内存中的布局差异。".repeat(18); // ~360 chars
        String para2 = "第二段深入讲解单调栈与循环队列的工程应用。".repeat(18); // ~360 chars
        String doc = para1 + "\n\n" + para2;

        List<String> chunks = TextChunker.chunk(doc, 500, 80);

        assertThat(chunks).hasSizeGreaterThanOrEqualTo(2);
        // First chunk should break cleanly right at the paragraph boundary (\n\n)
        assertThat(chunks.get(0)).isEqualTo(para1);
        // Second chunk should overlap with tail of para1 and continue through para2
        assertThat(chunks.get(1)).contains(para1.substring(para1.length() - 60));
        assertThat(chunks.get(chunks.size() - 1)).endsWith(para2.substring(para2.length() - 40));

        // Sentence boundary preference without paragraph breaks
        String s1 = "哈希表通过散列函数将键映射到桶索引，平均查找复杂度为 O(1)。"; // 32 chars
        String continuousSentences = s1.repeat(20); // 640 chars
        List<String> sentenceChunks = TextChunker.chunk(continuousSentences, 500, 80);
        assertThat(sentenceChunks).hasSizeGreaterThanOrEqualTo(2);
        assertThat(sentenceChunks.get(0)).endsWith("。");
        assertThat(sentenceChunks).allSatisfy(c -> assertThat(c).isNotBlank());
    }

    @Test
    void shouldNormalizeAtomicSectionsByMarkdownHeadingsIgnoringCodeFences() {
        String md = """
                # 第一章 栈与队列
                栈遵循 LIFO 原则，常用于函数调用栈和括号匹配。

                ```python
                # This comment inside code block must NOT split into a new heading section
                def push(stack, x):
                    stack.append(x)
                ```

                ## 1.2 队列基础
                队列遵循 FIFO 原则，广泛用于 BFS 层序遍历。

                # 第二章 课后习题
                题目 1：请写出循环队列判满的条件。
                我的答案：(rear + 1) % capacity == front
                """;
        ParsedDocument doc = new ParsedDocument(
                MaterialFileType.MD,
                md,
                List.of(new ParsedSection("section:1", md)),
                md.length(),
                false
        );

        List<ParsedSection> atomic = TextChunker.normalizeAtomicSections(doc);

        assertThat(atomic).hasSize(3);
        assertThat(atomic.get(0).sourceLocator()).isEqualTo("section:1#part1");
        assertThat(atomic.get(0).content()).startsWith("# 第一章 栈与队列");
        assertThat(atomic.get(0).content()).contains("# This comment inside code block");
        assertThat(atomic.get(1).sourceLocator()).isEqualTo("section:1#part2");
        assertThat(atomic.get(1).content()).startsWith("## 1.2 队列基础");
        assertThat(atomic.get(2).sourceLocator()).isEqualTo("section:1#part3");
        assertThat(atomic.get(2).content()).startsWith("# 第二章 课后习题");
        assertThat(atomic).allSatisfy(s ->
                assertThat(s.content().length()).isLessThanOrEqualTo(TextChunker.DEFAULT_MAX_ATOMIC_SECTION_CHARS)
        );
    }

    @Test
    void shouldSplitOversizedPlainTextSectionsLosslesslyUnder1200Chars() {
        String p1 = "A".repeat(700) + "。";
        String p2 = "B".repeat(700) + "。";
        String p3 = "C".repeat(700) + "。";
        String giantSingleLine = "D".repeat(2500);
        String raw = p1 + "\n\n" + p2 + "\n\n" + p3 + "\n\n" + giantSingleLine;

        ParsedDocument doc = new ParsedDocument(
                MaterialFileType.TXT,
                raw,
                List.of(),
                raw.length(),
                false
        );

        List<ParsedSection> atomic = TextChunker.normalizeAtomicSections(doc);

        assertThat(atomic).hasSizeGreaterThanOrEqualTo(6);
        assertThat(atomic).allSatisfy(s -> {
            assertThat(s.content()).isNotBlank();
            assertThat(s.content().length()).isLessThanOrEqualTo(TextChunker.DEFAULT_MAX_ATOMIC_SECTION_CHARS);
        });

        // Verify 100% lossless content reconstruction (no dropped chars, no duplicated chars)
        String expectedNonWs = raw.replaceAll("\\s+", "");
        String actualNonWs = atomic.stream()
                .map(ParsedSection::content)
                .reduce("", String::concat)
                .replaceAll("\\s+", "");
        assertThat(actualNonWs).isEqualTo(expectedNonWs);

        // Single short PDF page without headings retains original locator
        ParsedDocument pdfDoc = new ParsedDocument(
                MaterialFileType.PDF,
                "第 1 页内容",
                List.of(new ParsedSection("page:1", "第 1 页内容")),
                6,
                false
        );
        List<ParsedSection> pdfAtomic = TextChunker.normalizeAtomicSections(pdfDoc);
        assertThat(pdfAtomic).containsExactly(new ParsedSection("page:1", "第 1 页内容"));
    }

    @Test
    void shouldPartitionAtomicSectionsIntoWindowsRespectingMaxChars() {
        List<ParsedSection> sections = List.of(
                new ParsedSection("section:1#part1", "X".repeat(1000)),
                new ParsedSection("section:1#part2", "Y".repeat(1000)),
                new ParsedSection("section:1#part3", "Z".repeat(1000))
        );

        List<List<ParsedSection>> windows = TextChunker.partitionIntoWindows(sections, 2100);
        assertThat(windows).hasSize(2);
        assertThat(windows.get(0)).hasSize(2);
        assertThat(windows.get(1)).hasSize(1);
    }

    @Test
    void shouldFallbackEntireWindowWhenLlmOutputIsEmptyOrAllInvalid() {
        List<SectionRangePlan> fromEmpty = TextChunker.normalizeSectionRanges(List.of(), 4);
        assertThat(fromEmpty).containsExactly(SectionRangePlan.fallbackContent(0, 3));
        assertThat(fromEmpty.get(0).itemType()).isEqualTo(MaterialItemType.CONTENT_SECTION);
        assertThat(fromEmpty.get(0).hasIdentifiableAttempt()).isFalse();
        assertThat(fromEmpty.get(0).fallbackFilled()).isTrue();

        List<SectionRangePlan> fromNull = TextChunker.normalizeSectionRanges(null, 3);
        assertThat(fromNull).containsExactly(SectionRangePlan.fallbackContent(0, 2));

        assertThat(TextChunker.normalizeSectionRanges(List.of(), 0)).isEmpty();

        // All invalid / completely out of bounds
        List<SectionRangePlan> allBad = List.of(
                SectionRangePlan.of(3, 1, MaterialItemType.CONTENT_SECTION, false, List.of(2L)), // start > end
                SectionRangePlan.of(-5, -1, MaterialItemType.EXERCISE_ITEM, true, List.of(3L)),  // end < 0
                SectionRangePlan.of(4, 6, MaterialItemType.CONTENT_SECTION, false, List.of(5L))  // start >= N
        );
        List<SectionRangePlan> normalized = TextChunker.normalizeSectionRanges(allBad, 4);
        assertThat(normalized).containsExactly(SectionRangePlan.fallbackContent(0, 3));
    }

    @Test
    void shouldClampPartialOutOfBoundsAndSortUnsortedRanges() {
        // Window has N = 5 sections (indices 0..4)
        List<SectionRangePlan> raw = List.of(
                SectionRangePlan.of(3, 9, MaterialItemType.EXERCISE_ITEM, true, List.of(7L)),   // partial OOB right -> [3, 4]
                SectionRangePlan.of(-2, 1, MaterialItemType.CONTENT_SECTION, false, List.of(2L)) // partial OOB left -> [0, 1]
        );

        List<SectionRangePlan> result = TextChunker.normalizeSectionRanges(raw, 5);

        assertThat(result).hasSize(3);
        // [0, 1] clamped from [-2, 1]
        assertThat(result.get(0).startIdx()).isEqualTo(0);
        assertThat(result.get(0).endIdx()).isEqualTo(1);
        assertThat(result.get(0).itemType()).isEqualTo(MaterialItemType.CONTENT_SECTION);
        assertThat(result.get(0).matchedCourseNodeIds()).containsExactly(2L);
        assertThat(result.get(0).fallbackFilled()).isFalse();
        // [2, 2] middle gap filled automatically
        assertThat(result.get(1)).isEqualTo(SectionRangePlan.fallbackContent(2, 2));
        // [3, 4] clamped from [3, 9]
        assertThat(result.get(2).startIdx()).isEqualTo(3);
        assertThat(result.get(2).endIdx()).isEqualTo(4);
        assertThat(result.get(2).itemType()).isEqualTo(MaterialItemType.EXERCISE_ITEM);
        assertThat(result.get(2).hasIdentifiableAttempt()).isTrue();
        assertThat(result.get(2).matchedCourseNodeIds()).containsExactly(7L);
        assertThat(result.get(2).fallbackFilled()).isFalse();

        // Both-sides partial OOB [-3, 10] clamps to [0, 4]
        List<SectionRangePlan> fullSpan = TextChunker.normalizeSectionRanges(
                List.of(SectionRangePlan.of(-3, 10, MaterialItemType.CONTENT_SECTION, false, List.of(5L))),
                5
        );
        assertThat(fullSpan).hasSize(1);
        assertThat(fullSpan.get(0).startIdx()).isEqualTo(0);
        assertThat(fullSpan.get(0).endIdx()).isEqualTo(4);
        assertThat(fullSpan.get(0).matchedCourseNodeIds()).containsExactly(5L);
    }

    @Test
    void shouldResolveOverlapsByPushingStartAndDroppingPushedEmptyRanges() {
        // Window has N = 6 sections (indices 0..5)
        List<SectionRangePlan> raw = List.of(
                SectionRangePlan.of(0, 3, MaterialItemType.CONTENT_SECTION, false, List.of(2L)),
                SectionRangePlan.of(1, 3, MaterialItemType.EXERCISE_ITEM, true, List.of(3L)),    // completely covered -> pushed to [4, 3] -> dropped
                SectionRangePlan.of(2, 5, MaterialItemType.EXERCISE_ITEM, true, List.of(5L))     // partial overlap -> pushed to [4, 5]
        );

        List<SectionRangePlan> result = TextChunker.normalizeSectionRanges(raw, 6);

        assertThat(result).hasSize(2);
        assertThat(result.get(0).startIdx()).isEqualTo(0);
        assertThat(result.get(0).endIdx()).isEqualTo(3);
        assertThat(result.get(0).matchedCourseNodeIds()).containsExactly(2L);

        assertThat(result.get(1).startIdx()).isEqualTo(4);
        assertThat(result.get(1).endIdx()).isEqualTo(5);
        assertThat(result.get(1).itemType()).isEqualTo(MaterialItemType.EXERCISE_ITEM);
        assertThat(result.get(1).hasIdentifiableAttempt()).isTrue();
        assertThat(result.get(1).matchedCourseNodeIds()).containsExactly(5L);
    }

    @Test
    void shouldAutoPackLeadingMiddleAndTrailingGapsGuaranteeingLosslessPartition() {
        // Window has N = 8 sections (indices 0..7)
        // LLM only returns [2, 3] and [5, 5], plus noisy invalid/OOB/nested entries
        List<SectionRangePlan> raw = List.of(
                SectionRangePlan.of(5, 5, MaterialItemType.EXERCISE_ITEM, true, List.of(6L)),
                SectionRangePlan.of(2, 3, MaterialItemType.CONTENT_SECTION, true, List.of(5L)), // attempt forced false for CONTENT_SECTION
                SectionRangePlan.of(7, 4, MaterialItemType.CONTENT_SECTION, false, List.of(9L)), // invalid reversed
                SectionRangePlan.of(-10, -1, MaterialItemType.CONTENT_SECTION, false, List.of()), // full OOB left
                SectionRangePlan.of(8, 12, MaterialItemType.CONTENT_SECTION, false, List.of())    // full OOB right
        );

        List<SectionRangePlan> result = TextChunker.normalizeSectionRanges(raw, 8);

        assertThat(result).hasSize(5);
        // Leading gap [0, 1]
        assertThat(result.get(0)).isEqualTo(SectionRangePlan.fallbackContent(0, 1));
        // Valid [2, 3] with hasIdentifiableAttempt coerced to false because itemType is CONTENT_SECTION
        assertThat(result.get(1).startIdx()).isEqualTo(2);
        assertThat(result.get(1).endIdx()).isEqualTo(3);
        assertThat(result.get(1).itemType()).isEqualTo(MaterialItemType.CONTENT_SECTION);
        assertThat(result.get(1).hasIdentifiableAttempt()).isFalse();
        assertThat(result.get(1).matchedCourseNodeIds()).containsExactly(5L);
        assertThat(result.get(1).fallbackFilled()).isFalse();
        // Middle gap [4, 4]
        assertThat(result.get(2)).isEqualTo(SectionRangePlan.fallbackContent(4, 4));
        // Valid [5, 5]
        assertThat(result.get(3).startIdx()).isEqualTo(5);
        assertThat(result.get(3).endIdx()).isEqualTo(5);
        assertThat(result.get(3).itemType()).isEqualTo(MaterialItemType.EXERCISE_ITEM);
        assertThat(result.get(3).hasIdentifiableAttempt()).isTrue();
        assertThat(result.get(3).matchedCourseNodeIds()).containsExactly(6L);
        assertThat(result.get(3).fallbackFilled()).isFalse();
        // Trailing gap [6, 7]
        assertThat(result.get(4)).isEqualTo(SectionRangePlan.fallbackContent(6, 7));

        // Verify universal partition invariant: contiguous [0, N-1] with 0 overlaps and 0 gaps
        int expectedStart = 0;
        for (SectionRangePlan plan : result) {
            assertThat(plan.startIdx()).isEqualTo(expectedStart);
            assertThat(plan.endIdx()).isGreaterThanOrEqualTo(plan.startIdx());
            expectedStart = plan.endIdx() + 1;
        }
        assertThat(expectedStart).isEqualTo(8);
    }

    @Test
    void shouldPreserveConceptBindingAcrossOutOfOrderSortingClampingAndGaps() {
        ConceptDraft cLate = new ConceptDraft("B+树范围查询", "数据库索引中叶子节点链表扫描");
        ConceptDraft cEarly = new ConceptDraft("跳表 SkipList", "多层有序链表的概率平衡结构");
        ConceptDraft cClamped = new ConceptDraft("布隆过滤器", "基于多哈希函数与位图的存在性判断");
        ConceptDraft cInvalid = new ConceptDraft("无效区间概念", "应随倒置区间被丢弃");
        ConceptDraft cOobLeft = new ConceptDraft("左越界概念", "应随负区间被丢弃");
        ConceptDraft cOobRight = new ConceptDraft("右越界概念", "应随超界区间被丢弃");

        // N = 9 (indices 0..8):
        // - Leading gap [0, 0]
        // - Early item [1, 2] with cEarly
        // - Middle gap [3, 3]
        // - Late item [4, 5] with cLate
        // - Middle gap [6, 6]
        // - Partial OOB right [7, 12] -> clamped [7, 8] with cClamped
        // Plus invalid / full OOB ranges whose concepts MUST be dropped
        List<SectionRangePlan> raw = List.of(
                SectionRangePlan.of(4, 5, MaterialItemType.EXERCISE_ITEM, true, List.of(6L), List.of(cLate)),
                SectionRangePlan.of(7, 12, MaterialItemType.CONTENT_SECTION, false, List.of(7L), List.of(cClamped)),
                SectionRangePlan.of(1, 2, MaterialItemType.CONTENT_SECTION, false, List.of(5L), List.of(cEarly)),
                SectionRangePlan.of(5, 2, MaterialItemType.CONTENT_SECTION, false, List.of(2L), List.of(cInvalid)),
                SectionRangePlan.of(-4, -1, MaterialItemType.CONTENT_SECTION, false, List.of(2L), List.of(cOobLeft)),
                SectionRangePlan.of(9, 11, MaterialItemType.CONTENT_SECTION, false, List.of(2L), List.of(cOobRight))
        );

        List<SectionRangePlan> result = TextChunker.normalizeSectionRanges(raw, 9);

        assertThat(result).hasSize(6);
        // [0, 0] leading fallback gap -> no concepts
        assertThat(result.get(0)).isEqualTo(SectionRangePlan.fallbackContent(0, 0));
        assertThat(result.get(0).outOfSyllabusConcepts()).isEmpty();

        // [1, 2] -> cEarly
        assertThat(result.get(1).startIdx()).isEqualTo(1);
        assertThat(result.get(1).endIdx()).isEqualTo(2);
        assertThat(result.get(1).outOfSyllabusConcepts()).containsExactly(cEarly);

        // [3, 3] middle fallback gap -> no concepts
        assertThat(result.get(2)).isEqualTo(SectionRangePlan.fallbackContent(3, 3));
        assertThat(result.get(2).outOfSyllabusConcepts()).isEmpty();

        // [4, 5] -> cLate
        assertThat(result.get(3).startIdx()).isEqualTo(4);
        assertThat(result.get(3).endIdx()).isEqualTo(5);
        assertThat(result.get(3).outOfSyllabusConcepts()).containsExactly(cLate);

        // [6, 6] middle fallback gap -> no concepts
        assertThat(result.get(4)).isEqualTo(SectionRangePlan.fallbackContent(6, 6));
        assertThat(result.get(4).outOfSyllabusConcepts()).isEmpty();

        // [7, 8] clamped -> cClamped
        assertThat(result.get(5).startIdx()).isEqualTo(7);
        assertThat(result.get(5).endIdx()).isEqualTo(8);
        assertThat(result.get(5).outOfSyllabusConcepts()).containsExactly(cClamped);

        // Trailing gap test: N = 10 leaves [9, 9] as trailing fallback with empty concepts
        List<SectionRangePlan> withTrailingGap = TextChunker.normalizeSectionRanges(
                List.of(SectionRangePlan.of(2, 4, MaterialItemType.CONTENT_SECTION, false, List.of(5L), List.of(cEarly))),
                7
        );
        assertThat(withTrailingGap).hasSize(3);
        assertThat(withTrailingGap.get(0).outOfSyllabusConcepts()).isEmpty(); // [0, 1] leading gap
        assertThat(withTrailingGap.get(1).outOfSyllabusConcepts()).containsExactly(cEarly); // [2, 4]
        assertThat(withTrailingGap.get(2).outOfSyllabusConcepts()).isEmpty(); // [5, 6] trailing gap
    }

    @Test
    void shouldMergeConceptsFromOverlappingPushedEmptyRangeIntoPrecedingRange() {
        ConceptDraft cOuter = new ConceptDraft("红黑树左旋", "自平衡二叉搜索树旋转操作");
        ConceptDraft cNested1 = new ConceptDraft("红黑树着色修复", "插入后叔叔节点变色与旋转修复");
        ConceptDraft cNested2 = new ConceptDraft("黑高不变式", "任意节点到叶子路径黑色节点数相等");
        ConceptDraft cTail = new ConceptDraft("B树分裂", "节点关键字满后的中间元素上提");

        // N = 7 (indices 0..6):
        // [0, 3] covers [1, 2] and [2, 3] (both pushed empty -> merge concepts into [0, 3])
        // [2, 5] partially overlaps [0, 3] -> pushed to [4, 5] (non-empty -> keeps cTail on [4, 5])
        // [6, 6] trailing fallback gap
        List<SectionRangePlan> raw = List.of(
                SectionRangePlan.of(0, 3, MaterialItemType.CONTENT_SECTION, false, List.of(6L), List.of(cOuter)),
                SectionRangePlan.of(1, 2, MaterialItemType.EXERCISE_ITEM, true, List.of(6L), List.of(cNested1)),
                SectionRangePlan.of(2, 3, MaterialItemType.CONTENT_SECTION, false, List.of(6L), List.of(cNested2)),
                SectionRangePlan.of(2, 5, MaterialItemType.CONTENT_SECTION, false, List.of(6L), List.of(cTail))
        );

        List<SectionRangePlan> result = TextChunker.normalizeSectionRanges(raw, 7);

        assertThat(result).hasSize(3);
        // [0, 3] absorbed cNested1 and cNested2 in deterministic order
        assertThat(result.get(0).startIdx()).isEqualTo(0);
        assertThat(result.get(0).endIdx()).isEqualTo(3);
        assertThat(result.get(0).outOfSyllabusConcepts()).containsExactly(cOuter, cNested1, cNested2);

        // [4, 5] retained its own cTail
        assertThat(result.get(1).startIdx()).isEqualTo(4);
        assertThat(result.get(1).endIdx()).isEqualTo(5);
        assertThat(result.get(1).outOfSyllabusConcepts()).containsExactly(cTail);

        // [6, 6] trailing gap has no concepts
        assertThat(result.get(2)).isEqualTo(SectionRangePlan.fallbackContent(6, 6));
        assertThat(result.get(2).outOfSyllabusConcepts()).isEmpty();
    }

    @Test
    void shouldJoinContentsAndMergeSourceLocatorsAccurately() {
        List<ParsedSection> sections = List.of(
                new ParsedSection("page:1", "第一页正文"),
                new ParsedSection("page:2", "第二页正文"),
                new ParsedSection("page:2", "第二页补充")
        );

        assertThat(TextChunker.joinSectionContents(sections, 0, 1)).isEqualTo("第一页正文\n\n第二页正文");
        assertThat(TextChunker.mergeSourceLocators(sections, 0, 1)).isEqualTo("page:1..page:2");
        assertThat(TextChunker.mergeSourceLocators(sections, 1, 2)).isEqualTo("page:2");
        assertThat(TextChunker.mergeSourceLocators(sections, 0, 0)).isEqualTo("page:1");
    }
}
