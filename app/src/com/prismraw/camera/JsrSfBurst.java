package com.prismraw.camera;

import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.media.Image;
import android.util.LongSparseArray;

import java.io.IOException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;

/** Owns the bounded RAW copies for one equal-exposure Camera2 burst. */
final class JsrSfBurst {
    static final int FRAME_COUNT = 10;
    static final int N7_FRAME_COUNT = 20;
    private static final long MAX_RAW_BYTES = 320L * 1024 * 1024;

    static final class N7MeteredExposure {
        final ExposureMetering mode;
        final AutoExposure requested, actual;
        final RawHighlightMeter.Stats stats;
        final int frames, forcedBaseIso;
        final float focusDistance;

        N7MeteredExposure(ExposureMetering mode, AutoExposure requested, AutoExposure actual,
                          RawHighlightMeter.Stats stats, int frames, int forcedBaseIso, float focusDistance) {
            this.mode = mode;
            this.requested = requested;
            this.actual = actual;
            this.stats = stats;
            this.frames = frames;
            this.forcedBaseIso = forcedBaseIso;
            this.focusDistance = focusDistance;
        }
    }

    static final class Frame {
        final ByteBuffer pixels;
        final File stored;
        final int width, height, format;

        Frame(Image image, File spool) throws IOException {
            width = image.getWidth();
            height = image.getHeight();
            format = image.getFormat();
            Image.Plane plane = image.getPlanes()[0];
            int rowBytes = format == ImageFormat.RAW10 ? width / 4 * 5 : width * 2;
            int stride = plane.getRowStride();
            ByteBuffer source = plane.getBuffer().slice();
            if (stride < rowBytes || (long)(height - 1) * stride + rowBytes > source.remaining()
                    || (format == ImageFormat.RAW_SENSOR && plane.getPixelStride() != 2)) {
                throw new IOException("RAW 行格式不完整");
            }
            if (spool != null) {
                stored = new File(spool, image.getTimestamp() + ".raw");
                pixels = null;
                try (FileOutputStream output = new FileOutputStream(stored)) {
                    FileChannel channel = output.getChannel();
                    if (stride == rowBytes) {
                        source.limit(rowBytes * height);
                        while (source.hasRemaining()) channel.write(source);
                    } else {
                        for (int y = 0; y < height; y++) {
                            source.limit(y * stride + rowBytes);
                            source.position(y * stride);
                            while (source.hasRemaining()) channel.write(source);
                        }
                    }
                }
                return;
            }
            stored = null;
            pixels = ByteBuffer.allocateDirect(rowBytes * height);
            if (stride == rowBytes) {
                source.limit(rowBytes * height);
                pixels.put(source);
            } else {
                for (int y = 0; y < height; y++) {
                    source.limit(y * stride + rowBytes);
                    source.position(y * stride);
                    pixels.put(source);
                }
            }
            pixels.flip();
        }

        ByteBuffer packed() throws IOException {
            if (pixels != null) return pixels.asReadOnlyBuffer();
            try (FileInputStream input = new FileInputStream(stored)) {
                FileChannel channel = input.getChannel();
                return channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size());
            }
        }

