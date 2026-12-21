package com.autotest.test_management_service.infrastructure.parser;

import com.autotest.test_management_service.domain.submission.FileMetadata;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PdfFileParserTest {
    @Test void pageStartsPointAtEachPagesTextAndTheTextIsUnchanged() throws Exception {
        byte[] pdf;
        try (var document = new PDDocument(); var out = new ByteArrayOutputStream()) {
            for (String line : new String[]{"First page login", "Second page users", "Third page logs"}) {
                var page = new PDPage();
                document.addPage(page);
                try (var stream = new PDPageContentStream(document, page)) {
                    stream.beginText();
                    stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    stream.newLineAtOffset(72, 700);
                    stream.showText(line);
                    stream.endText();
                }
            }
            document.save(out);
            pdf = out.toByteArray();
        }
        var metadata = new FileMetadata("pages.pdf", pdf.length, "x", "application/pdf");
        var parsed = new PdfFileParser().parse(metadata, new ByteArrayInputStream(pdf));
        String text = parsed.extractedText();
        assertEquals(3, parsed.pageStarts().size());
        assertEquals(0, parsed.pageStarts().get(0));
        assertTrue(text.startsWith("Second page users", parsed.pageStarts().get(1)), text);
        assertTrue(text.startsWith("Third page logs", parsed.pageStarts().get(2)), text);
        // 쪽 위치를 기록해도 추출 글자는 예전(getText().trim())과 같다 — 이미 받은 문서의 digest 가 그대로 맞는다
        try (var document = org.apache.pdfbox.Loader.loadPDF(pdf)) {
            var stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            assertEquals(stripper.getText(document).trim(), text);
        }
    }
}
