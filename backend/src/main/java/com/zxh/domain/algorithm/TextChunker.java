package com.zxh.domain.algorithm;

import com.zxh.domain.material.MaterialItemType;
import com.zxh.domain.material.ParsedDocument;
import com.zxh.domain.material.ParsedSection;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

public final class TextChunker {

    public static final int DEFAULT_TARGET_CHARS = 500;
    public static final int DEFAULT_OVERLAP_CHARS = 80;
    public static final int DEFAULT_MAX_ATOMIC_SECTION_CHARS = 1200;
    public static final int DEFAULT_DECOMPOSE_WINDOW_CHARS = 6000;

    private static final int MAX_SOURCE_LOCATOR_LENGTH = 255;
    private static final Pattern BLANK_LINE_PATTERN = Pattern.compile("\\n[ \\t]*\\n+");
    private static final Pattern MARKDOWN_HEADING_PATTERN = Pattern.compile("^#{1,6}[ \\t]+\\S.*");

    private TextChunker() {
    }

    public record ConceptDraft(
            String suggestedTitle,
            String suggestedDescription
    ) {
    }

    public record SectionRangePlan(
            int startIdx,
            int endIdx,
            MaterialItemType itemType,
            boolean hasIdentifiableAttempt,
            List<Long> matchedCourseNodeIds,
            List<ConceptDraft> outOfSyllabusConcepts,
            boolean fallbackFilled
    ) {
        public SectionRangePlan {
            itemType = itemType == null ? MaterialItemType.CONTENT_SECTION : itemType;
            hasIdentifiableAttempt = (itemType == MaterialItemType.EXERCISE_ITEM) && hasIdentifiableAttempt;
            matchedCourseNodeIds = matchedCourseNodeIds == null
                    ? List.of()
                    : matchedCourseNodeIds.stream().filter(Objects::nonNull).toList();
            outOfSyllabusConcepts = outOfSyllabusConcepts == null
                    ? List.of()
                    : outOfSyllabusConcepts.stream().filter(Objects::nonNull).toList();
        }

        public static SectionRangePlan of(
                int startIdx,
                int endIdx,
                MaterialItemType itemType,
                boolean hasIdentifiableAttempt,
                List<Long> matchedCourseNodeIds
        ) {
            return new SectionRangePlan(
                    startIdx,
                    endIdx,
                    itemType,
                    hasIdentifiableAttempt,
                    matchedCourseNodeIds,
                    List.of(),
                    false
            );
        }

        public static SectionRangePlan of(
                int startIdx,
                int endIdx,
                MaterialItemType itemType,
                boolean hasIdentifiableAttempt,
                List<Long> matchedCourseNodeIds,
                List<ConceptDraft> outOfSyllabusConcepts
        ) {
            return new SectionRangePlan(
                    startIdx,
                    endIdx,
                    itemType,
                    hasIdentifiableAttempt,
                    matchedCourseNodeIds,
                    outOfSyllabusConcepts,
                    false
            );
        }

        public static SectionRangePlan fallbackContent(int startIdx, int endIdx) {
            return new SectionRangePlan(
                    startIdx,
                    endIdx,
                    MaterialItemType.CONTENT_SECTION,
                    false,
                    List.of(),
                    List.of(),
                    true
            );
        }
    }

    /**
     * Sliding-window text chunker using defaults (targetChars=500, overlapChars=80).
     */
    public static List<String> chunk(String text) {
        return chunk(text, DEFAULT_TARGET_CHARS, DEFAULT_OVERLAP_CHARS);
    }

