/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package studio.core.v1.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Images of any size, for the Lunii's 320x240 screen")
class DeviceImageTest {

    private static byte[] white(int width, int height, String format) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, width, height);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, format, out);
        return out.toByteArray();
    }

    private static BufferedImage prepared(byte[] data, String mimeType) throws Exception {
        byte[] bmp = PackAssetsCompression.prepareImageFirmware2dot4(data, mimeType, "x");
        assertEquals(4, bmp[28]);
        assertEquals(2, bmp[30]);
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(bmp));
        assertEquals(320, image.getWidth());
        assertEquals(240, image.getHeight());
        return image;
    }

    private static boolean isWhite(BufferedImage image, int x, int y) {
        return (image.getRGB(x, y) & 0xff) > 200;
    }

    @Test
    @DisplayName("a square image is centred between two black bands")
    void squareIsCentred() throws Exception {
        for (int side : new int[]{40, 300, 752, 5000}) {
            BufferedImage image = prepared(white(side, side, "png"), "image/png");
            assertTrue(isWhite(image, 160, 2) && isWhite(image, 160, 237) && isWhite(image, 43, 120) && isWhite(image, 276, 120), "side " + side);
            assertTrue(!isWhite(image, 36, 120) && !isWhite(image, 283, 120), "side " + side);
        }
    }

    @Test
    @DisplayName("a wide image is centred between two black bands, a very thin one keeps a pixel")
    void wideIsCentred() throws Exception {
        BufferedImage image = prepared(white(640, 240, "jpg"), "image/jpeg");
        assertTrue(isWhite(image, 2, 120) && isWhite(image, 317, 120));
        assertTrue(!isWhite(image, 160, 55) && !isWhite(image, 160, 185));
        prepared(white(2000, 1, "png"), "image/png");
    }

    @Test
    @DisplayName("a 4-bits / RLE BMP is resized when it is not 320x240, and otherwise kept byte for byte")
    void rleBitmap() throws Exception {
        prepared(ImageConversion.anyToRLECompressedBitmap(white(300, 220, "png")), "image/bmp");
        byte[] right = ImageConversion.anyToRLECompressedBitmap(white(320, 240, "png"));
        assertSame(right, PackAssetsCompression.prepareImageFirmware2dot4(right, "image/bmp", "x"));
    }

    @Test
    @DisplayName("a 320x240 image gives the same bytes as before")
    void rightSizeIsUnchanged() throws Exception {
        byte[] png = white(320, 240, "png");
        assertArrayEquals(ImageConversion.anyToRLECompressedBitmap(png),
                PackAssetsCompression.prepareImageFirmware2dot4(png, "image/png", "x"));
    }

    @Test
    @DisplayName("an absurdly large image is still refused from its header")
    void absurdSizeIsRefused() throws Exception {
        byte[] wide = white(ImageConversion.MAX_SOURCE_DIMENSION + 1, 1, "png");
        assertThrows(IOException.class, () -> PackAssetsCompression.prepareImageFirmware2dot4(wide, "image/png", "x"));
    }

    @Test
    @DisplayName("an RLE BMP full of detail, on which Java's own reader fails, is read pixel for pixel")
    void detailedRleBitmap() throws Exception {
        // Only the 16 colors of a palette, so that quantization changes nothing: noise, then odd sizes
        java.util.Random random = new java.util.Random(1);
        for (int[] size : new int[][]{{320, 240}, {301, 221}, {33, 7}}) {
            BufferedImage image = new BufferedImage(size[0], size[1], BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < size[1]; y++) {
                for (int x = 0; x < size[0]; x++) {
                    image.setRGB(x, y, random.nextBoolean() ? 0xffffff : 0);
                }
            }
            ByteArrayOutputStream png = new ByteArrayOutputStream();
            ImageIO.write(image, "png", png);
            BufferedImage read = ImageConversion.decode(ImageConversion.anyToRLECompressedBitmap(png.toByteArray()));
            for (int y = 0; y < size[1]; y++) {
                for (int x = 0; x < size[0]; x++) {
                    assertEquals((image.getRGB(x, y) & 0xff) > 127, (read.getRGB(x, y) & 0xff) > 127, x + "," + y + " of " + size[0]);
                }
            }
        }
        byte[] truncated = java.util.Arrays.copyOf(ImageConversion.anyToRLECompressedBitmap(white(300, 200, "png")), 60);
        assertThrows(IOException.class, () -> ImageConversion.decode(truncated));
    }
}
