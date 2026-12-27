package in.CodeSentinel.CodeSentinel_AI.github;

import in.CodeSentinel.CodeSentinel_AI.guard.SecretScanner;
import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Phase J5: bytes to text with the JDK only (BOM, strict UTF-8, windows-1252, binary). */
class BlobDecoderTest {

    private static byte[] withPrefix(byte[] prefix, byte[] body) {
        byte[] out = new byte[prefix.length + body.length];
        System.arraycopy(prefix, 0, out, 0, prefix.length);
        System.arraycopy(body, 0, out, prefix.length, body.length);
        return out;
    }

    @Test
    void utf8WithoutABomIsUsedAsIs() {
        assertThat(BlobDecoder.decode("héllo — ✓ 日本".getBytes(StandardCharsets.UTF_8))).isEqualTo("héllo — ✓ 日本");
    }

    @Test
    void utf8WithABomLosesTheBom() {
        byte[] bytes = withPrefix(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF},
                "server:\n  port: 8080".getBytes(StandardCharsets.UTF_8));
        assertThat(BlobDecoder.decode(bytes)).isEqualTo("server:\n  port: 8080").doesNotStartWith("﻿");
    }

    @Test
    void utf16LittleAndBigEndianWithABom() {
        assertThat(BlobDecoder.decode(withPrefix(new byte[]{(byte) 0xFF, (byte) 0xFE},
                "class É {}".getBytes(StandardCharsets.UTF_16LE)))).isEqualTo("class É {}");
        assertThat(BlobDecoder.decode(withPrefix(new byte[]{(byte) 0xFE, (byte) 0xFF},
                "class É {}".getBytes(StandardCharsets.UTF_16BE)))).isEqualTo("class É {}");
    }

    @Test
    void windows1252TextWithEAcuteIsNotGarbage() {
        byte[] bytes = "// Résumé: café\nint x = 1; // 20 €".getBytes(Charset.forName("windows-1252"));
        assertThat(BlobDecoder.decode(bytes)).isEqualTo("// Résumé: café\nint x = 1; // 20 €").doesNotContain("�");
    }

    @Test
    void binaryBytesAreSkippedNotDecoded() {
        assertThatThrownBy(() -> BlobDecoder.decode(new byte[]{'a', 0, 'b'})).isInstanceOf(BinaryBlobException.class);
        byte[] controls = new byte[100];
        for (int i = 0; i < controls.length; i++) {
            controls[i] = (byte) (i % 2 == 0 ? 0x01 : 0xC3);      // invalid UTF-8, half control bytes
        }
        assertThat(BlobDecoder.looksBinary(controls)).isTrue();
        assertThatThrownBy(() -> BlobDecoder.decode(controls)).isInstanceOf(BinaryBlobException.class);
        assertThat(new BinaryBlobException().getMessage()).isEqualTo("binary content");
    }

    @Test
    void tabsAndLineBreaksAreNotControlNoise() {
        assertThat(BlobDecoder.looksBinary("a\tb\r\nc\fd".getBytes(StandardCharsets.US_ASCII))).isFalse();
        assertThat(BlobDecoder.decode(new byte[0])).isEmpty();
        assertThat(BlobDecoder.decode(null)).isEmpty();
    }

    @Test
    void secretMaskingStillWorksOnDecodedText() {
        byte[] bytes = withPrefix(new byte[]{(byte) 0xFF, (byte) 0xFE},
                "aws:\n  access-key: AKIAIOSFODNN7EXAMPLE\n  note: café".getBytes(StandardCharsets.UTF_16LE));
        String text = BlobDecoder.decode(bytes);
        String masked = SecretScanner.mask(text);
        assertThat(masked).doesNotContain("AKIAIOSFODNN7EXAMPLE").contains("note: café");

        String legacy = BlobDecoder.decode("password: hunter2-très-secret\n".getBytes(Charset.forName("windows-1252")));
        assertThat(SecretScanner.mask(legacy)).doesNotContain("hunter2-très-secret");
    }
}