    /**
     * Sliding-window text chunker preferring paragraph/sentence boundaries and never emitting empty strings.
     */
    public static List<String> chunk(String text, int targetChars, int overlapChars) {
        if (targetChars <= 0) {
            throw new IllegalArgumentException("targetChars must be positive, got: " + targetChars);
        }
        if (overlapChars < 0) {
            throw new IllegalArgumentException("overlapChars must not be negative, got: " + overlapChars);
        }
        if (overlapChars >= targetChars) {
            throw new IllegalArgumentException(
                    "overlapChars (" + overlapChars + ") must be strictly less than targetChars (" + targetChars + ")"
            );
        }
        if (text == null || text.isBlank()) {
            return List.of();
        }

        String normalized = normalizeLineEndings(text).trim();
        if (normalized.isEmpty()) {
            return List.of();
        }
        if (normalized.length() <= targetChars) {
            return List.of(normalized);
        }

        List<String> chunks = new ArrayList<>();
        int len = normalized.length();
        int start = 0;

        while (start < len) {
            if (len - start <= targetChars) {
                String tail = normalized.substring(start, len).trim();
                if (!tail.isEmpty()) {
                    chunks.add(tail);
                }
                break;
            }

            int idealEnd = start + targetChars;
            int minBreak = start + Math.max(overlapChars + 1, targetChars / 2);
            int end = findPreferredBreak(normalized, start, minBreak, idealEnd);

            String piece = normalized.substring(start, end).trim();
            if (piece.isEmpty()) {
                start = skipLeadingWhitespace(normalized, Math.max(end, start + 1));
                continue;
            }
            chunks.add(piece);

            if (end >= len) {
                break;
            }

            int nextStart = Math.max(start + 1, end - overlapChars);
            if (nextStart < len && Character.isLowSurrogate(normalized.charAt(nextStart)) && nextStart + 1 < end) {
                nextStart++;
            }
            start = nextStart;
        }

        return List.copyOf(chunks);
    }

    /**
     * Normalizes a ParsedDocument into atomic sections of at most 1200 chars each,
     * splitting oversized sections by Markdown headings and blank lines with zero content loss.
     */
    public static List<ParsedSection> normalizeAtomicSections(ParsedDocument document) {
        return normalizeAtomicSections(document, DEFAULT_MAX_ATOMIC_SECTION_CHARS);
    }

    /**
     * Normalizes a ParsedDocument into atomic sections of at most {@code maxSectionChars} chars each.
     */
    public static List<ParsedSection> normalizeAtomicSections(ParsedDocument document, int maxSectionChars) {
        if (maxSectionChars <= 0) {
            throw new IllegalArgumentException("maxSectionChars must be positive, got: " + maxSectionChars);
        }
        if (document == null) {
            return List.of();
        }

        List<ParsedSection> sourceSections = document.sections();
        if (sourceSections == null || sourceSections.isEmpty()) {
            if (document.fullText() == null || document.fullText().isBlank()) {
                return List.of();
            }
            sourceSections = List.of(new ParsedSection("section:1", document.fullText()));
        }

        List<ParsedSection> atomicSections = new ArrayList<>();
        int ordinal = 0;

        for (ParsedSection section : sourceSections) {
            ordinal++;
            if (section == null || section.content() == null || section.content().isBlank()) {
                continue;
            }
            String content = normalizeLineEndings(section.content()).trim();
            if (content.isEmpty()) {
                continue;
            }

            String baseLocator = (section.sourceLocator() == null || section.sourceLocator().isBlank())
                    ? "section:" + ordinal
                    : section.sourceLocator().trim();

            List<String> headingBlocks = splitByMarkdownHeadings(content);
            List<String> splitBlocks = new ArrayList<>();
            for (String headingBlock : headingBlocks) {
                if (headingBlock.length() <= maxSectionChars) {
                    splitBlocks.add(headingBlock);
                } else {
                    splitBlocks.addAll(splitOversizedBlock(headingBlock, maxSectionChars));
                }
            }

            if (splitBlocks.size() == 1) {
                atomicSections.add(new ParsedSection(truncateLocator(baseLocator), splitBlocks.get(0)));
            } else {
                for (int i = 0; i < splitBlocks.size(); i++) {
                    String partLocator = truncateLocator(baseLocator + "#part" + (i + 1));
                    atomicSections.add(new ParsedSection(partLocator, splitBlocks.get(i)));
                }
            }
        }

        return List.copyOf(atomicSections);
    }

    /**
     * Partitions atomic sections into consecutive windows of at most {@code maxWindowChars} characters
     * (always placing at least 1 section per window).
     */
    public static List<List<ParsedSection>> partitionIntoWindows(
            List<ParsedSection> atomicSections,
            int maxWindowChars
    ) {
        if (maxWindowChars <= 0) {
            throw new IllegalArgumentException("maxWindowChars must be positive, got: " + maxWindowChars);
        }
        if (atomicSections == null || atomicSections.isEmpty()) {
            return List.of();
        }

        List<List<ParsedSection>> windows = new ArrayList<>();
        List<ParsedSection> current = new ArrayList<>();
        int currentChars = 0;

        for (ParsedSection section : atomicSections) {
            if (section == null || section.content() == null || section.content().isBlank()) {
                continue;
            }
            int sectionLen = section.content().length();
            int additionalLen = current.isEmpty() ? sectionLen : sectionLen + 2;
            if (!current.isEmpty() && currentChars + additionalLen > maxWindowChars) {
                windows.add(List.copyOf(current));
                current = new ArrayList<>();
                currentChars = 0;
                additionalLen = sectionLen;
            }
            current.add(section);
            currentChars += additionalLen;
        }

        if (!current.isEmpty()) {
            windows.add(List.copyOf(current));
        }
        return List.copyOf(windows);
    }

