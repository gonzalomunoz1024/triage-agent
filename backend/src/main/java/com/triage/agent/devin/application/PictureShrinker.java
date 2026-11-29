package com.triage.agent.devin.application;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.Optional;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/**
 * Makes a smaller copy of a picture, for a connection that refuses the picture at its own size.
 * The copy is a JPEG: transparent parts become white, the quality is lowered first, and only when
 * that is not enough are pixels dropped, because small text is lost that way. It uses the JDK only,
 * so it reads PNG, JPEG and GIF but not WebP.
 *
 * <p>The work blocks and takes memory in proportion to the picture, so it runs on a worker thread.
 */
final class PictureShrinker {

    /** A picture with more pixels than this is not decoded: it would take hundreds of megabytes. */
    static final long MAX_PIXELS = 40_000_000L;
    /** The quality of a copy that has fewer pixels. */
    private static final float SMALLER_QUALITY = 0.7f;
    /** Tried in this order with every pixel kept. */
    private static final float[] QUALITIES = {0.85f, SMALLER_QUALITY, 0.55f};
    /** A copy whose longer side is shorter than this shows nothing. */
    private static final int MIN_SIDE = 32;

    private PictureShrinker() {
    }

    /**
     * @param original the picture as it was given: PNG, JPEG or GIF (the first frame of an animation)
     * @param budget   the largest size the copy may have, in bytes
     * @return a JPEG of at most {@code budget} bytes, never with more pixels than the original; empty when
     *         the picture cannot be read or cannot be made that small
     */
    static Optional<byte[]> shrink(byte[] original, long budget) {
        if (original == null || original.length == 0 || budget <= 0) {
            return Optional.empty();
        }
        try {
            BufferedImage picture = flatten(read(original));
            // first with every pixel kept, at a falling quality
            long size = 0;
            for (float quality : QUALITIES) {
                byte[] copy = jpeg(picture, quality);
                if (copy.length <= budget) {
                    return Optional.of(copy);
                }
                if (quality >= SMALLER_QUALITY) {
                    // what the picture takes at the quality the copies with fewer pixels are written at
                    size = copy.length;
                }
            }
            // then with fewer and fewer pixels. At one quality a JPEG's size goes about with its number
            // of pixels, so each step aims a little under the budget and is at least a clear step down
            double scale = 1;
            while (true) {
                scale *= Math.min(0.85, Math.sqrt((double) budget / size) * 0.95);
                int width = (int) Math.round(picture.getWidth() * scale);
                int height = (int) Math.round(picture.getHeight() * scale);
                if (width < 1 || height < 1 || Math.max(width, height) < MIN_SIDE) {
                    return Optional.empty();
                }
                byte[] copy = jpeg(scale(picture, width, height), SMALLER_QUALITY);
                if (copy.length <= budget) {
                    return Optional.of(copy);
                }
                size = copy.length;
            }
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            // not a picture this JDK reads, a damaged one, or one too large to hold: there is no copy
            return Optional.empty();
        }
    }

    /** Reads the picture, after checking its size from the header alone. */
    private static BufferedImage read(byte[] original) throws IOException {
        try (ImageInputStream in = new MemoryCacheImageInputStream(new ByteArrayInputStream(original))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) {
                throw new IOException("not a picture format this JDK reads");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                if (pixels <= 0 || pixels > MAX_PIXELS) {
                    throw new IOException("the picture has " + pixels + " pixels");
                }
                return reader.read(0);
            } finally {
                reader.dispose();
            }
        }
    }

    /** The same picture as plain RGB on white, which is what a JPEG can hold. */
    private static BufferedImage flatten(BufferedImage picture) {
        return draw(picture, picture.getWidth(), picture.getHeight(),
                RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
    }

    /**
     * Halves the picture while it stays at least as large as asked, then takes the last step with
     * bicubic sampling. One large step would skip pixels, and thin lines and small text with them.
     */
    private static BufferedImage scale(BufferedImage picture, int width, int height) {
        BufferedImage current = picture;
        while (current.getWidth() / 2 >= width && current.getHeight() / 2 >= height) {
            current = draw(current, current.getWidth() / 2, current.getHeight() / 2,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        }
        return current.getWidth() == width && current.getHeight() == height ? current
                : draw(current, width, height, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
    }

    private static BufferedImage draw(BufferedImage picture, int width, int height, Object interpolation) {
        BufferedImage target = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = target.createGraphics();
        try {
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, width, height);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, interpolation);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            graphics.drawImage(picture, 0, 0, width, height, null);
        } finally {
            graphics.dispose();
        }
        return target;
    }

    private static byte[] jpeg(BufferedImage picture, float quality) throws IOException {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) {
            throw new IOException("this JDK cannot write a JPEG");
        }
        ImageWriter writer = writers.next();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (MemoryCacheImageOutputStream out = new MemoryCacheImageOutputStream(bytes)) {
            ImageWriteParam settings = writer.getDefaultWriteParam();
            settings.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            settings.setCompressionQuality(quality);
            writer.setOutput(out);
            writer.write(null, new IIOImage(picture, null, null), settings);
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }
}
