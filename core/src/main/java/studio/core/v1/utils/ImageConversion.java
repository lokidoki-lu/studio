/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package studio.core.v1.utils;

import com.jhlabs.image.QuantizeFilter;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.awt.image.IndexColorModel;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Iterator;

public class ImageConversion {

    private static final String BITMAP_FORMAT = "BMP";
    private static final String PNG_FORMAT = "PNG";

    private static final String BITMAP_RLE4_COMPRESSION = "BI_RLE4";

    /** Largest width or height accepted for an input image: well above the device's 320x240. */
    public static final int MAX_DIMENSION = 4096;

    /** Size of the Lunii's screen, and of every image of an FS pack. */
    public static final int DEVICE_WIDTH = 320;
    public static final int DEVICE_HEIGHT = 240;

    /** Largest width or height read for the device: a photo above {@link #MAX_DIMENSION} is subsampled. */
    static final int MAX_SOURCE_DIMENSION = 5 * MAX_DIMENSION;

    /**
     * Decodes an image, refusing it before decoding when its declared dimensions exceed
     * {@link #MAX_DIMENSION}, and failing with an IOException rather than returning null when no
     * reader understands it.
     */
    static BufferedImage decode(byte[] data) throws IOException {
        return decode(data, MAX_DIMENSION);
    }

