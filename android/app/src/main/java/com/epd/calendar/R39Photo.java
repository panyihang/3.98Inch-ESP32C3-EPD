package com.epd.calendar;

import java.util.Arrays;

final class R39Photo {
    static final int BYTES = PhotoCodec.WIDTH * PhotoCodec.HEIGHT / 2;
    static final int LEGACY_BYTES = BYTES / 16;
    private static final int LEGACY_DOT = 4;

    // Same selected R39 palette and recipe order as the firmware.
    static final int[] PALETTE = {
        0xffffffff, 0xff2c2a34, 0xffffc3c2, 0xffffd7cb, 0xffffe5d3, 0xffffefd6,
        0xffffbf00, 0xfff8a600, 0xffd48d00, 0xff805d16, 0xff664c09, 0xff625049,
        0xff504040, 0xffb63139, 0xfffa5125, 0xffffaf00
    };
    private static final float[] LINEAR = new float[256];
    private static final float[][] INKS = new float[PALETTE.length][3];
    static {
        for (int i = 0; i < LINEAR.length; i++) {
            float v = i / 255f;
            LINEAR[i] = v <= 0.04045f ? v / 12.92f
                    : (float) Math.pow((v + 0.055f) / 1.055f, 2.4);
        }
        for (int i = 0; i < PALETTE.length; i++) {
            int rgb = PALETTE[i];
            INKS[i][0] = LINEAR[(rgb >>> 16) & 255];
            INKS[i][1] = LINEAR[(rgb >>> 8) & 255];
            INKS[i][2] = LINEAR[rgb & 255];
        }
    }

    static boolean validLength(int length) {
        return length == BYTES || length == LEGACY_BYTES;
    }

    static PhotoCodec.Result convert(int[] pixels, int rotation) {
        int width = PhotoCodec.WIDTH, height = PhotoCodec.HEIGHT;
        int logicalWidth = PhotoCodec.logicalWidth(rotation);
        int[] nativePixels = new int[pixels.length];
        for (int i = 0; i < pixels.length; i++) {
            nativePixels[PhotoCodec.physicalPixelIndex(i % logicalWidth, i / logicalWidth, rotation)] = pixels[i];
        }

        byte[] data = new byte[BYTES];
        float[][] error = new float[2][(width + 2) * 3];
        // Native 1×1 colour dots, with serpentine Floyd–Steinberg error diffusion.
        for (int y = 0; y < height; y++) {
            float[] row = error[y & 1], next = error[(y + 1) & 1];
            int direction = (y & 1) == 0 ? 1 : -1;
            for (int i = 0; i < width; i++) {
                int x = direction == 1 ? i : width - 1 - i;
                int physical = y * width + x;
                int pixel = nativePixels[physical];
                int pos = (x + 1) * 3;
                float r = clamp(LINEAR[(pixel >>> 16) & 255] + row[pos]);
                float g = clamp(LINEAR[(pixel >>> 8) & 255] + row[pos + 1]);
                float b = clamp(LINEAR[pixel & 255] + row[pos + 2]);
                int ink = nearest(r, g, b);
                data[physical >>> 1] |= (byte) (ink << ((physical & 1) == 0 ? 4 : 0));
                float[] color = INKS[ink];
                float dr = r - color[0], dg = g - color[1], db = b - color[2];
                int step = direction * 3;
                spread(row, pos + step, dr, dg, db, 7f / 16);
                spread(next, pos - step, dr, dg, db, 3f / 16);
                spread(next, pos, dr, dg, db, 5f / 16);
                spread(next, pos + step, dr, dg, db, 1f / 16);
            }
            Arrays.fill(row, 0);
        }
        return new PhotoCodec.Result(data, PhotoCodec.unpackPreview(data, rotation), rotation);
    }

    static int pixel(byte[] image, int physical) {
        int dot = physical;
        if (image.length == LEGACY_BYTES) {
            int width = PhotoCodec.WIDTH;
            dot = (physical / width / LEGACY_DOT) * (width / LEGACY_DOT)
                    + physical % width / LEGACY_DOT;
        }
        return PALETTE[(image[dot >>> 1] >>> ((dot & 1) == 0 ? 4 : 0)) & 15];
    }

    private static int nearest(float r, float g, float b) {
        float best = Float.POSITIVE_INFINITY;
        int index = 0;
        for (int i = 0; i < INKS.length; i++) {
            float[] ink = INKS[i];
            float dr = r - ink[0], dg = g - ink[1], db = b - ink[2];
            float distance = dr * dr + dg * dg + db * db;
            if (distance < best) {
                best = distance;
                index = i;
            }
        }
        return index;
    }

    private static float clamp(float v) { return Math.max(0, Math.min(1, v)); }

    private static void spread(float[] row, int at, float r, float g, float b, float weight) {
        row[at] += r * weight;
        row[at + 1] += g * weight;
        row[at + 2] += b * weight;
    }
}
