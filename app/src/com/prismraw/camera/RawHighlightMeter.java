package com.prismraw.camera;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.media.Image;
import android.util.Size;

import java.io.IOException;
import java.nio.ByteBuffer;

/** Counts saturation before demosaic, white balance or tone mapping. */
final class RawHighlightMeter {
    static final class Stats {
        final long clipped, samples;
        final int white, rank;

        Stats(long clipped, long samples, int white, int rank) {
            this.clipped = clipped;
            this.samples = samples;
            this.white = white;
            this.rank = rank;
        }
    }

    static boolean supports(int format) {
        return format == ImageFormat.RAW_SENSOR || format == ImageFormat.RAW10 || format == ImageFormat.RAW12;
    }

    static Stats measure(Image image, CameraCharacteristics camera, CaptureResult result,
                         boolean maximum, ExposureMetering mode) throws IOException {
        int format = image.getFormat();
        if (!supports(format)) throw new IOException("不支持此 RAW 格式");
        int bits = format == ImageFormat.RAW10 ? 10 : format == ImageFormat.RAW12 ? 12 : 16;
        Image.Plane plane = image.getPlanes()[0];
        if (bits == 16 && plane.getPixelStride() != 2) throw new IOException("RAW 像素步长无效");
        Integer white = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
        if (white == null) white = camera.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
        if (white == null) throw new IOException("缺少传感器白电平");
        Rect active = maximum ? camera.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE_MAXIMUM_RESOLUTION)
                : camera.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE);
        Size sensor = maximum ? camera.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION)
                : camera.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        int width = image.getWidth(), height = image.getHeight();
        Rect region = new Rect(0, 0, width, height);
        // When coordinates are not provably in this buffer's space, inspect the entire buffer.
        if (sensor != null && sensor.getWidth() == width && sensor.getHeight() == height
                && active != null && !active.isEmpty() && region.contains(active)) region = active;
        return scan(plane.getBuffer(), width, height, plane.getRowStride(), bits, white,
                region.left, region.top, region.right, region.bottom, mode);
    }

    static Stats scan(ByteBuffer source, int width, int height, int rowStride, int bits, int white,
                      int left, int top, int right, int bottom, ExposureMetering mode) throws IOException {
        int group = bits == 10 ? 4 : bits == 12 ? 2 : 1;
        int groupBytes = bits == 16 ? 2 : group + 1;
        long rowBytes = (long) width / group * groupBytes;
        if ((bits != 10 && bits != 12 && bits != 16) || width % group != 0
                || left < 0 || left >= right || right > width || top < 0 || top >= bottom || bottom > height
                || white <= 0 || white >= (1 << bits) || rowStride < rowBytes
                || (long) (height - 1) * rowStride + rowBytes > source.remaining())
            throw new IOException("RAW 行布局或白电平无效");
        ByteBuffer input = source.slice().order(java.nio.ByteOrder.LITTLE_ENDIAN);
        long samples = (long) (right - left) * (bottom - top);
        long allowed = mode.allowedClipped(samples);
        int[] histogram = allowed > 0 ? new int[white] : null;
        int tailBits = bits - 8;
        int tailMask = (1 << tailBits) - 1;
        long clipped = 0;
        int max = 0;
        for (int y = top; y < bottom; y++) {
            int row = y * rowStride;
            if (bits == 16) {
                for (int x = left; x < right; x++) {
                    int value = input.getShort(row + 2 * x) & 0xffff;
                    if (value >= white) clipped++;
                    else if (histogram != null) histogram[value]++;
                    else if (value > max) max = value;
                }
            } else {
                for (int x = left; x < right; x++) {
                    int lane = x & (group - 1);
                    int base = row + (x / group) * groupBytes;
                    int value = ((input.get(base + lane) & 255) << tailBits)
                            | ((input.get(base + group) >>> (lane * tailBits)) & tailMask);
                    if (value >= white) clipped++;
                    else if (histogram != null) histogram[value]++;
                    else if (value > max) max = value;
                }
            }
        }
        if (clipped > allowed) return new Stats(clipped, samples, white, white);
        if (histogram == null) return new Stats(clipped, samples, white, max);
        for (int value = white - 1; value >= 0; value--) {
            allowed -= histogram[value];
            if (allowed < clipped) return new Stats(clipped, samples, white, value);
        }
        throw new IOException("RAW 高光统计不完整");
    }
}