        ByteBuffer unpacked() throws IOException {
            ByteBuffer source = packed();
            return format == ImageFormat.RAW10 ? RawStore.unpackRaw10(source, width, height, width / 4 * 5) : source;
        }
    }

    final CameraCharacteristics characteristics;
    final int orientation;
    final long shutterAt;
    final boolean tca, artifact, n7;
    final long[] timestamps;
    final Frame[] frames;
    final CaptureResult[] results;
    private final LongSparseArray<Frame> images;
    private final long discardThrough;
    private final File spool;
    long submittedAt, firstStartedAt;
    N7MeteredExposure n7MeteredExposure;
    AutoExposure n7UntrimmedExposure;
    Double n7AutoEv;
    float n7PreviewExposureScale = 1f;
    int received;

    JsrSfBurst(CameraCharacteristics characteristics, int orientation, long shutterAt, long discardThrough,
               boolean tca, boolean artifact, boolean n7, File spool) {
        this.n7 = n7;
        this.spool = spool;
        int count = n7 ? N7_FRAME_COUNT : FRAME_COUNT;
        timestamps = new long[count];
        frames = new Frame[count];
        results = new CaptureResult[count];
        images = new LongSparseArray<>(count);
        this.tca = tca;
        this.artifact = artifact;
        this.characteristics = characteristics;
        this.orientation = orientation;
        this.shutterAt = shutterAt;
        this.discardThrough = discardThrough;
    }

    private JsrSfBurst(JsrSfBurst source, int[] indices) {
        this.characteristics = source.characteristics;
        this.orientation = source.orientation;
        this.shutterAt = source.shutterAt;
        this.discardThrough = source.discardThrough;
        this.tca = source.tca;
        this.artifact = source.artifact;
        this.n7 = source.n7;
        this.spool = null;
        this.images = new LongSparseArray<>();
        this.n7PreviewExposureScale = source.n7PreviewExposureScale;
        this.n7AutoEv = source.n7AutoEv;
        received = indices.length;
        timestamps = new long[received];
        frames = new Frame[received];
        results = new CaptureResult[received];
        for (int i = 0; i < received; i++) {
            timestamps[i] = source.timestamps[indices[i]];
            frames[i] = source.frames[indices[i]];
            results[i] = source.results[indices[i]];
        }
    }

    JsrSfBurst select(int[] indices) { return new JsrSfBurst(this, indices); }

    static File prepareSpool(File cache, int format, int width, int height) throws IOException {
        long rowBytes = format == ImageFormat.RAW10 ? width / 4L * 5 : width * 2L;
        if (cache.getUsableSpace() < rowBytes * height * N7_FRAME_COUNT)
            throw new IOException("20 帧 RAW 暂存空间不足");
        return Files.createTempDirectory(cache.toPath(), "n7-capture-").toFile();
    }

    void close() {
        if (spool == null) return;
        File[] files = spool.listFiles();
        if (files != null) for (File file : files) file.delete();
        spool.delete();
    }

    static boolean supports(int format, int width, int height) {
        return supportsInMemory(format, width, height, Runtime.getRuntime().maxMemory());
    }

    static boolean supportsInMemory(int format, int width, int height, long heapBytes) {
        if (!supportsN7(format, width, height)) return false;
        long rowBytes = format == ImageFormat.RAW10 ? width / 4L * 5 : width * 2L;
        return rowBytes * height * FRAME_COUNT <= Math.min(MAX_RAW_BYTES, heapBytes / 2);
    }

    // N7 spools each frame to disk; its space check runs in prepareSpool, not against the Java heap.
    static boolean supportsN7(int format, int width, int height) {
        return width >= 256 && height >= 256 && (width & 1) == 0 && (height & 1) == 0
                && (format == ImageFormat.RAW_SENSOR || (format == ImageFormat.RAW10 && width % 4 == 0));
    }

    void image(Image image) throws IOException {
        long timestamp = image.getTimestamp();
        if (timestamp <= discardThrough) return;
        for (int i = 0; i < frames.length; i++) {
            if (timestamps[i] != timestamp || results[i] == null) continue;
            if (frames[i] == null) {
                frames[i] = new Frame(image, spool);
                received++;
            }
            return;
        }
        if (images.get(timestamp) != null) return;
        if (images.size() + received == frames.length) throw new IOException("收到额外的 RAW 帧");
        images.put(timestamp, new Frame(image, spool));
    }

    void result(int index, CaptureResult result) throws IOException {
        Long timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP);
        Long exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
        if (timestamp == null || timestamp <= discardThrough || exposure == null || exposure <= 0
                || iso == null || iso <= 0) {
            throw new IOException("缺少有效的 RAW 时间戳或实测曝光");
        }
        if (results[index] != null) throw new IOException("RAW 拍摄结果重复");
        timestamps[index] = timestamp;
        results[index] = result;
        Frame frame = images.get(timestamp);
        if (frame != null) {
            images.remove(timestamp);
            frames[index] = frame;
            received++;
        }
    }

    boolean equalExposure() {
        long exposure = results[0].get(CaptureResult.SENSOR_EXPOSURE_TIME);
        int iso = results[0].get(CaptureResult.SENSOR_SENSITIVITY);
        for (int i = 1; i < frames.length; i++) {
            long next = results[i].get(CaptureResult.SENSOR_EXPOSURE_TIME);
            if (Math.abs(next - exposure) > Math.max(1000, exposure * .005)
                    || results[i].get(CaptureResult.SENSOR_SENSITIVITY) != iso) return false;
        }
        return true;
    }
}
