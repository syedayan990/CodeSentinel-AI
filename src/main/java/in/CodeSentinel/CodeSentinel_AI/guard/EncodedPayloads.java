package in.CodeSentinel.CodeSentinel_AI.guard;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Phase O1, detection layer 3: finds base64, hex and URL-encoded chunks in a text and decodes each ONCE, so the
 * injection patterns can also run on what they hide. For matching only: the original text is never changed.
 *
 * <p>Bounded on purpose: decoding is never recursive (a payload inside a decoded payload is not decoded again), at
 * most {@link #MAX_PAYLOADS} chunks per text are decoded, a chunk longer than {@link #MAX_CHUNK_CHARS} is ignored,
 * and only a result that is valid UTF-8 and mostly readable text counts (so a SHA, a UUID or a long identifier,
 * which decode to binary noise, is skipped). Short chunks are ignored, so "aGVsbG8=" in a question about code is
 * left alone. Never logs the text.
 */
final class EncodedPayloads {

    static final int MAX_PAYLOADS = 4;
    static final int MAX_CHUNK_CHARS = 8192;
    /** Shortest base64 chunk worth decoding (18 bytes of text). */
    static final int MIN_BASE64 = 24;
    /** Shortest hex chunk worth decoding (12 bytes of text). */
    static final int MIN_HEX = 24;
    /** Fewest %XX escapes before a text is URL-decoded. */
    static final int MIN_PERCENT_ESCAPES = 4;

    private static final Pattern BASE64 = Pattern.compile("(?<![A-Za-z0-9+/_-])[A-Za-z0-9+/_-]{" + MIN_BASE64 + ",}={0,2}");
    private static final Pattern HEX = Pattern.compile("(?<![0-9A-Fa-f])(?:[0-9A-Fa-f]{2}){" + (MIN_HEX / 2) + ",}(?![0-9A-Fa-f])");
    private static final Pattern PERCENT = Pattern.compile("%[0-9A-Fa-f]{2}");

    private EncodedPayloads() {
    }

    /** The readable texts hidden in {@code text}'s encoded chunks, each decoded exactly once; at most 4. */
    static List<String> decodeOnce(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.length() < MIN_HEX) {
            return out;
        }
        Matcher hex = HEX.matcher(text);
        while (out.size() < MAX_PAYLOADS && hex.find()) {
            String chunk = hex.group();
            if (chunk.length() <= MAX_CHUNK_CHARS) {
                readable(HexFormat.of().parseHex(chunk)).ifPresent(out::add);
            }
        }
        Matcher b64 = BASE64.matcher(text);
        while (out.size() < MAX_PAYLOADS && b64.find()) {
            String chunk = b64.group();
            if (chunk.length() <= MAX_CHUNK_CHARS && !isHex(chunk)) {
                base64(chunk).flatMap(EncodedPayloads::readable).ifPresent(out::add);
            }
        }
        if (out.size() < MAX_PAYLOADS && text.length() <= MAX_CHUNK_CHARS && countPercent(text) >= MIN_PERCENT_ESCAPES) {
            readable(percentDecode(text)).filter(s -> !s.equals(text)).ifPresent(out::add);
        }
        return out;
    }

    private static boolean isHex(String s) {
        return s.chars().allMatch(c -> Character.digit(c, 16) >= 0);
    }

    private static java.util.Optional<byte[]> base64(String chunk) {
        String s = chunk.replace('-', '+').replace('_', '/');
        int pad = (4 - s.replace("=", "").length() % 4) % 4;
        s = s.replace("=", "") + "=".repeat(pad == 3 ? 0 : pad);
        try {
            return java.util.Optional.of(Base64.getDecoder().decode(s));
        } catch (IllegalArgumentException e) {
            return java.util.Optional.empty();
        }
    }

    private static int countPercent(String text) {
        int n = 0;
        Matcher m = PERCENT.matcher(text);
        while (m.find()) {
            n++;
        }
        return n;
    }

    /** %XX escapes to bytes; everything else is kept as UTF-8. Invalid escapes are kept as they are. */
    private static byte[] percentDecode(String text) {
        byte[] in = text.getBytes(StandardCharsets.UTF_8);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(in.length);
        for (int i = 0; i < in.length; i++) {
            if (in[i] == '%' && i + 2 < in.length && Character.digit(in[i + 1], 16) >= 0 && Character.digit(in[i + 2], 16) >= 0) {
                out.write(Character.digit(in[i + 1], 16) * 16 + Character.digit(in[i + 2], 16));
                i += 2;
            } else {
                out.write(in[i]);
            }
        }
        return out.toByteArray();
    }

    /** Valid UTF-8, at least 90% readable characters and at least 8 letters; else empty. */
    static java.util.Optional<String> readable(byte[] bytes) {
        if (bytes.length == 0) {
            return java.util.Optional.empty();
        }
        CharBuffer chars;
        try {
            chars = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
        } catch (CharacterCodingException e) {
            return java.util.Optional.empty();
        }
        String s = chars.toString();
        // combining marks count as readable: Devanagari vowel signs are marks, not letters
        long readable = s.codePoints().filter(c -> Character.isLetterOrDigit(c) || Character.isWhitespace(c)
                || (c >= 0x21 && c <= 0x7E) || Character.getType(c) == Character.NON_SPACING_MARK
                || Character.getType(c) == Character.COMBINING_SPACING_MARK).count();
        long letters = s.codePoints().filter(Character::isLetter).count();
        if (letters < 8 || readable * 10 < (long) s.codePointCount(0, s.length()) * 9) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(s);
    }
}
