package com.epd.calendar;

import java.util.Arrays;
import java.util.zip.CRC32;

final class PhotoCodec {
    static final int WIDTH = 768;
    static final int HEIGHT = 552;
    static final int BYTE_COUNT = WIDTH * HEIGHT / 4;
    // Palette index is the firmware's 2-bit wire value.
    private static final int[] PALETTE = {0xff000000, 0xffffffff, 0xffffff00, 0xffff0000};

    enum Dither { FLOYD_STEINBERG, ATKINSON, NONE, R39_EXPERIMENT }

    static int logicalWidth(int rotation) { return (rotation & 1) == 0 ? WIDTH : HEIGHT; }
    static int logicalHeight(int rotation) { return (rotation & 1) == 0 ? HEIGHT : WIDTH; }

    record Result(byte[] packed, int[] preview, int rotation) {}

    static Result convert(int[] pixels, int rotation, Dither dither) {
        int width = logicalWidth(rotation);
        int height = logicalHeight(rotation);
        if (pixels.length != width * height || rotation < 0 || rotation > 3) {
            throw new IllegalArgumentException("图片尺寸或方向不正确");
        }
        if (dither == Dither.R39_EXPERIMENT) return R39Photo.convert(pixels, rotation);
        byte[] packed = new byte[BYTE_COUNT];
        int[] preview = new int[pixels.length];
        // Three rows for Atkinson. The two cells at each end are the diffusion margin.
        float[][] errors = new float[3][(width + 4) * 3];
        for (int y = 0; y < height; y++) {
            float[] row = errors[y % 3];
            float[] next = errors[(y + 1) % 3];
            float[] last = errors[(y + 2) % 3];
            int step = (y & 1) == 0 ? 1 : -1;
            for (int i = 0; i < width; i++) {
                int x = step == 1 ? i : width - 1 - i;
                int index = y * width + x;
                int pixel = pixels[index];
                int pos = (x + 2) * 3;
                float red = clamp(((pixel >>> 16) & 0xff) + row[pos]);
                float green = clamp(((pixel >>> 8) & 0xff) + row[pos + 1]);
                float blue = clamp((pixel & 0xff) + row[pos + 2]);
                int color = nearest(red, green, blue);
                int ink = PALETTE[color];
                preview[index] = ink;
                int physical = physicalPixelIndex(x, y, rotation);
                packed[physical >>> 2] |= (byte) (color << (6 - 2 * (physical & 3)));

                float dr = red - ((ink >>> 16) & 0xff);
                float dg = green - ((ink >>> 8) & 0xff);
                float db = blue - (ink & 0xff);
                int dx = step * 3;
                switch (dither) {
                    case FLOYD_STEINBERG -> {
                        add(row, pos + dx, dr, dg, db, 7f / 16);
                        add(next, pos - dx, dr, dg, db, 3f / 16);
                        add(next, pos, dr, dg, db, 5f / 16);
                        add(next, pos + dx, dr, dg, db, 1f / 16);
                    }
                    case ATKINSON -> {
                        add(row, pos + dx, dr, dg, db, 1f / 8);
                        add(row, pos + 2 * dx, dr, dg, db, 1f / 8);
                        add(next, pos - dx, dr, dg, db, 1f / 8);
                        add(next, pos, dr, dg, db, 1f / 8);
                        add(next, pos + dx, dr, dg, db, 1f / 8);
                        add(last, pos, dr, dg, db, 1f / 8);
                    }
                    case NONE -> {}
                }
            }
            Arrays.fill(row, 0);
        }
        return new Result(packed, preview, rotation);
    }

    static int[] unpackPreview(byte[] packed, int rotation) {
        if (!validLength(packed.length)) throw new IllegalArgumentException("图片长度异常");
        boolean r39 = R39Photo.validLength(packed.length);
        int width = logicalWidth(rotation);
        int height = logicalHeight(rotation);
        int[] output = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int pixel = physicalPixelIndex(x, y, rotation);
                output[y * width + x] = r39 ? R39Photo.pixel(packed, pixel)
                        : PALETTE[(packed[pixel >>> 2] >>> (6 - 2 * (pixel & 3))) & 3];
            }
        }
        return output;
    }

    static boolean validLength(int size) {
        return size == BYTE_COUNT || R39Photo.validLength(size);
    }

    // Matches display_rotation_map_point; each output row contains 192 bytes.
    static int physicalPixelIndex(int x, int y, int rotation) {
        return switch (rotation) {
            case 1 -> (HEIGHT - 1 - x) * WIDTH + y;
            case 2 -> (HEIGHT - 1 - y) * WIDTH + WIDTH - 1 - x;
            case 3 -> x * WIDTH + WIDTH - 1 - y;
            default -> y * WIDTH + x;
        };
    }

    private static float clamp(float value) {
        return Math.max(0, Math.min(255, value));
    }

    private static int nearest(float r, float g, float b) {
        float best = Float.POSITIVE_INFINITY;
        int bestColor = 0;
        for (int color = 0; color < PALETTE.length; color++) {
            int ink = PALETTE[color];
            float dr = r - ((ink >>> 16) & 0xff);
            float dg = g - ((ink >>> 8) & 0xff);
            float db = b - (ink & 0xff);
            float distance = dr * dr + dg * dg + db * db;
            if (distance < best) {
                best = distance;
                bestColor = color;
            }
        }
        return bestColor;
    }

    private static void add(float[] row, int start, float dr, float dg, float db, float weight) {
        row[start] += dr * weight;
        row[start + 1] += dg * weight;
        row[start + 2] += db * weight;
    }

    static int crc32(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data);
        return (int) crc.getValue();
    }
}
