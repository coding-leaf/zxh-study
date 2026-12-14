package com.zxh.infrastructure.parser;

import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.material.MaterialFileType;
import com.zxh.domain.material.ParsedDocument;
import com.zxh.domain.material.ParsedSection;
import com.zxh.domain.port.ParserPort;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.EmptyFileException;
import org.apache.poi.ooxml.POIXMLException;
import org.apache.poi.openxml4j.exceptions.NotOfficeXmlFileException;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.zip.ZipException;

@Component
public class ApacheDocumentParserAdapter implements ParserPort {

    public static final int MAX_EXTRACTED_CHARS = 200_000;
    private static final Logger log = LoggerFactory.getLogger(ApacheDocumentParserAdapter.class);

    @Override
    public ParsedDocument extract(MaterialFileType fileType, InputStream content) {
        Objects.requireNonNull(fileType, "fileType must not be null");
        Objects.requireNonNull(content, "content must not be null");
        return switch (fileType) {
            case MD, TXT -> extractPlainText(fileType, content);
            case PDF -> extractPdf(content);
            case DOCX -> extractDocx(content);
        };
    }

    private ParsedDocument extractPlainText(MaterialFileType fileType, InputStream content) {
        StringBuilder fullText = new StringBuilder();
        boolean truncated = false;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(content, StandardCharsets.UTF_8))) {
            char[] buffer = new char[4096];
            int read;
            while ((read = reader.read(buffer)) != -1) {
                int remaining = MAX_EXTRACTED_CHARS - fullText.length();
                if (remaining <= 0) {
                    truncated = true;
                    break;
                }
                if (read > remaining) {
                    fullText.append(buffer, 0, remaining);
                    truncated = true;
                    break;
                }
                fullText.append(buffer, 0, read);
            }
        } catch (IOException ex) {
            throw new BizException(
                    ErrorCode.MATERIAL_UNREADABLE_OR_CORRUPTED,
                    ErrorCode.MATERIAL_UNREADABLE_OR_CORRUPTED.userMessage(),
                    "Failed to read UTF-8 text stream for fileType=" + fileType,
                    ex
            );
        }

        String text = fullText.toString();
        List<ParsedSection> sections = text.isBlank()
                ? List.of()
                : List.of(new ParsedSection("section:1", text));
        return new ParsedDocument(fileType, text, sections, text.length(), truncated);
    }

    private ParsedDocument extractPdf(InputStream content) {
        Path tempPdf = null;
        try {
            tempPdf = Files.createTempFile("zxh-pdf-parse-", ".pdf");
            Files.copy(content, tempPdf, StandardCopyOption.REPLACE_EXISTING);

            try (PDDocument document = Loader.loadPDF(tempPdf.toFile(), IOUtils.createTempFileOnlyStreamCache())) {
                if (document.isEncrypted()) {
                    throw new BizException(
                            ErrorCode.MATERIAL_UNREADABLE_OR_CORRUPTED,
                            ErrorCode.MATERIAL_UNREADABLE_OR_CORRUPTED.userMessage(),
                            "Encrypted PDF is not supported"
                    );
                }
                int pageCount = document.getNumberOfPages();
                PDFTextStripper stripper = new PDFTextStripper();
                StringBuilder fullText = new StringBuilder();
                List<ParsedSection> sections = new ArrayList<>();
                boolean truncated = false;

                for (int page = 1; page <= pageCount; page++) {
                    stripper.setStartPage(page);
                    stripper.setEndPage(page);
                    String pageText = stripper.getText(document);
                    if (pageText == null) {
                        continue;
                    }
                    String trimmed = pageText.trim();
                    if (trimmed.isEmpty()) {
                        continue;
                    }
                    int separatorCost = fullText.isEmpty() ? 0 : 1;
                    int remaining = MAX_EXTRACTED_CHARS - fullText.length() - separatorCost;
                    if (remaining <= 0) {
                        truncated = true;
                        break;
                    }
                    String effectivePageText = trimmed;
                    if (effectivePageText.length() > remaining) {
                        effectivePageText = effectivePageText.substring(0, remaining);
                        truncated = true;
                    }
                    if (separatorCost > 0) {
                        fullText.append('\n');
                    }
                    fullText.append(effectivePageText);
                    sections.add(new ParsedSection("page:" + page, effectivePageText));
                    if (truncated) {
                        break;
                    }
                }
                String text = fullText.toString();
                return new ParsedDocument(MaterialFileType.PDF, text, List.copyOf(sections), text.length(), truncated);
            }
        } catch (BizException ex) {
            throw ex;
        } catch (InvalidPasswordException ex) {
            throw new BizException(
                    ErrorCode.MATERIAL_UNREADABLE_OR_CORRUPTED,
                    ErrorCode.MATERIAL_UNREADABLE_OR_CORRUPTED.userMessage(),
                    "Password-protected PDF rejected",
                    ex
            );
        } catch (IOException | RuntimeException ex) {
            throw new BizException(
                    ErrorCode.MATERIAL_UNREADABLE_OR_CORRUPTED,
                    ErrorCode.MATERIAL_UNREADABLE_OR_CORRUPTED.userMessage(),
                    "Corrupted or unreadable PDF: " + ex.getMessage(),
                    ex
            );
        } finally {
            if (tempPdf != null) {
                try {
                    Files.deleteIfExists(tempPdf);
                } catch (IOException ex) {
                    log.warn("Failed to delete temporary PDF parse file: {}", tempPdf.getFileName(), ex);
                }
            }
        }
    }

    private ParsedDocument extractDocx(InputStream content) {
        try (XWPFDocument document = new XWPFDocument(content)) {
            StringBuilder fullText = new StringBuilder();
            List<ParsedSection> sections = new ArrayList<>();
            boolean truncated = false;
            int sectionIdx = 0;

            for (IBodyElement element : document.getBodyElements()) {
                String blockText = extractBodyElementText(element);
                if (blockText.isEmpty()) {
                    continue;
                }
                int separatorCost = fullText.isEmpty() ? 0 : 1;
                int remaining = MAX_EXTRACTED_CHARS - fullText.length() - separatorCost;
                if (remaining <= 0) {
                    truncated = true;
                    break;
                }
                if (blockText.length() > remaining) {
                    blockText = blockText.substring(0, remaining);
                    truncated = true;
                }
                if (separatorCost > 0) {
                    fullText.append('\n');
                }
                fullText.append(blockText);
                sectionIdx++;
                sections.add(new ParsedSection("section:" + sectionIdx, blockText));
                if (truncated) {
                    break;
                }
            }
            String text = fullText.toString();
            return new ParsedDocument(MaterialFileType.DOCX, text, List.copyOf(sections), text.length(), truncated);
        } catch (NotOfficeXmlFileException | POIXMLException | EmptyFileException | ZipException ex) {
            throw new BizException(
                    ErrorCode.MATERIAL_UNREADABLE_OR_CORRUPTED,
                    ErrorCode.MATERIAL_UNREADABLE_OR_CORRUPTED.userMessage(),
                    "Invalid or corrupted DOCX archive: " + ex.getMessage(),
                    ex
            );
        } catch (IOException | RuntimeException ex) {
            throw new BizException(
                    ErrorCode.MATERIAL_UNREADABLE_OR_CORRUPTED,
                    ErrorCode.MATERIAL_UNREADABLE_OR_CORRUPTED.userMessage(),
                    "Failed to parse DOCX document: " + ex.getMessage(),
                    ex
            );
        }
    }

    private static String extractBodyElementText(IBodyElement element) {
        if (element instanceof XWPFParagraph paragraph) {
            String text = paragraph.getText();
            return text == null ? "" : text.trim();
        }
        if (element instanceof XWPFTable table) {
            StringBuilder sb = new StringBuilder();
            for (XWPFTableRow row : table.getRows()) {
                StringBuilder rowText = new StringBuilder();
                for (XWPFTableCell cell : row.getTableCells()) {
                    String cellText = cell.getText();
                    if (cellText != null && !cellText.isBlank()) {
                        if (!rowText.isEmpty()) {
                            rowText.append(" | ");
                        }
                        rowText.append(cellText.trim());
                    }
                }
                if (!rowText.isEmpty()) {
                    if (!sb.isEmpty()) {
                        sb.append('\n');
                    }
                    sb.append(rowText);
                }
            }
            return sb.toString();
        }
        return "";
    }
}
