package io.github.muzzikon.tagcleaner;

import android.annotation.TargetApi;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ColorSpace;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.os.Build;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.zip.CRC32;

final class CoverImage {
    private static final int MAX_EDGE = 2000;
    private static final int MAX_PIXELS = 25_000_000;
    private static final String JPEG = "image/jpeg", PNG = "image/png", WEBP = "image/webp";
    private static final String DAMAGED = "Картинка повреждена или загрузилась не полностью.";
    private static final String ANIMATED = "Для обложки нужна статичная картинка.";
    private static final String UNSUPPORTED = "Выберите JPEG, PNG или WebP. HEIF и AVIF доступны, если Android их поддерживает.";

    record Decoded(Bitmap bitmap, Bitmap.CompressFormat format, String mime) {}

    static Decoded decode(byte[] input) throws IOException {
        var bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(input, 0, input.length, bounds);
        String mime = bounds.outMimeType;
        if ("image/gif".equals(mime)) throw new IOException(ANIMATED);
        if (PNG.equals(mime)) checkPng(input);
        if (WEBP.equals(mime)) checkWebp(input);
        Bitmap bitmap;
        try {
            bitmap = Build.VERSION.SDK_INT >= 28 ? decodeModern(input) : decodeLegacy(input, bounds);
        } catch (IOException error) {
            if (mime == null && !looksLikeImage(input)) throw new IOException(UNSUPPORTED, error);
            throw error;
        }
        boolean lossless = PNG.equals(mime) || bitmap.hasAlpha();
        return new Decoded(bitmap, lossless ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG,
                lossless ? PNG : JPEG);
    }

