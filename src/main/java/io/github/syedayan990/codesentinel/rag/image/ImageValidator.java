package io.github.syedayan990.codesentinel.rag.image;

import io.github.syedayan990.codesentinel.common.ApiException;
import org.springframework.http.HttpStatus;

import javax.imageio.ImageIO;
import javax.imageio.stream.ImageInputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Iterator;

/**
 * Accepts a PNG or JPEG by its first bytes, never by file name or content type, checks its size from the header
 * before decoding it, and returns a new PNG of the decoded pixels. Re-encoding drops metadata and anything appended
 * to the file.
 */
final class ImageValidator {

    static final int MAX_BYTES = 4 * 1024 * 1024;
    static final int MAX_SIDE = 4096;
    // OpenAI's high-detail processing first fits an image into 2048 x 2048, so more pixels add cost, not text.
    static final int SEND_SIDE = 2048;

    static final String INVALID_IMAGE = "INVALID_IMAGE";
    static final String IMAGE_TOO_LARGE = "IMAGE_TOO_LARGE";

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};

    private ImageValidator() {
    }

    static byte[] prepare(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw invalid();
        }
        if (bytes.length > MAX_BYTES) {
            throw tooLarge("larger than 4 MB");
        }
        String format = startsWith(bytes, PNG) ? "png" : startsWith(bytes, JPEG) ? "jpeg" : null;
        if (format == null) {
            throw invalid();
        }
        return encode(scaled(decode(bytes, format)));
    }

    private static BufferedImage decode(byte[] bytes, String format) {
        Iterator<javax.imageio.ImageReader> readers = ImageIO.getImageReadersByFormatName(format);
        if (!readers.hasNext()) {
            throw invalid();
        }
        javax.imageio.ImageReader reader = readers.next();
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            reader.setInput(in, true, true);
            int width = reader.getWidth(0);
            int height = reader.getHeight(0);
            if (width < 1 || height < 1) {
                throw invalid();
            }
            // Checked from the header, so a small file that claims a huge image is never decoded
            if (Math.max(width, height) > MAX_SIDE) {
                throw tooLarge("larger than " + MAX_SIDE + " pixels on a side");
            }
            BufferedImage image = reader.read(0);
            if (image == null) {
                throw invalid();
            }
            return image;
        } catch (ApiException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw invalid();
        } finally {
            reader.dispose();
        }
    }

    static BufferedImage scaled(BufferedImage image) {
        int width = image.getWidth();
        int height = image.getHeight();
        double factor = Math.min(1.0, (double) SEND_SIDE / Math.max(width, height));
        int w = Math.max(1, (int) Math.round(width * factor));
        int h = Math.max(1, (int) Math.round(height * factor));
        // Always redrawn into plain RGB on white, so unusual colour models and transparency read the same
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, w, h);
            g.drawImage(image, 0, 0, w, h, null);
        } finally {
            g.dispose();
        }
        return out;
    }

    private static byte[] encode(BufferedImage image) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            if (!ImageIO.write(image, "png", out)) {
                throw invalid();
            }
        } catch (IOException e) {
            throw invalid();
        }
        return out.toByteArray();
    }

    private static boolean startsWith(byte[] bytes, byte[] prefix) {
        return bytes.length >= prefix.length && Arrays.equals(bytes, 0, prefix.length, prefix, 0, prefix.length);
    }

    static ApiException invalid() {
        return new ApiException(HttpStatus.BAD_REQUEST, INVALID_IMAGE,
                "This file can't be read as an image. Use a PNG or JPEG image.");
    }

    private static ApiException tooLarge(String what) {
        return new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, IMAGE_TOO_LARGE,
                "The image is " + what + ". Use a smaller image.");
    }
}