    /**
     * Pure-Java per-window range normalization fallback guaranteeing 100% lossless,
     * non-overlapping partition of {@code [0, sectionCount - 1]}:
     * <ol>
     *   <li>Drops invalid ({@code startIdx > endIdx}) or completely out-of-bounds ({@code endIdx < 0 || startIdx >= N})
     *       ranges, clamps partially out-of-bounds ranges to {@code [0, N - 1]}, and sorts by {@code startIdx ASC, endIdx ASC}.</li>
     *   <li>Resolves overlaps by pushing each later start to {@code prevEnd + 1}, dropping ranges pushed empty.</li>
     *   <li>Auto-packs leading {@code [0, firstStart - 1]}, middle, and trailing gaps (and empty LLM outputs)
     *       as {@code CONTENT_SECTION} fallback items.</li>
     * </ol>
     */
    public static List<SectionRangePlan> normalizeSectionRanges(
            List<SectionRangePlan> rawRanges,
            int sectionCount
    ) {
        if (sectionCount <= 0) {
            return List.of();
        }
        if (rawRanges == null || rawRanges.isEmpty()) {
            return List.of(SectionRangePlan.fallbackContent(0, sectionCount - 1));
        }

        // (a) Drop invalid / completely OOB, clamp partial OOB to [0, N - 1], sort by startIdx ASC, endIdx ASC
        List<SectionRangePlan> clamped = new ArrayList<>();
        for (SectionRangePlan raw : rawRanges) {
            if (raw == null) {
                continue;
            }
            if (raw.startIdx() > raw.endIdx()) {
                continue;
            }
            if (raw.endIdx() < 0 || raw.startIdx() >= sectionCount) {
                continue;
            }
            int start = Math.max(0, raw.startIdx());
            int end = Math.min(sectionCount - 1, raw.endIdx());
            clamped.add(new SectionRangePlan(
                    start,
                    end,
                    raw.itemType(),
                    raw.hasIdentifiableAttempt(),
                    raw.matchedCourseNodeIds(),
                    raw.outOfSyllabusConcepts(),
                    raw.fallbackFilled()
            ));
        }

        if (clamped.isEmpty()) {
            return List.of(SectionRangePlan.fallbackContent(0, sectionCount - 1));
        }

        clamped.sort(Comparator.comparingInt(SectionRangePlan::startIdx)
                .thenComparingInt(SectionRangePlan::endIdx));

        // (b) Resolve overlaps by pushing later start to prevEnd + 1; if pushed empty, merge its concepts into prev
        List<SectionRangePlan> nonOverlapping = new ArrayList<>();
        int prevEnd = -1;
        for (SectionRangePlan candidate : clamped) {
            int effectiveStart = Math.max(candidate.startIdx(), prevEnd + 1);
            if (effectiveStart > candidate.endIdx()) {
                if (!candidate.outOfSyllabusConcepts().isEmpty() && !nonOverlapping.isEmpty()) {
                    int lastIdx = nonOverlapping.size() - 1;
                    SectionRangePlan previous = nonOverlapping.get(lastIdx);
                    List<ConceptDraft> mergedConcepts = new ArrayList<>(previous.outOfSyllabusConcepts());
                    mergedConcepts.addAll(candidate.outOfSyllabusConcepts());
                    nonOverlapping.set(lastIdx, new SectionRangePlan(
                            previous.startIdx(),
                            previous.endIdx(),
                            previous.itemType(),
                            previous.hasIdentifiableAttempt(),
                            previous.matchedCourseNodeIds(),
                            mergedConcepts,
                            previous.fallbackFilled()
                    ));
                }
                continue;
            }
            nonOverlapping.add(new SectionRangePlan(
                    effectiveStart,
                    candidate.endIdx(),
                    candidate.itemType(),
                    candidate.hasIdentifiableAttempt(),
                    candidate.matchedCourseNodeIds(),
                    candidate.outOfSyllabusConcepts(),
                    candidate.fallbackFilled()
            ));
            prevEnd = candidate.endIdx();
        }

        if (nonOverlapping.isEmpty()) {
            return List.of(SectionRangePlan.fallbackContent(0, sectionCount - 1));
        }

        // (c) Fill leading, middle, and trailing gaps as CONTENT_SECTION
        List<SectionRangePlan> normalized = new ArrayList<>();
        int cursor = 0;
        for (SectionRangePlan item : nonOverlapping) {
            if (cursor < item.startIdx()) {
                normalized.add(SectionRangePlan.fallbackContent(cursor, item.startIdx() - 1));
            }
            normalized.add(item);
            cursor = item.endIdx() + 1;
        }
        if (cursor < sectionCount) {
            normalized.add(SectionRangePlan.fallbackContent(cursor, sectionCount - 1));
        }

        return List.copyOf(normalized);
    }

