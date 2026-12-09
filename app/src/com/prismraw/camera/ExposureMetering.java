package com.prismraw.camera;

/** A bounded search over requested exposure, ranked by exposure actually delivered by the HAL. */
enum ExposureMetering {
    STANDARD("系统自动", "沿用预览自动测光；拍摄时优先使用快门、再提高 ISO。"),
    HIGHLIGHT("高光优先", "逐帧检查 RAW，允许最多 0.01% 的感光点达到白电平。"),
    STRICT("严格保护高光", "只接受没有感光点达到白电平的实测曝光。");

    static final String PREFERENCE = "exposureMetering";
    static final String FORCE_BASE_ISO = "forceBaseIso";
    static final int PRIORITY_DIVISOR = 10_000; // 0.01% of active RAW samples.
    final String label;
    final String description;

    ExposureMetering(String label, String description) {
        this.label = label;
        this.description = description;
    }

    static ExposureMetering read(String name) {
        for (ExposureMetering mode : values()) if (mode.name().equals(name)) return mode;
        return STANDARD;
    }

    long allowedClipped(long samples) { return this == HIGHLIGHT ? samples / PRIORITY_DIVISOR : 0; }

    static final class Search {
        static final int MAX_FRAMES = 12;
        private static final double TOLERANCE = Math.pow(2.0, 1.0 / 32.0);
        private final long minTime, maxTime;
        private final int minIso, maxIso;
        private final double minimum, maximum;
        private final long shutterSteps, lastStep;
        private long safeStep = -1, clippedStep;
        private double bestExposure;
        private long requestedStep;
        private int frames;

        Search(long minTime, long maxTime, int minIso, int maxIso) {
            this.minTime = minTime;
            this.maxTime = maxTime;
            this.minIso = minIso;
            this.maxIso = maxIso;
            minimum = minTime * (double) minIso;
            maximum = maxTime * (double) maxIso;
            shutterSteps = maxTime - minTime;
            lastStep = shutterSteps + ((long) maxIso - minIso);
            clippedStep = lastStep + 1;
        }

        AutoExposure start(AutoExposure seed) { return at(stepFor(seed.shutterNs * (double) seed.iso)); }
        int frames() { return frames; }

        boolean observe(long actualTime, int actualIso, boolean allowed) {
            frames++;
            if (!allowed) {
                clippedStep = Math.min(clippedStep, requestedStep);
                return false;
            }
            safeStep = Math.max(safeStep, requestedStep);
            double actual = actualTime * (double) actualIso;
            if (actual <= bestExposure) return false;
            bestExposure = actual;
            return true;
        }

        AutoExposure next(double normalizedRank) {
            if (frames >= MAX_FRAMES) return null;
            if (safeStep >= 0) {
                long high = Math.min(lastStep, clippedStep - 1);
                if (high <= safeStep) return null;
                double lower = budget(safeStep);
                if (clippedStep <= lastStep) {
                    double upper = budget(clippedStep);
                    if (upper <= lower * TOLERANCE) return null;
                    return at(Math.max(safeStep + 1, Math.min(high, stepFor(Math.sqrt(lower * upper)))));
                }
                // RAW rank gives a useful first jump; even that estimate must pass a real capture.
                double growth = Math.max(1.125, 0.999 / Math.max(0.001, normalizedRank));
                return at(Math.min(high, Math.max(safeStep + 1, stepFor(lower * growth))));
            }
            if (requestedStep == 0) return null;
            return at(frames >= 4 ? 0 : Math.min(requestedStep - 1, stepFor(budget(requestedStep) * 0.25)));
        }

        // Total order: increase shutter at minimum ISO, then ISO at the shutter limit.
        private long stepFor(double budget) {
            double clamped = Math.max(minimum, Math.min(maximum, budget));
            if (clamped <= maxTime * (double) minIso)
                return Math.round(clamped / minIso) - minTime;
            return shutterSteps + Math.round(clamped / maxTime) - minIso;
        }

        private double budget(long step) {
            return step <= shutterSteps ? (minTime + step) * (double) minIso
                    : maxTime * (double) (minIso + step - shutterSteps);
        }

        private AutoExposure at(long step) {
            requestedStep = step;
            return step <= shutterSteps ? new AutoExposure(minTime + step, minIso)
                    : new AutoExposure(maxTime, (int) (minIso + step - shutterSteps));
        }
    }
}