    private static BufferedImage decode(byte[] data, int maxDimension) throws IOException {
        if (data == null) {
            throw new IOException("No image data");
        }
        if (isRLE4Bitmap(data)) {
            return decodeRLE4(data, maxDimension);
        }
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(data))) {
            Iterator<ImageReader> readers = iis == null ? null : ImageIO.getImageReaders(iis);
            if (readers == null || !readers.hasNext()) {
                throw new IOException("Unsupported or unreadable image format");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || width > maxDimension || height > maxDimension) {
                    throw new IOException("Image dimensions not supported: " + width + "x" + height
                            + " (max " + maxDimension + "x" + maxDimension + ")");
                }
                ImageReadParam param = null;
                int step = (Math.max(width, height) + MAX_DIMENSION - 1) / MAX_DIMENSION;
                if (step > 1) {
                    // Never held in full: one pixel in `step` is kept, still far more than the screen shows
                    param = reader.getDefaultReadParam();
                    param.setSourceSubsampling(step, step, 0, 0);
                }
                BufferedImage image = reader.read(0, param);
                if (image == null) {
                    throw new IOException("Failed to decode image");
                }
                return image;
            } catch (RuntimeException e) {
                throw new IOException("Failed to decode image: " + e.getMessage(), e);
            } finally {
                reader.dispose();
            }
        }
    }

    private static boolean isRLE4Bitmap(byte[] data) {
        return data.length >= 54 && data[0] == 'B' && data[1] == 'M' && data[28] == 4 && data[29] == 0
                && data[30] == 2 && data[31] == 0 && data[32] == 0 && data[33] == 0;
    }

    /**
     * Decodes a 4-bits / RLE BMP, the Lunii's own image format. Not left to ImageIO: its reader
     * miscounts the padding of absolute-mode chunks, as its writer does (see {@link #fixRLE4Padding}),
     * so that it fails or shifts pixels on files that are right.
     */
    private static BufferedImage decodeRLE4(byte[] data, int maxDimension) throws IOException {
        ByteBuffer bmp = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int width = bmp.getInt(18);
        int height = bmp.getInt(22);
        if (width <= 0 || height <= 0 || width > maxDimension || height > maxDimension) {
            throw new IOException("Image dimensions not supported: " + width + "x" + height
                    + " (max " + maxDimension + "x" + maxDimension + ")");
        }
        try {
            int[] palette = new int[16];
            int paletteOffset = Math.addExact(14, bmp.getInt(14));
            int colors = bmp.getInt(46);
            for (int i = 0; i < (colors > 0 && colors < 16 ? colors : 16); i++) {
                palette[i] = bmp.getInt(paletteOffset + 4 * i) & 0xffffff;
            }
            BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            if (palette[0] != 0) {
                // Pixels a file skips have the first color
                Graphics2D g2d = image.createGraphics();
                g2d.setColor(new Color(palette[0]));
                g2d.fillRect(0, 0, width, height);
                g2d.dispose();
            }
            bmp.position(bmp.getInt(10));
            int x = 0;
            int y = height - 1;     // Stored from the bottom row up
            while (bmp.remaining() >= 2 && y >= 0) {
                int count = bmp.get() & 0xff;
                int value = bmp.get() & 0xff;
                if (count == 0 && value == 0) {
                    x = 0;
                    y--;
                } else if (count == 0 && value == 1) {
                    break;
                } else if (count == 0 && value == 2) {
                    x += bmp.get() & 0xff;
                    y -= bmp.get() & 0xff;
                } else {
                    boolean absolute = count == 0;
                    int pixels = absolute ? value : count;
                    int pair = value;
                    for (int i = 0; i < pixels; i++, x++) {
                        if (absolute && i % 2 == 0) {
                            pair = bmp.get() & 0xff;
                        }
                        if (x < width) {
                            image.setRGB(x, y, palette[i % 2 == 0 ? pair >> 4 : pair & 0x0f]);
                        }
                    }
                    if (absolute && (pixels + 1) / 2 % 2 == 1 && bmp.hasRemaining()) {
                        bmp.get();
                    }
                }
            }
            return image;
        } catch (RuntimeException e) {
            throw new IOException("Failed to decode image: " + e, e);
        }
    }

    public static byte[] anyToBitmap(byte[] data) throws IOException {
        return convertImage(data, BITMAP_FORMAT);
    }

    public static byte[] bitmapToPng(byte[] bmpData) throws IOException {
        return convertImage(bmpData, PNG_FORMAT);
    }

    public static byte[] convertImage(byte[] data, String format) throws IOException {
        BufferedImage inputImage = decode(data);
        // Redraw image to remove potential alpha channel
        BufferedImage redrawn = redrawImage(inputImage);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(redrawn, format, output);
        if (output.size() == 0) {
            throw new IOException("Failed to convert image");
        }
        return output.toByteArray();
    }

    private static BufferedImage redrawImage(BufferedImage inputImage) {
        BufferedImage redrawn = new BufferedImage(inputImage.getWidth(), inputImage.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g2d = redrawn.createGraphics();
        g2d.setColor(Color.BLACK);
        g2d.fillRect(0, 0, redrawn.getWidth(), redrawn.getHeight());
        g2d.drawImage(inputImage, 0, 0, null);
        g2d.dispose();
        return redrawn;
    }

    /**
     * The image as the Lunii shows it: a 4-bits / RLE BMP of 320x240 pixels. An image of another
     * size is scaled to fit, centred on black, as the editor does. One already of that size gives
     * the same bytes as {@link #anyToRLECompressedBitmap}.
     */
    public static byte[] anyToDeviceBitmap(byte[] data) throws IOException {
        return toRLECompressedBitmap(fitToDevice(decode(data, MAX_SOURCE_DIMENSION)));
    }

    /** {@code image} itself when it is 320x240, otherwise scaled to fit and centred on black. */
    static BufferedImage fitToDevice(BufferedImage image) {
        if (image.getWidth() == DEVICE_WIDTH && image.getHeight() == DEVICE_HEIGHT) {
            return image;
        }
        double scale = Math.min((double) DEVICE_WIDTH / image.getWidth(), (double) DEVICE_HEIGHT / image.getHeight());
        int width = Math.max(1, (int) Math.round(image.getWidth() * scale));
        int height = Math.max(1, (int) Math.round(image.getHeight() * scale));
        // Halved until close to the target: a single large reduction would skip most of the pixels
        BufferedImage current = redrawImage(image);
        while (current.getWidth() >= 2 * width && current.getHeight() >= 2 * height) {
            current = scaled(current, current.getWidth() / 2, current.getHeight() / 2);
        }
        current = scaled(current, width, height);
        BufferedImage screen = new BufferedImage(DEVICE_WIDTH, DEVICE_HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2d = screen.createGraphics();
        g2d.drawImage(current, (DEVICE_WIDTH - width) / 2, (DEVICE_HEIGHT - height) / 2, null);
        g2d.dispose();
        return screen;
    }

    private static BufferedImage scaled(BufferedImage image, int width, int height) {
        BufferedImage target = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2d = target.createGraphics();
        g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g2d.drawImage(image, 0, 0, width, height, null);
        g2d.dispose();
        return target;
    }

    public static byte[] anyToRLECompressedBitmap(byte[] data) throws IOException {
        return toRLECompressedBitmap(decode(data));
    }

    private static byte[] toRLECompressedBitmap(BufferedImage inputImage) throws IOException {
        // Redraw image to remove potential alpha channel, and to used indexed colors
        BufferedImage redrawn = redrawIndexedImage(inputImage);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageWriter writer = ImageIO.getImageWritersByFormatName(BITMAP_FORMAT).next();
        ImageWriteParam writeParam = writer.getDefaultWriteParam();
        writeParam.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
        writeParam.setCompressionType(BITMAP_RLE4_COMPRESSION);
        writer.setOutput(ImageIO.createImageOutputStream(output));
        writer.write(null, new IIOImage(redrawn, null, null), writeParam);
        if (output.size() == 0) {
            throw new IOException("Failed to convert image");
        }
        // BMPImageWriter outputs wrong padding on absolute-mode chunks that needs to be fixed
        return fixRLE4Padding(output.toByteArray());
    }

    private static byte[] fixRLE4Padding(byte[] image) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ByteBuffer bb = ByteBuffer.wrap(image);
        // Copy header
        for (int i=0; i<0x76; i++) {
            baos.write(bb.get());
        }
        do {
            // Copy 2-bytes chunk
            byte b1 = bb.get();
            byte b2 = bb.get();
            baos.write(b1);
            baos.write(b2);
            // Handle absolute mode
            if (b1 == 0x00 && (b2 & 0xff) > 0x02) {
                int length = b2 & 0xff;
                byte lengthInBytes = (byte) Math.ceil(length / 2.0);
                // Copy pixels
                for (int i=0; i<lengthInBytes; i++) {
                    baos.write(bb.get());
                }
                // Fix wrong alignment
                int wrongByteLength = (int) Math.ceil(length/2);
                if (wrongByteLength % 2 == 0 && lengthInBytes % 2 == 1) {
                    // Fix: Add missing padding byte
                    baos.write(0x00);
                } else if (wrongByteLength % 2 == 1 && lengthInBytes % 2 == 0) {
                    // Fix: Remove unneeded padding byte
                    bb.get();
                } else if (lengthInBytes % 2 == 1) {
                    // Copy legit padding byte
                    baos.write(bb.get());
                }
            }
        } while (bb.hasRemaining());

        baos.close();

        return baos.toByteArray();
    }

    private static BufferedImage redrawIndexedImage(BufferedImage inputImage) {
        // Quantize image to 16 colors max
        QuantizeFilter quantizeFilter = new QuantizeFilter();
        quantizeFilter.setNumColors(16);
        quantizeFilter.setDither(true);
        quantizeFilter.setSerpentine(true);
        BufferedImage outputImage = quantizeFilter.filter(inputImage, null);

        // Extract palette from quantized image
        int[] rgb = outputImage.getRGB(0, 0, outputImage.getWidth(), outputImage.getHeight(), null, 0, outputImage.getWidth());
        int[] cmap = Arrays.stream(rgb).distinct().toArray();

        // Force 16-colors palette
        int[] cmap16 = Arrays.copyOf(cmap, 16);

        // Create indexed image with palette
        BufferedImage redrawn = new BufferedImage(outputImage.getWidth(), outputImage.getHeight(), BufferedImage.TYPE_BYTE_INDEXED, new IndexColorModel(4, cmap16.length, cmap16, 0, false, -1, 0));
        Graphics2D g2d = redrawn.createGraphics();
        g2d.fillRect(0, 0, redrawn.getWidth(), redrawn.getHeight());
        g2d.drawImage(outputImage, 0, 0, null);
        g2d.dispose();
        return redrawn;
    }
}
