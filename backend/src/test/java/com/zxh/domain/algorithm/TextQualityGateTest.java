package com.zxh.domain.algorithm;

import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.material.MaterialFileType;
import com.zxh.domain.material.ParsedDocument;
import com.zxh.domain.material.ParsedSection;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TextQualityGateTest {

    @Test
    void shouldRejectEmptyAndBlankDocumentsWithAppropriateErrorCode() {
        ParsedDocument emptyMd = new ParsedDocument(MaterialFileType.MD, "   \n\t\r  ", List.of(), 0, false);
        TextQualityGate.QualityResult mdResult = TextQualityGate.evaluate(emptyMd);
        assertThat(mdResult.passed()).isFalse();
        assertThat(mdResult.failureCode()).isEqualTo(ErrorCode.MATERIAL_UNREADABLE_OR_CORRUPTED);
        assertThat(mdResult.validCharCount()).isZero();

        ParsedDocument blankPdf = new ParsedDocument(MaterialFileType.PDF, "", List.of(), 0, false);
        TextQualityGate.QualityResult pdfResult = TextQualityGate.evaluate(blankPdf);
        assertThat(pdfResult.passed()).isFalse();
        assertThat(pdfResult.failureCode()).isEqualTo(ErrorCode.MATERIAL_SCANNED_PDF_UNSUPPORTED);
        assertThat(pdfResult.validCharCount()).isZero();

        ParsedDocument tinyScannedPdf = new ParsedDocument(
                MaterialFileType.PDF,
                "Page 1",
                List.of(new ParsedSection("page:1", "Page 1")),
                6,
                false
        );
        TextQualityGate.QualityResult tinyResult = TextQualityGate.evaluate(tinyScannedPdf);
        assertThat(tinyResult.passed()).isFalse();
        assertThat(tinyResult.failureCode()).isEqualTo(ErrorCode.MATERIAL_SCANNED_PDF_UNSUPPORTED);
        assertThat(tinyResult.validCharCount()).isLessThan(TextQualityGate.MIN_VALID_CHARS);
    }

    @Test
    void shouldRejectHighGarbledRatioFromControlCharsReplacementAndPua() {
        StringBuilder garbled = new StringBuilder("Data structures lecture notes chapter 1. ");
        // Inject control chars (excluding \n \r \t), U+FFFD, and PUA U+E000..U+F8FF
        for (int i = 0; i < 15; i++) {
            garbled.append('\u0007');
            garbled.append('\uFFFD');
            garbled.append('\uE123');
        }
        String text = garbled.toString();

        ParsedDocument garbledPdf = new ParsedDocument(
                MaterialFileType.PDF,
                text,
                List.of(new ParsedSection("page:1", text)),
                text.length(),
                false
        );
        TextQualityGate.QualityResult pdfResult = TextQualityGate.evaluate(garbledPdf);
        assertThat(pdfResult.passed()).isFalse();
        assertThat(pdfResult.failureCode()).isEqualTo(ErrorCode.MATERIAL_SCANNED_PDF_UNSUPPORTED);
        assertThat(pdfResult.garbledRatio()).isGreaterThan(TextQualityGate.MAX_GARBLED_RATIO);

        ParsedDocument garbledDocx = new ParsedDocument(
                MaterialFileType.DOCX,
                text,
                List.of(new ParsedSection("section:1", text)),
                text.length(),
                false
        );
        TextQualityGate.QualityResult docxResult = TextQualityGate.evaluate(garbledDocx);
        assertThat(docxResult.passed()).isFalse();
        assertThat(docxResult.failureCode()).isEqualTo(ErrorCode.MATERIAL_UNREADABLE_OR_CORRUPTED);
        assertThat(docxResult.garbledRatio()).isGreaterThan(TextQualityGate.MAX_GARBLED_RATIO);
    }

    @Test
    void shouldAcceptMathAndCodeHeavyLectureNotesWithoutFalseRejection() {
        String mathAndCode = """
                # 第三章 动态规划与复杂度分析
                设状态转移方程：∀i ∈ [1, n], dp[i] = min_{0 ≤ j < i} (dp[j] + cost(j, i))。
                时间复杂度 O(n log n)，空间复杂度 Θ(n)，∑_{k=1}^{n} 1/k ≈ ln(n) + γ，∫_0^∞ e^{-x} dx = 1。
                ```java
                public int binarySearch(int[] a, int target) {
                    int lo = 0, hi = a.length - 1;
                    while (lo <= hi) {
                        int mid = (lo + hi) >>> 1;
                        if (a[mid] == target) return mid;
                        if (a[mid] < target) lo = mid + 1;
                        else hi = mid - 1;
                    }
                    return -1;
                }
                ```
                结论：α ≤ β → f(α) ≠ f(β)，常用符号 ± × ÷ ∞ √ ≠ ≈ ≡ ⊂ ⊆ ∪ ∩ 均属于合法内容。
                """;
        ParsedDocument doc = new ParsedDocument(
                MaterialFileType.PDF,
                mathAndCode,
                List.of(new ParsedSection("page:1", mathAndCode)),
                mathAndCode.length(),
                false
        );

        TextQualityGate.QualityResult result = TextQualityGate.evaluate(doc);
        assertThat(result.passed()).isTrue();
        assertThat(result.failureCode()).isNull();
        assertThat(result.garbledRatio()).isEqualTo(0.0d);
        assertThat(result.validCharCount()).isGreaterThan(100);
    }

    @Test
    void shouldBuildFullOrHeadMidTailClassificationSample() {
        String shortText = "这是一份不超过 2000 字的短讲义，介绍二叉树前序、中序与后序遍历。";
        ParsedDocument shortDoc = new ParsedDocument(
                MaterialFileType.MD,
                shortText,
                List.of(new ParsedSection("section:1", shortText)),
                shortText.length(),
                false
        );
        assertThat(TextQualityGate.buildClassificationSample(shortDoc, 2000)).isEqualTo(shortText);

        String headBlock = "H".repeat(900);
        String beforeMid = "A".repeat(1500);
        String midMarker = "M".repeat(600);
        String afterMid = "B".repeat(1500);
        String tailBlock = "T".repeat(900);
        String longText = headBlock + beforeMid + midMarker + afterMid + tailBlock;

        ParsedDocument longDoc = new ParsedDocument(
                MaterialFileType.TXT,
                longText,
                List.of(new ParsedSection("section:1", longText)),
                longText.length(),
                false
        );

        String sample = TextQualityGate.buildClassificationSample(longDoc, 2000);
        assertThat(sample).startsWith("H".repeat(800));
        assertThat(sample).contains("M".repeat(600));
        assertThat(sample).endsWith("T".repeat(600));
        assertThat(sample).contains("\n...\n");
        assertThat(sample.length()).isEqualTo(800 + 600 + 600 + 10);

        assertThatThrownBy(() -> TextQualityGate.buildClassificationSample(longDoc, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
