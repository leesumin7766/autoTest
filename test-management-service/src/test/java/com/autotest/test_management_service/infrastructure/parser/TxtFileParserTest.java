package com.autotest.test_management_service.infrastructure.parser;

import com.autotest.test_management_service.application.service.FileTypeResolver;
import com.autotest.test_management_service.domain.submission.FileFormat;
import com.autotest.test_management_service.domain.vo.SubmissionType;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TxtFileParserTest {
    @Test void utf8Ms949AndBomFilesAllReadAsTheSameText() {
        String text = "사용자 매뉴얼\r\n로그인 후 대시보드를 확인합니다.";
        String expected = "사용자 매뉴얼\n로그인 후 대시보드를 확인합니다.";
        byte[] bom = {(byte)0xEF,(byte)0xBB,(byte)0xBF};
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        byte[] withBom = new byte[bom.length + utf8.length];
        System.arraycopy(bom,0,withBom,0,3);System.arraycopy(utf8,0,withBom,3,utf8.length);
        for (byte[] bytes : new byte[][]{utf8, withBom, text.getBytes(Charset.forName("x-windows-949"))}) {
            assertEquals(expected, TxtFileParser.decode(bytes).replace("\r\n","\n"));
        }
    }

    @Test void txtUploadsAreAcceptedWhateverMimeTheBrowserSends() {
        var resolver = new FileTypeResolver();
        assertEquals(SubmissionType.TEXT, resolver.resolve("manual.txt", "text/plain"));
        assertEquals(SubmissionType.TEXT, resolver.resolve("manual.TXT", "application/octet-stream"));
        assertEquals(FileFormat.TXT, FileFormat.fromExtension("txt"));
        assertTrue(new TxtFileParser().supports(FileFormat.TXT));
    }
}
