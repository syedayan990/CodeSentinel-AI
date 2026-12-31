package io.github.syedayan990.codesentinel.rag.image;

import io.github.syedayan990.codesentinel.common.ApiException;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Generated images only; nothing is read from disk or sent anywhere. */
class ImageValidatorTest {

    static byte[] image(String format, int width, int height) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, width, height);
        g.setColor(Color.BLACK);
        g.drawString("NullPointerException at OwnerController.java:42", 5, Math.min(20, height - 1));
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ImageIO.write(image, format, out);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }

    private static BufferedImage decoded(byte[] png) throws IOException {
        return ImageIO.read(new ByteArrayInputStream(png));
    }

    private static void assertRefused(byte[] bytes, String code) {
        assertThatThrownBy(() -> ImageValidator.prepare(bytes))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(code));
    }

    private static boolean contains(byte[] haystack, byte[] needle) {
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            if (Arrays.equals(haystack, i, i + needle.length, needle, 0, needle.length)) {
                return true;
            }
        }
        return false;
    }

    @Test
    void pngAndJpegComeBackAsANewPngOfTheSameSize() throws IOException {
        for (String format : new String[] {"png", "jpg"}) {
            byte[] out = ImageValidator.prepare(image(format, 400, 120));
            assertThat(Arrays.copyOf(out, 4)).containsExactly(0x89, 'P', 'N', 'G');
            assertThat(decoded(out).getWidth()).isEqualTo(400);
            assertThat(decoded(out).getHeight()).isEqualTo(120);
        }
    }

    @Test
    void otherFormatsTextAndBrokenFilesAreRefusedByTheirBytes() {
        assertRefused(image("gif", 50, 50), ImageValidator.INVALID_IMAGE);
        assertRefused(image("bmp", 50, 50), ImageValidator.INVALID_IMAGE);
        assertRefused("<svg onload=alert(1)>".getBytes(StandardCharsets.UTF_8), ImageValidator.INVALID_IMAGE);
        assertRefused(new byte[0], ImageValidator.INVALID_IMAGE);
        assertRefused(null, ImageValidator.INVALID_IMAGE);
        // the right magic bytes followed by something that is not an image
        byte[] fakePng = Arrays.copyOf(image("png", 10, 10), 16);
        assertRefused(fakePng, ImageValidator.INVALID_IMAGE);
    }

    @Test
    void dataAppendedToAValidImageIsDroppedByTheReEncode() {
        byte[] tail = "PK\u0003\u0004<script>fetch('https://evil.example')</script>".getBytes(StandardCharsets.UTF_8);
        byte[] png = image("png", 200, 60);
        byte[] polyglot = Arrays.copyOf(png, png.length + tail.length);
        System.arraycopy(tail, 0, polyglot, png.length, tail.length);

        byte[] out = ImageValidator.prepare(polyglot);
        assertThat(contains(polyglot, tail)).isTrue();
        assertThat(contains(out, tail)).isFalse();
        assertThat(contains(out, "evil.example".getBytes(StandardCharsets.UTF_8))).isFalse();
    }

    @Test
    void tooManyBytesOrPixelsAreRefusedAsTooLarge() {
        byte[] huge = Arrays.copyOf(image("png", 10, 10), ImageValidator.MAX_BYTES + 1);
        assertRefused(huge, ImageValidator.IMAGE_TOO_LARGE);
        // tiny on disk, but wider than the limit
        assertRefused(image("png", ImageValidator.MAX_SIDE + 1, 2), ImageValidator.IMAGE_TOO_LARGE);
    }

    @Test
    void largeImagesAreScaledDownToTheSendSizeAndSmallOnesAreNeverScaledUp() throws IOException {
        BufferedImage big = decoded(ImageValidator.prepare(image("png", 3000, 1000)));
        assertThat(big.getWidth()).isEqualTo(ImageValidator.SEND_SIDE);
        assertThat(big.getHeight()).isEqualTo(683);
        BufferedImage small = decoded(ImageValidator.prepare(image("png", 300, 1000)));
        assertThat(small.getHeight()).isEqualTo(1000);
    }
}
