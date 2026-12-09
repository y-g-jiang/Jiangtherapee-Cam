package com.prismraw.camera;

import android.graphics.ImageFormat;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class ExposureMeteringTest {
    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }

    private static void raw16() throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(9 + 12 * 8).order(ByteOrder.LITTLE_ENDIAN);
        buffer.position(9);
        buffer.putShort(9, (short) 65535); // Outside the active array.
        buffer.putShort(9 + 12 + 2, (short) 1022);
        buffer.putShort(9 + 12 + 4, (short) 1023);
        buffer.putShort(9 + 12 + 6, (short) 65535);
        buffer.putShort(9 + 12 + 8, (short) 65535); // Row padding.
        RawHighlightMeter.Stats stats = RawHighlightMeter.scan(buffer, 4, 8, 12, 16, 1023,
                1, 1, 4, 8, ExposureMetering.STRICT);
        check(stats.clipped == 2 && stats.samples == 21, "count equality and unsigned RAW; ignore padding/margins");
        check(buffer.position() == 9, "preserve the image buffer for DNG export");
        buffer.limit(buffer.capacity() - 5);
        try {
            RawHighlightMeter.scan(buffer, 4, 8, 12, 16, 1023, 0, 0, 4, 8, ExposureMetering.STRICT);
            throw new AssertionError("accepted a truncated RAW plane");
        } catch (IOException expected) { }
    }

    private static void packed() throws IOException {
        ByteBuffer raw10 = ByteBuffer.wrap(new byte[]{(byte) 255, (byte) 255, 0, 0, 0x0e});
        ByteBuffer raw12 = ByteBuffer.wrap(new byte[]{(byte) 255, (byte) 255, (byte) 0xfe});
        check(RawHighlightMeter.scan(raw10, 4, 1, 5, 10, 1023, 0, 0, 4, 1, ExposureMetering.STRICT).clipped == 1,
                "RAW10 must read all two-bit tails");
        check(RawHighlightMeter.scan(raw12, 2, 1, 3, 12, 4095, 0, 0, 2, 1, ExposureMetering.STRICT).clipped == 1,
                "RAW12 must read both four-bit tails");
    }

    private static void priority() throws IOException {
        ByteBuffer raw = ByteBuffer.allocate(20000).order(ByteOrder.LITTLE_ENDIAN);
        raw.putShort(0, (short) 1023);
        raw.putShort(2, (short) 1000);
        RawHighlightMeter.Stats stats = RawHighlightMeter.scan(raw, 100, 100, 200, 16, 1023,
                0, 0, 100, 100, ExposureMetering.HIGHLIGHT);
        check(stats.clipped == 1 && stats.rank == 1000 && ExposureMetering.HIGHLIGHT.allowedClipped(stats.samples) == 1,
                "priority must rank just below the permitted clipped tail");
        raw.putShort(2, (short) 1023);
        stats = RawHighlightMeter.scan(raw, 100, 100, 200, 16, 1023, 0, 0, 100, 100, ExposureMetering.HIGHLIGHT);
        check(stats.clipped == 2 && stats.rank == stats.white, "one extra clipped point exceeds the limit");
    }

    private static void search() {
        ExposureMetering.Search exposure = new ExposureMetering.Search(100, 60000, 50, 50);
        AutoExposure candidate = exposure.start(new AutoExposure(30000, 50));
        long brightest = 0;
        while (candidate != null) {
            check(candidate.iso == 50, "force native sensitivity across all probes");
            // Approximate a sensor that quantizes shutter down to its line time.
            long actual = candidate.shutterNs / 100 * 100;
            if (exposure.observe(actual, 50, actual < 10100)) brightest = actual;
            candidate = exposure.next(Math.min(1, actual / 10100.0));
        }
        check(brightest >= 9800 && brightest < 10100, "find safe actual exposure near saturation");

        exposure = new ExposureMetering.Search(100, 60000, 50, 3200);
        candidate = exposure.start(new AutoExposure(60000, 3200));
        long darkest = Long.MAX_VALUE;
        while (candidate != null) {
            darkest = Math.min(darkest, candidate.shutterNs * candidate.iso);
            check(!exposure.observe(candidate.shutterNs, candidate.iso, false), "never select a clipped probe");
            candidate = exposure.next(1);
        }
        check(darkest == 5000 && exposure.frames() <= ExposureMetering.Search.MAX_FRAMES, "test physical minimum before refusing");

        exposure = new ExposureMetering.Search(20, 100, 25, 30);
        candidate = exposure.start(new AutoExposure(100, 30));
        int bestIso = 0;
        while (candidate != null) {
            if (exposure.observe(candidate.shutterNs, candidate.iso, candidate.iso < 28)) bestIso = candidate.iso;
            candidate = exposure.next(candidate.iso / 28.0);
        }
        check(bestIso == 27, "rounded ISO must not repeat a bound or stop before the last safe step");
    }

    public static void main(String[] args) throws IOException {
        raw16();
        packed();
        priority();
        search();
        check(JsrSfBurst.supportsN7(ImageFormat.RAW_SENSOR, 4624, 3472),
                "the disk-backed N7 path must accept native 16 MP telephoto RAW");
        check(!JsrSfBurst.supportsInMemory(ImageFormat.RAW_SENSOR, 4624, 3472, 512L << 20),
                "the legacy heap-backed burst must still reject the 16 MP stream with a 512 MiB heap");
        check(JsrSfBurst.supportsN7(ImageFormat.RAW10, 4624, 3472)
                && !JsrSfBurst.supportsN7(ImageFormat.RAW10, 4622, 3472)
                && !JsrSfBurst.supportsN7(ImageFormat.RAW12, 4624, 3472),
                "N7 only accepts the Bayer formats its frame reader can unpack");
        check(AutoExposure.baseIso(50, 800) == 50 && AutoExposure.baseIso(100, null) == 0
                && AutoExposure.baseIso(100, 80) == 0, "only lock a sensitivity supported by analog metadata");
        System.out.println("Exposure metering: RAW16/10/12, clipping budget, quantized search and base ISO passed");
    }
}
