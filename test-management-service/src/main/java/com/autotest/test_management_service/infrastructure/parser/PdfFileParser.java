package com.autotest.test_management_service.infrastructure.parser;

import com.autotest.test_management_service.domain.submission.FileFormat;
import com.autotest.test_management_service.domain.submission.FileMetadata;
import com.autotest.test_management_service.domain.submission.FileParser;
import com.autotest.test_management_service.domain.submission.ParsedContent;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

@Component
public final class PdfFileParser implements FileParser {

    @Override
    public boolean supports(FileFormat format) {
        return format == FileFormat.PDF;
    }

    @Override
    public ParsedContent parse(FileMetadata metadata, InputStream content) {
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(content, "content");

        try {
            byte[] bytes = readAllBytes(content);
            try (PDDocument document = Loader.loadPDF(bytes)) {
                if (document.isEncrypted()) {
                    throw new DocumentParsingException("Encrypted PDF document cannot be parsed");
                }

                // Same output as getText(); it also notes where each page starts so review findings can name the page.
                java.util.List<Integer> rawStarts = new java.util.ArrayList<>();
                java.io.StringWriter buffer = new java.io.StringWriter();
                PDFTextStripper stripper = new PDFTextStripper() {
                    @Override
                    protected void startPage(org.apache.pdfbox.pdmodel.PDPage page) throws IOException {
                        rawStarts.add(buffer.getBuffer().length());
                        super.startPage(page);
                    }
                };
                stripper.setSortByPosition(true);
                stripper.writeText(document, buffer);
                String raw = buffer.toString();
                String extractedText = raw.trim();

                if (extractedText.isBlank()) {
                    throw new DocumentParsingException("텍스트를 추출할 수 없음/OCR 필요");
                }

                int leading = raw.indexOf(extractedText);
                java.util.List<Integer> pageStarts = rawStarts.stream()
                        .map(start -> Math.max(0, Math.min(extractedText.length(), start - leading))).toList();
                return new ParsedContent(metadata, FileFormat.PDF, extractedText, bytes.length, pageStarts);
            } catch (InvalidPasswordException e) {
                throw new DocumentParsingException("Encrypted PDF document cannot be parsed", e);
            }
        } catch (DocumentParsingException e) {
            throw e;
        } catch (Exception e) {
            throw new DocumentParsingException("Failed to extract text from PDF document: " + e.getMessage(), e);
        }
    }

    private byte[] readAllBytes(InputStream inputStream) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] data = new byte[8192];
        int nRead;
        while ((nRead = inputStream.read(data, 0, data.length)) != -1) {
            buffer.write(data, 0, nRead);
        }
        return buffer.toByteArray();
    }
}