    /**
     * Losslessly joins atomic sections in {@code [startIdx, endIdx]} with blank-line separators.
     */
    public static String joinSectionContents(List<ParsedSection> sections, int startIdx, int endIdx) {
        if (sections == null || startIdx < 0 || endIdx >= sections.size() || startIdx > endIdx) {
            throw new IllegalArgumentException(
                    "Invalid section range [" + startIdx + ", " + endIdx + "] for size="
                            + (sections == null ? 0 : sections.size())
            );
        }
        StringBuilder sb = new StringBuilder();
        for (int i = startIdx; i <= endIdx; i++) {
            if (i > startIdx) {
                sb.append("\n\n");
            }
            sb.append(sections.get(i).content());
        }
        return sb.toString();
    }

    /**
     * Computes a concise source locator for atomic sections in {@code [startIdx, endIdx]}.
     */
    public static String mergeSourceLocators(List<ParsedSection> sections, int startIdx, int endIdx) {
        if (sections == null || startIdx < 0 || endIdx >= sections.size() || startIdx > endIdx) {
            throw new IllegalArgumentException(
                    "Invalid section range [" + startIdx + ", " + endIdx + "] for size="
                            + (sections == null ? 0 : sections.size())
            );
        }
        String first = sections.get(startIdx).sourceLocator();
        String last = sections.get(endIdx).sourceLocator();
        String safeFirst = (first == null || first.isBlank()) ? "section:" + (startIdx + 1) : first.trim();
        String safeLast = (last == null || last.isBlank()) ? "section:" + (endIdx + 1) : last.trim();
        if (safeFirst.equals(safeLast)) {
            return truncateLocator(safeFirst);
        }
        return truncateLocator(safeFirst + ".." + safeLast);
    }

    private static int findPreferredBreak(String text, int start, int minBreak, int idealEnd) {
        // 1. Paragraph break (\n\n)
        int paraPos = text.lastIndexOf("\n\n", idealEnd - 2);
        if (paraPos >= minBreak) {
            return paraPos + 2;
        }

        // 2. Sentence boundary (Chinese/English terminators)
        for (int i = idealEnd - 1; i >= minBreak - 1 && i >= start; i--) {
            char c = text.charAt(i);
            if (isStrongSentenceEnd(c)) {
                int candidateEnd = i + 1;
                if (candidateEnd >= minBreak && candidateEnd <= idealEnd) {
                    return candidateEnd;
                }
            } else if (c == '.' && isEnglishPeriodBoundary(text, i)) {
                int candidateEnd = i + 1;
                if (candidateEnd >= minBreak && candidateEnd <= idealEnd) {
                    return candidateEnd;
                }
            }
        }

        // 3. Single newline (\n)
        int newlinePos = text.lastIndexOf('\n', idealEnd - 1);
        if (newlinePos >= minBreak) {
            return newlinePos + 1;
        }

        // 4. Whitespace boundary
        for (int i = idealEnd - 1; i >= minBreak; i--) {
            char c = text.charAt(i);
            if (c == ' ' || c == '\t') {
                return i + 1;
            }
        }

        // 5. Hard cut without splitting surrogate pairs
        int hardEnd = idealEnd;
        if (hardEnd < text.length() && Character.isLowSurrogate(text.charAt(hardEnd)) && hardEnd - 1 > start) {
            hardEnd--;
        }
        return hardEnd;
    }

    private static boolean isStrongSentenceEnd(char c) {
        return c == '。' || c == '！' || c == '？' || c == '!' || c == '?' || c == '；' || c == ';';
    }

