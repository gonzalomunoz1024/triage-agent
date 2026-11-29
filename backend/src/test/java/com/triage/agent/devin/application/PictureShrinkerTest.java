package com.triage.agent.devin.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Random;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

import org.junit.jupiter.api.Test;

class PictureShrinkerTest {

    static {
        Pictures.withoutAScreen();
    }

    @Test
    void aLargePictureComesBackAsAJpegWithinTheBudget() throws IOException {
        byte[] original = Pictures.noisyPng(1600, 1000);
        assertThat(original.length).isGreaterThan(1_000_000);

        long previous = original.length;
        for (long budget : new long[] {600_000, 200_000, 64 * 1024}) {
            byte[] copy = PictureShrinker.shrink(original, budget).orElseThrow();

            assertThat((long) copy.length).isLessThanOrEqualTo(budget).isLessThan(previous);
            // the budget is used, not undercut by far
            assertThat((long) copy.length).isGreaterThan(budget / 3);
            assertThat(format(copy)).isEqualTo("JPEG");
            BufferedImage decoded = decode(copy);
            assertThat(decoded.getWidth()).isLessThanOrEqualTo(1600);
            assertThat(decoded.getHeight()).isLessThanOrEqualTo(1000);
            // the shape is kept
            assertThat(decoded.getWidth() / (double) decoded.getHeight()).isBetween(1.55, 1.65);
            previous = copy.length;
        }
    }

    @Test
    void theQualityIsLoweredBeforeAnyPixelIsDropped() throws IOException {
        byte[] original = Pictures.noisyPng(800, 500);
        long best = PictureShrinker.shrink(original, Long.MAX_VALUE).orElseThrow().length;

        // a little under what the best quality takes: a lower quality is enough
        BufferedImage sameSize = decode(PictureShrinker.shrink(original, best * 9 / 10).orElseThrow());
        assertThat(sameSize.getWidth()).isEqualTo(800);
        assertThat(sameSize.getHeight()).isEqualTo(500);

        // far under it: only fewer pixels fit
        BufferedImage smaller = decode(PictureShrinker.shrink(original, best / 8).orElseThrow());
        assertThat(smaller.getWidth()).isLessThan(800);
        assertThat(smaller.getHeight()).isLessThan(500);
    }

    @Test
    void aPictureIsNeverMadeLarger() throws IOException {
        byte[] original = Pictures.noisyPng(40, 30);

        BufferedImage copy = decode(PictureShrinker.shrink(original, 10_000_000).orElseThrow());

        assertThat(copy.getWidth()).isEqualTo(40);
        assertThat(copy.getHeight()).isEqualTo(30);
    }

    @Test
    void transparentPartsBecomeWhite() throws IOException {
        BufferedImage picture = new BufferedImage(200, 120, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = picture.createGraphics();
        graphics.setColor(Color.RED);
        graphics.fillRect(0, 0, 100, 120);
        graphics.dispose();
        byte[] original = Pictures.png(picture);

        byte[] copy = PictureShrinker.shrink(original, original.length * 20L).orElseThrow();

        assertThat(format(copy)).isEqualTo("JPEG");
        BufferedImage decoded = decode(copy);
        assertThat(decoded.getColorModel().hasAlpha()).isFalse();
        Color painted = new Color(decoded.getRGB(30, 60));
        Color clear = new Color(decoded.getRGB(170, 60));
        assertThat(painted.getRed()).isGreaterThan(200);
        assertThat(painted.getGreen()).isLessThan(60);
        assertThat(clear.getRed()).isGreaterThan(240);
        assertThat(clear.getGreen()).isGreaterThan(240);
        assertThat(clear.getBlue()).isGreaterThan(240);
    }

    @Test
    void aJpegAndAGifAreReadToo() throws IOException {
        BufferedImage picture = Pictures.noise(300, 200);
        for (String format : new String[] {"jpg", "gif"}) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            assertThat(ImageIO.write(picture, format, bytes)).isTrue();

            byte[] copy = PictureShrinker.shrink(bytes.toByteArray(), 8_000).orElseThrow();

            assertThat(copy.length).isLessThanOrEqualTo(8_000);
            assertThat(format(copy)).isEqualTo("JPEG");
        }
    }

    @Test
    void whatIsNotAPictureComesBackEmpty() {
        assertThat(PictureShrinker.shrink("these bytes are not a picture".getBytes(StandardCharsets.UTF_8), 100_000))
                .isEmpty();
        // the first bytes of a PNG and nothing after them
        assertThat(PictureShrinker.shrink(new byte[] {(byte) 0x89, 'P', 'N', 'G'}, 100_000)).isEmpty();
        // WebP is not read by the JDK
        assertThat(PictureShrinker.shrink("RIFF\u0010\0\0\0WEBPVP8 ".getBytes(StandardCharsets.ISO_8859_1), 100_000))
                .isEmpty();
        assertThat(PictureShrinker.shrink(new byte[0], 100_000)).isEmpty();
        assertThat(PictureShrinker.shrink(null, 100_000)).isEmpty();
    }

    @Test
    void aBudgetNoPictureFitsComesBackEmpty() throws IOException {
        byte[] original = Pictures.noisyPng(400, 300);

        assertThat(PictureShrinker.shrink(original, 200)).isEmpty();
        assertThat(PictureShrinker.shrink(original, 0)).isEmpty();
        assertThat(PictureShrinker.shrink(original, -1)).isEmpty();
    }

    @Test
    void aPictureWithTooManyPixelsToHoldIsNotRead() throws IOException {
        // black and white at one bit a pixel: a small file and a real picture, of a little over 40 megapixels
        byte[] huge = Pictures.png(new BufferedImage(8_000, 5_001, BufferedImage.TYPE_BYTE_BINARY));
        assertThat(8_000L * 5_001L).isGreaterThan(PictureShrinker.MAX_PIXELS);
        assertThat(huge.length).isLessThan(1_000_000);

        assertThat(PictureShrinker.shrink(huge, 10_000_000)).isEmpty();

        // the same kind of picture at a size that can be held is read
        byte[] fine = Pictures.png(new BufferedImage(800, 500, BufferedImage.TYPE_BYTE_BINARY));
        assertThat(PictureShrinker.shrink(fine, 10_000_000)).isPresent();
    }

    private static BufferedImage decode(byte[] picture) throws IOException {
        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(picture));
        assertThat(decoded).as("the copy can be read back").isNotNull();
        return decoded;
    }

    private static String format(byte[] picture) throws IOException {
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(picture))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
            assertThat(readers.hasNext()).isTrue();
            ImageReader reader = readers.next();
            try {
                return reader.getFormatName().toUpperCase();
            } finally {
                reader.dispose();
            }
        }
    }

    /** Pictures made for a test, so no picture file is kept in the repository. */
    static final class Pictures {

        private Pictures() {
        }

        /**
         * Pictures are worked on as in the app, which runs without a window system. Called before the
         * first picture is made; on a Mac it also keeps the tests from showing an icon in the Dock.
         */
        static void withoutAScreen() {
            System.setProperty("java.awt.headless", "true");
        }

        /** Coloured noise, which no format packs well: the PNG takes about three bytes per pixel. */
        static BufferedImage noise(int width, int height) {
            Random random = new Random(7);
            BufferedImage picture = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    picture.setRGB(x, y, random.nextInt(0x1000000));
                }
            }
            return picture;
        }

        static byte[] noisyPng(int width, int height) throws IOException {
            return png(noise(width, height));
        }

        static byte[] png(BufferedImage picture) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            ImageIO.write(picture, "png", bytes);
            return bytes.toByteArray();
        }
    }
}
