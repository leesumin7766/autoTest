package com.autotest.test_management_service.infrastructure.parser;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

import org.springframework.stereotype.Component;

import com.autotest.test_management_service.domain.submission.FileFormat;
import com.autotest.test_management_service.domain.submission.FileMetadata;
import com.autotest.test_management_service.domain.submission.FileParser;
import com.autotest.test_management_service.domain.submission.ParsedContent;

/**
 * 텍스트 파일(.txt). 인코딩 표시(BOM)가 있으면 그대로 따르고, 없으면 UTF-8 로 읽어 보고 깨지면 한국어 Windows 기본(MS949)으로 읽는다.
 */
@Component
public final class TxtFileParser implements FileParser {
    private static final Charset MS949 = Charset.forName("x-windows-949");

    @Override
    public boolean supports(FileFormat format) {
        return format == FileFormat.TXT;
    }

    @Override
    public ParsedContent parse(FileMetadata metadata, InputStream content) {
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(content, "content");
        byte[] bytes;
        try {
            bytes = content.readAllBytes();
        } catch (IOException e) {
            throw new DocumentParsingException("Failed to read text file: " + e.getMessage(), e);
        }
        String text = decode(bytes).replace("\r\n", "\n").replace('\r', '\n').strip();
        if (text.isBlank()) {
            throw new DocumentParsingException("텍스트를 추출할 수 없음(빈 파일)");
        }
        return new ParsedContent(metadata, FileFormat.TXT, text, bytes.length);
    }

    static String decode(byte[] bytes) {
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            return new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException notUtf8) {
            return new String(bytes, MS949);
        }
    }
}
