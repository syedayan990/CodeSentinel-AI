package in.CodeSentinel.CodeSentinel_AI.github;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Phase J5: bytes of a repository file to text, with the JDK only.
 *
 * <ol>
 *   <li>A BOM decides: UTF-8 ({@code EF BB BF}), UTF-16 LE ({@code FF FE}) or UTF-16 BE ({@code FE FF}); the BOM is
 *       not part of the text.</li>
 *   <li>Any NUL byte: binary ({@link BinaryBlobException}), even when the bytes are valid UTF-8 (PostgreSQL text
 *       cannot store NUL, so such a file would fail the whole job).</li>
 *   <li>Otherwise strict UTF-8 ({@link CodingErrorAction#REPORT}): valid UTF-8 is used as is.</li>
 *   <li>If that fails: bytes that look binary (any NUL byte, or more than {@value #MAX_CONTROL_PERCENT}% control
 *       characters other than tab, CR, LF, FF) are not text: {@link BinaryBlobException}. Anything else is decoded
 *       as windows-1252 (the usual legacy encoding of source files on Windows).</li>
 * </ol>
 * A leading U+FEFF left after decoding is stripped as well. Never logs content.
 */
public final class BlobDecoder {

    static final int MAX_CONTROL_PERCENT = 10;
    static final Charset WINDOWS_1252 = Charset.forName("windows-1252");

    private BlobDecoder() {
    }

    /**
     * @throws BinaryBlobException when the bytes are binary
     */
    public static String decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        if (startsWith(bytes, 0xEF, 0xBB, 0xBF)) {
            return stripBom(new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8));
        }
        if (startsWith(bytes, 0xFF, 0xFE)) {
            return stripBom(new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE));
        }
        if (startsWith(bytes, 0xFE, 0xFF)) {
            return stripBom(new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE));
        }
        if (hasNul(bytes)) {
            // checked even for valid UTF-8: NUL is binary in practice, and PostgreSQL text cannot store it
            throw new BinaryBlobException();
        }
        try {
            return stripBom(StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString());
        } catch (CharacterCodingException e) {
            if (looksBinary(bytes)) {
                throw new BinaryBlobException();
            }
            return stripBom(new String(bytes, WINDOWS_1252));
        }
    }

    private static boolean hasNul(byte[] bytes) {
        for (byte b : bytes) {
            if (b == 0) {
                return true;
            }
        }
        return false;
    }

    /** Any NUL byte, or more than {@link #MAX_CONTROL_PERCENT}% control bytes (tab, LF, FF, CR excluded). */
    static boolean looksBinary(byte[] bytes) {
        int control = 0;
        for (byte b : bytes) {
            int c = b & 0xFF;
            if (c == 0) {
                return true;
            }
            if (c < 0x20 && c != '\t' && c != '\n' && c != '\r' && c != '\f') {
                control++;
            }
        }
        return control * 100L > (long) MAX_CONTROL_PERCENT * bytes.length;
    }

    private static boolean startsWith(byte[] bytes, int... prefix) {
        if (bytes.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if ((bytes[i] & 0xFF) != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static String stripBom(String s) {
        return !s.isEmpty() && s.charAt(0) == '﻿' ? s.substring(1) : s;
    }
}