    @TargetApi(28)
    private static Bitmap decodeModern(byte[] input) throws IOException {
        try {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(input)), (decoder, info, source) -> {
                if (info.isAnimated()) throw new IllegalArgumentException(ANIMATED);
                String type = info.getMimeType();
                if (!JPEG.equals(type) && !PNG.equals(type) && !WEBP.equals(type) && !"image/heif".equals(type)
                        && !"image/heic".equals(type) && !"image/avif".equals(type)) {
                    throw new IllegalArgumentException(UNSUPPORTED);
                }
                int width = info.getSize().getWidth(), height = info.getSize().getHeight();
                checkSize(width, height);
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
                int edge = Math.max(width, height);
                if (edge > MAX_EDGE) decoder.setTargetSize(scaled(width, edge), scaled(height, edge));
            });
        } catch (ImageDecoder.DecodeException error) {
            throw new IOException(DAMAGED, error);
        }
    }

    private static Bitmap decodeLegacy(byte[] input, BitmapFactory.Options bounds) throws IOException {
        String type = bounds.outMimeType;
        if (!JPEG.equals(type) && !PNG.equals(type) && !WEBP.equals(type)) throw new IOException(UNSUPPORTED);
        checkSize(bounds.outWidth, bounds.outHeight);
        if (JPEG.equals(type)) {
            int end = input.length - 1;
            while (end > 1 && input[end] == 0) end--;
            if (end < 2 || (input[end] & 255) != 0xd9 || (input[end - 1] & 255) != 0xff) {
                throw new IOException(DAMAGED);
            }
        }
        var options = new BitmapFactory.Options();
        options.inSampleSize = 1;
        int edge = Math.max(bounds.outWidth, bounds.outHeight);
        while (edge / options.inSampleSize > 2400) options.inSampleSize *= 2;
        Bitmap bitmap = BitmapFactory.decodeByteArray(input, 0, input.length, options);
        if (bitmap == null) throw new IOException(DAMAGED);
        Bitmap result = null;
        try {
            if (JPEG.equals(type)) {
                var transform = new Matrix();
                switch (jpegOrientation(input)) {
                    case 2 -> transform.setScale(-1, 1);
                    case 3 -> transform.setRotate(180);
                    case 4 -> transform.setScale(1, -1);
                    case 5 -> { transform.setRotate(90); transform.postScale(-1, 1); }
                    case 6 -> transform.setRotate(90);
                    case 7 -> { transform.setRotate(-90); transform.postScale(-1, 1); }
                    case 8 -> transform.setRotate(-90);
                }
                if (!transform.isIdentity()) {
                    Bitmap oriented = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), transform, true);
                    if (oriented != bitmap) bitmap.recycle();
                    bitmap = oriented;
                }
            }
            int width = bitmap.getWidth(), height = bitmap.getHeight();
            edge = Math.max(width, height);
            result = edge <= MAX_EDGE ? bitmap
                    : Bitmap.createScaledBitmap(bitmap, scaled(width, edge), scaled(height, edge), true);
            return result;
        } finally {
            if (bitmap != result) bitmap.recycle();
        }
    }

    private static void checkSize(int width, int height) {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException(DAMAGED);
        if ((long) width * height > MAX_PIXELS) throw new IllegalArgumentException("Для обложки выберите картинку до 25 Мп.");
    }

    private static int scaled(int length, int edge) {
        return (int) Math.max(1, (long) length * MAX_EDGE / edge);
    }

    private static int jpegOrientation(byte[] input) {
        var bytes = ByteBuffer.wrap(input);
        for (int offset = 2; offset <= input.length - 4 && (input[offset] & 255) == 255; ) {
            int marker = input[offset + 1] & 255;
            if (marker == 0xff) { offset++; continue; }
            if (marker == 0xda || marker == 0xd9) break;
            int length = bytes.getShort(offset + 2) & 0xffff;
            if (length < 2 || length > input.length - offset - 2) break;
            if (marker == 0xe1 && length >= 16 && bytes.getInt(offset + 4) == 0x45786966
                    && bytes.getShort(offset + 8) == 0) {
                return tiffOrientation(ByteBuffer.wrap(input, offset + 10, length - 8).slice());
            }
            offset += 2 + length;
        }
        return 1;
    }

    private static int tiffOrientation(ByteBuffer data) {
        short order = data.getShort(0);
        if (order == 0x4949) data.order(ByteOrder.LITTLE_ENDIAN);
        else if (order != 0x4d4d) return 1;
        int directory = data.getInt(4);
        if (data.getShort(2) != 42 || directory < 8 || directory > data.limit() - 2) return 1;
        int entries = Math.min(data.getShort(directory) & 0xffff, (data.limit() - directory - 2) / 12);
        for (int i = 0, offset = directory + 2; i < entries; i++, offset += 12) {
            if (data.getShort(offset) == 0x112 && data.getShort(offset + 2) == 3 && data.getInt(offset + 4) == 1) {
                return data.getShort(offset + 8) & 0xffff;
            }
        }
        return 1;
    }

    private static void checkPng(byte[] input) throws IOException {
        var bytes = ByteBuffer.wrap(input);
        var crc = new CRC32();
        for (int offset = 8; offset <= input.length - 12; ) {
            int size = bytes.getInt(offset), kind = bytes.getInt(offset + 4);
            if (size < 0 || size > input.length - offset - 12) break;
            crc.reset();
            crc.update(input, offset + 4, size + 4);
            if ((int) crc.getValue() != bytes.getInt(offset + size + 8)) break;
            if (kind == 0x6163544c) throw new IOException(ANIMATED); // acTL
            if (kind == 0x49454e44 && size == 0) return; // IEND
            offset += size + 12;
        }
        throw new IOException(DAMAGED);
    }

    private static void checkWebp(byte[] input) throws IOException {
        var bytes = ByteBuffer.wrap(input).order(ByteOrder.LITTLE_ENDIAN);
        if (input.length < 20 || bytes.getInt(4) != input.length - 8) throw new IOException(DAMAGED);
        int offset = 12;
        while (offset <= input.length - 8) {
            int kind = bytes.getInt(offset), size = bytes.getInt(offset + 4);
            if (size < 0 || size > input.length - offset - 8) throw new IOException(DAMAGED);
            if (kind == 0x4d494e41 || (kind == 0x58385056 && size > 0 && (input[offset + 8] & 2) != 0)) {
                throw new IOException(ANIMATED); // ANIM or VP8X animation flag
            }
            offset += 8 + size + (size & 1);
        }
        if (offset != input.length) throw new IOException(DAMAGED);
    }

    private static boolean looksLikeImage(byte[] input) {
        if (input.length < 12) return false;
        var bytes = ByteBuffer.wrap(input);
        int start = bytes.getInt(0);
        return (start >>> 16) == 0xffd8 || start == 0x89504e47 || bytes.getInt(4) == 0x66747970
                || (start == 0x52494646 && bytes.getInt(8) == 0x57454250);
    }
}