    private static boolean isEnglishPeriodBoundary(String text, int periodIndex) {
        if (periodIndex + 1 >= text.length()) {
            return true;
        }
        char next = text.charAt(periodIndex + 1);
        return Character.isWhitespace(next);
    }

    private static List<String> splitByMarkdownHeadings(String content) {
        String[] lines = content.split("\n", -1);
        List<String> blocks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inCodeFence = false;

        for (String line : lines) {
            String trimmedStart = stripLeadingSpaces(line);
            boolean isFence = trimmedStart.startsWith("```") || trimmedStart.startsWith("~~~");

            if (!inCodeFence && !isFence && MARKDOWN_HEADING_PATTERN.matcher(trimmedStart).matches()) {
                String existing = current.toString().trim();
                if (!existing.isEmpty()) {
                    blocks.add(existing);
                    current.setLength(0);
                }
            }

            if (current.length() > 0) {
                current.append('\n');
            }
            current.append(line);

            if (isFence) {
                inCodeFence = !inCodeFence;
            }
        }

        String remaining = current.toString().trim();
        if (!remaining.isEmpty()) {
            blocks.add(remaining);
        }
        return blocks;
    }

    private static List<String> splitOversizedBlock(String block, int maxSectionChars) {
        String[] rawParagraphs = BLANK_LINE_PATTERN.split(block);
        List<String> result = new ArrayList<>();
        StringBuilder buf = new StringBuilder();

        for (String rawPara : rawParagraphs) {
            String para = rawPara.trim();
            if (para.isEmpty()) {
                continue;
            }
            if (para.length() > maxSectionChars) {
                flushBuffer(buf, result);
                result.addAll(splitOversizedParagraph(para, maxSectionChars));
                continue;
            }
            if (buf.length() == 0) {
                buf.append(para);
            } else if (buf.length() + 2 + para.length() <= maxSectionChars) {
                buf.append("\n\n").append(para);
            } else {
                flushBuffer(buf, result);
                buf.append(para);
            }
        }

        flushBuffer(buf, result);
        return result;
    }

    private static List<String> splitOversizedParagraph(String paragraph, int maxSectionChars) {
        String[] lines = paragraph.split("\n", -1);
        List<String> result = new ArrayList<>();
        StringBuilder buf = new StringBuilder();

        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.length() > maxSectionChars) {
                flushBuffer(buf, result);
                result.addAll(hardSplitNoOverlap(line, maxSectionChars));
                continue;
            }
            if (buf.length() == 0) {
                buf.append(line);
            } else if (buf.length() + 1 + line.length() <= maxSectionChars) {
                buf.append('\n').append(line);
            } else {
                flushBuffer(buf, result);
                buf.append(line);
            }
        }

        flushBuffer(buf, result);
        return result;
    }

    private static List<String> hardSplitNoOverlap(String text, int maxChars) {
        List<String> pieces = new ArrayList<>();
        int len = text.length();
        int start = 0;

        while (start < len) {
            start = skipLeadingWhitespace(text, start);
            if (start >= len) {
                break;
            }
            if (len - start <= maxChars) {
                String tail = text.substring(start, len).trim();
                if (!tail.isEmpty()) {
                    pieces.add(tail);
                }
                break;
            }
            int idealEnd = start + maxChars;
            int minBreak = start + Math.max(1, maxChars / 2);
            int end = findPreferredBreak(text, start, minBreak, idealEnd);
            String piece = text.substring(start, end).trim();
            if (!piece.isEmpty()) {
                pieces.add(piece);
            }
            start = Math.max(end, start + 1);
        }

        return pieces;
    }

    private static void flushBuffer(StringBuilder buf, List<String> out) {
        if (buf.length() > 0) {
            String text = buf.toString().trim();
            if (!text.isEmpty()) {
                out.add(text);
            }
            buf.setLength(0);
        }
    }

    private static int skipLeadingWhitespace(String text, int index) {
        int i = index;
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
            i++;
        }
        return i;
    }

    private static String stripLeadingSpaces(String line) {
        int i = 0;
        while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
            i++;
        }
        return line.substring(i);
    }

    private static String normalizeLineEndings(String text) {
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static String truncateLocator(String locator) {
        if (locator == null || locator.length() <= MAX_SOURCE_LOCATOR_LENGTH) {
            return locator;
        }
        return locator.substring(0, MAX_SOURCE_LOCATOR_LENGTH);
    }
}
