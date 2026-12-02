package com.epd.calendar;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.net.Uri;

import java.io.IOException;

final class ImageEditor {
    static PhotoCodec.Result render(ContentResolver resolver, Uri uri, int sourceTurns,
                                    int deviceRotation, boolean crop, PhotoCodec.Dither dither)
            throws IOException {
        Bitmap source = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri),
                (decoder, info, ignored) -> {
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
                    int width = info.getSize().getWidth();
                    int height = info.getSize().getHeight();
                    float scale = Math.min(1f, 2304f / Math.max(width, height));
                    decoder.setTargetSize(Math.max(1, Math.round(width * scale)),
                            Math.max(1, Math.round(height * scale)));
                });
        int width = PhotoCodec.logicalWidth(deviceRotation);
        int height = PhotoCodec.logicalHeight(deviceRotation);
        Bitmap resized = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            boolean quarterTurn = (sourceTurns & 1) != 0;
            int srcWidth = quarterTurn ? source.getHeight() : source.getWidth();
            int srcHeight = quarterTurn ? source.getWidth() : source.getHeight();
            float scaleX = width / (float) srcWidth;
            float scaleY = height / (float) srcHeight;
            float scale = crop ? Math.max(scaleX, scaleY) : Math.min(scaleX, scaleY);
            Canvas canvas = new Canvas(resized);
            canvas.drawColor(Color.WHITE);
            Matrix transform = new Matrix();
            transform.setTranslate(-source.getWidth() / 2f, -source.getHeight() / 2f);
            transform.postRotate(sourceTurns * 90f);
            transform.postScale(scale, scale);
            transform.postTranslate(width / 2f, height / 2f);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
            canvas.drawBitmap(source, transform, paint);
            int[] input = new int[width * height];
            resized.getPixels(input, 0, width, 0, 0, width, height);
            return PhotoCodec.convert(input, deviceRotation, dither);
        } finally {
            resized.recycle();
            source.recycle();
        }
    }

    static Bitmap preview(int[] pixels, int rotation) {
        return Bitmap.createBitmap(pixels, PhotoCodec.logicalWidth(rotation),
                PhotoCodec.logicalHeight(rotation), Bitmap.Config.ARGB_8888);
    }
}
