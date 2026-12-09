package com.prismraw.camera;

final class AutoExposure {
    private static final double NANOS_PER_SECOND = 1_000_000_000.0;
    private static final float DEFAULT_EQUIVALENT_MM = 24;

    final long shutterNs;
    final int iso;

    AutoExposure(long shutterNs, int iso) {
        this.shutterNs = shutterNs;
        this.iso = iso;
    }

    // Camera2 has no calibrated base-ISO key. Use the lowest sensitivity in the advertised analog range.
    static int baseIso(int minimum, Integer analogMaximum) {
        return minimum > 0 && analogMaximum != null && analogMaximum >= minimum ? minimum : 0;
    }

    static long shutterAtIso(long time, int requestedIso, int fixedIso, long minimum, long maximum) {
        return Math.max(minimum, Math.min(maximum, Math.round(time * (double) requestedIso / fixedIso)));
    }

    static float equivalentOrDefault(float equivalentMm) {
        return Float.isFinite(equivalentMm) && equivalentMm > 0
                ? equivalentMm : DEFAULT_EQUIVALENT_MM;
    }

    static long handheldLimitNs(float equivalentMm) {
        return Math.max(1, (long) (NANOS_PER_SECOND / equivalentOrDefault(equivalentMm)));
    }

    static AutoExposure fromMeter(long meteredNs, int meteredIso, long handheldLimitNs,
                                  long minShutterNs, long maxShutterNs, int minIso, int maxIso) {
        double target = (double) meteredNs * meteredIso;
        long limit = Math.max(minShutterNs, Math.min(handheldLimitNs, maxShutterNs));
        // Spend the exposure budget on shutter time before raising sensor gain.
        long shutter = Math.max(minShutterNs, Math.min(limit, Math.round(target / minIso)));
        int iso = (int) Math.max(minIso, Math.min(maxIso, Math.round(target / shutter)));
        return new AutoExposure(shutter, iso);
    }

    AutoExposure recoverN7Underexposure(long meteredNs, int meteredIso, long maxShutterNs, int maxIso) {
        if (iso < maxIso) return this;
        long needed = Math.round((double) meteredNs * meteredIso / iso);
        // Keep ordinary handheld exposure until the gain ceiling would force a digital push.
        long shutter = Math.min(needed, Math.min(maxShutterNs, 4 * shutterNs));
        return shutter > shutterNs ? new AutoExposure(shutter, iso) : this;
    }

    static double n7HighlightScale(int[] preview) {
        if (preview.length == 0) return 1.0;
        int bright = 0;
        for (int color : preview) {
            int red = (color >>> 16) & 255;
            int green = (color >>> 8) & 255;
            int blue = color & 255;
            // Require two near-white channels and enough area to ignore small specular highlights.
            if (Math.max(Math.min(red, green), Math.min(Math.max(red, green), blue)) >= 248) bright++;
        }
        double fraction = (double) bright / preview.length;
        double weight = Math.min(1.0, Math.max(0.0, (fraction - 0.01) / (0.08 - 0.01)));
        return Math.pow(2.0, weight * (2.0 / 3.0));
    }

    AutoExposure withHighlightHeadroom(double scale, long minShutterNs, int minIso) {
        if (scale <= 1.0) return this;
        long shutter = Math.max(minShutterNs, Math.round(shutterNs / scale));
        int sensitivity = Math.max(minIso, (int) Math.round((shutterNs * (double) iso) / (scale * shutter)));
        return new AutoExposure(shutter, Math.min(iso, sensitivity));
    }

    double ratioTo(long actualShutterNs, int actualIso) {
        return (shutterNs * (double) iso) / (actualShutterNs * (double) actualIso);
    }
}
