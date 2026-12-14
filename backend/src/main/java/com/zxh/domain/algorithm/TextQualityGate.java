package com.zxh.domain.algorithm;

import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.material.MaterialFileType;
import com.zxh.domain.material.ParsedDocument;

public final class TextQualityGate {

    public static final int MIN_VALID_CHARS = 20;
    public static final double MAX_GARBLED_RATIO = 0.20d;
    public static final int DEFAULT_CLASSIFICATION_SAMPLE_CHARS = 2000;
    private static final String SAMPLE_SEPARATOR = "\n...\n";

    private TextQualityGate() {
    }

    public record QualityResult(
            boolean passed,
            ErrorCode failureCode,
            String detailReason,
            int validCharCount,
            double garbledRatio
    ) {
        public static QualityResult pass(int validCharCount, double garbledRatio) {
            return new QualityResult(true, null, null, validCharCount, garbledRatio);
        }

        public static QualityResult fail(
                ErrorCode failureCode,
                String detailReason,
                int validCharCount,
                double garbledRatio
        ) {
            return new QualityResult(false, failureCode, detailReason, validCharCount, garbledRatio);
        }
    }

    public static QualityResult evaluate(ParsedDocument document) {
        MaterialFileType fileType = document != null ? document.fileType() : null;
        ErrorCode failCode = (fileType == MaterialFileType.PDF)
                ? ErrorCode.MATERIAL_SCANNED_PDF_UNSUPPORTED
                : ErrorCode.MATERIAL_UNREADABLE_OR_CORRUPTED;

        if (document == null || document.fullText() == null || document.fullText().isBlank()) {
            return QualityResult.fail(
                    failCode,
                    "Extracted document text is empty (fileType=" + fileType + ")",
                    0,
                    1.0d
            );
        }

        String text = document.fullText();
        int totalNonWhitespace = 0;
        int garbledCount = 0;

        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);

            if (isGarbledCodePoint(cp)) {
                totalNonWhitespace++;
                garbledCount++;
                continue;
            }
            if (Character.isWhitespace(cp)) {
                continue;
            }
            totalNonWhitespace++;
        }

        int validCount = totalNonWhitespace - garbledCount;
        double garbledRatio = totalNonWhitespace == 0
                ? 1.0d
                : (double) garbledCount / (double) totalNonWhitespace;

        if (validCount < MIN_VALID_CHARS) {
            return QualityResult.fail(
                    failCode,
                    "Insufficient valid readable characters: validChars=" + validCount
                            + " (< " + MIN_VALID_CHARS + "), fileType=" + fileType,
                    validCount,
                    garbledRatio
            );
        }

        if (garbledRatio > MAX_GARBLED_RATIO) {
            return QualityResult.fail(
                    failCode,
                    String.format(
                            "Garbled character ratio %.4f exceeds threshold %.2f (garbled=%d, total=%d, fileType=%s)",
                            garbledRatio,
                            MAX_GARBLED_RATIO,
                            garbledCount,
                            totalNonWhitespace,
                            fileType
                    ),
                    validCount,
                    garbledRatio
            );
        }

        return QualityResult.pass(validCount, garbledRatio);
    }

    public static String buildClassificationSample(ParsedDocument doc, int maxChars) {
        if (maxChars <= 0) {
            throw new IllegalArgumentException("maxChars must be positive");
        }
        if (doc == null || doc.fullText() == null) {
            return "";
        }
        String text = doc.fullText().trim();
        if (text.isEmpty() || text.length() <= maxChars) {
            return text;
        }

        int headLen = (int) Math.round(maxChars * 0.40d);
        int midLen = (int) Math.round(maxChars * 0.30d);
        int tailLen = Math.max(0, maxChars - headLen - midLen);

        String head = text.substring(0, headLen);
        int tailStart = text.length() - tailLen;
        int idealMidStart = (text.length() - midLen) / 2;
        int midStart = Math.max(headLen, Math.min(idealMidStart, tailStart - midLen));
        String mid = text.substring(midStart, midStart + midLen);
        String tail = text.substring(tailStart);

        return head + SAMPLE_SEPARATOR + mid + SAMPLE_SEPARATOR + tail;
    }

    static boolean isGarbledCodePoint(int cp) {
        if (cp == 0xFFFD) {
            return true;
        }
        if (cp >= 0xE000 && cp <= 0xF8FF) {
            return true;
        }
        return Character.isISOControl(cp) && cp != '\n' && cp != '\r' && cp != '\t';
    }
}
