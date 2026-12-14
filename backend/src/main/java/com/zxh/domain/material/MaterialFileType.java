package com.zxh.domain.material;

import java.util.Locale;
import java.util.Optional;

public enum MaterialFileType {
    MD("md"),
    TXT("txt"),
    PDF("pdf"),
    DOCX("docx");

    private final String extension;

    MaterialFileType(String extension) {
        this.extension = extension;
    }

    public String extension() {
        return extension;
    }

    public static Optional<MaterialFileType> fromFilename(String filename) {
        if (filename == null || filename.isBlank()) {
            return Optional.empty();
        }
        String trimmed = filename.trim();
        int dot = trimmed.lastIndexOf('.');
        if (dot < 0 || dot == trimmed.length() - 1) {
            return Optional.empty();
        }
        String ext = trimmed.substring(dot + 1).toLowerCase(Locale.ROOT);
        for (MaterialFileType type : values()) {
            if (type.extension.equals(ext)) {
                return Optional.of(type);
            }
        }
        return Optional.empty();
    }
}
