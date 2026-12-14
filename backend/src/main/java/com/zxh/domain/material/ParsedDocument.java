package com.zxh.domain.material;

import java.util.List;

public record ParsedDocument(
        MaterialFileType fileType,
        String fullText,
        List<ParsedSection> sections,
        int totalChars,
        boolean truncated
) {
}
