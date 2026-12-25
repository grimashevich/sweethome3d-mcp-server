package com.sh3d.mcp.command.util;

import com.eteks.sweethome3d.model.Camera;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns video keyframes into one camera per frame.
 *
 * <p>Frame counts per segment follow Sweet Home 3D's {@code VideoPanel.getVideoFramesPath} (7.6.1, private
 * there): the slowest of moving at {@code speed} m/s, turning PI/4 rad/s per m/s, and sun time.
 * Linear mode is that method's interpolation. Smooth mode keeps the same frame counts but follows a cubic
 * Hermite spline through the keyframes whose tangents are Catmull-Rom differences over frame time, so
 * the velocity is continuous at every keyframe and zero at both ends (the tour eases in and out).
 */
public final class CameraPath {

    private static final double TWO_PI = 2 * Math.PI;
    private static final int PITCH_CHANNEL = 4;
    private static final int FOV_CHANNEL = 5;
    private static final float MAX_PITCH = Math.nextDown((float) (Math.PI / 2));
    private static final float MIN_FOV = 1e-4f;
    private static final float MAX_FOV = (float) Math.PI - 1e-4f;
    private static final float STRICT_MAX_FOV = Math.nextDown((float) Math.PI);

    private CameraPath() {
    }

    /** One camera per frame along {@code keyframes}, the first frame being the first keyframe. */
    public static List<Camera> frames(List<Camera> keyframes, float speed, int frameRate, boolean smooth) {
        return frames(keyframes, null, speed, frameRate, smooth);
    }

    /**
     * Same, and when {@code targets} (one {x, y, z} per keyframe) is given, every frame looks at a point that
     * travels between the keyframes' targets on the same curve and timing as the camera, so a camera moving
     * past a fixed target keeps it in view, instead of drifting off it as interpolated angles would.
     */
    public static List<Camera> frames(List<Camera> keyframes, float[][] targets, float speed, int frameRate,
                                      boolean smooth) {
        List<Camera> keys = unwrapYaw(keyframes);
        int n = keys.size();
        float[][] values = new float[n][];
        for (int k = 0; k < n; k++) {
            Camera c = keys.get(k);
            float[] camera = {c.getX(), c.getY(), c.getZ(), c.getYaw(), c.getPitch(), c.getFieldOfView()};
            values[k] = targets == null ? camera : concat(camera, targets[k]);
        }
        long[] segments = segmentCounts(keys, speed, frameRate);
        double[] knots = new double[n];
        for (int i = 0; i < n - 1; i++) {
            knots[i + 1] = knots[i] + segments[i];
        }
        float[][] tangents = smooth ? tangents(values, knots) : null;

        List<Camera> frames = new ArrayList<>();
        frames.add(keys.get(0));
        for (int i = 0; i < n - 1; i++) {
            Camera from = keys.get(i);
            Camera to = keys.get(i + 1);
            long count = segments[i];
            for (long j = 1; j <= count; j++) {
                float s = (float) j / count;
                float[] v = new float[values[i].length];
                for (int c = 0; c < v.length; c++) {
                    v[c] = smooth
                            ? hermite(values[i][c], values[i + 1][c], tangents[i][c] * count, tangents[i + 1][c] * count, s)
                            : values[i][c] + (values[i + 1][c] - values[i][c]) * s;
                }
                if (smooth) {
                    v[PITCH_CHANNEL] = clamp(v[PITCH_CHANNEL], -MAX_PITCH, MAX_PITCH);
                    float minFov = Math.max(Float.MIN_VALUE,
                            Math.min(MIN_FOV, Math.min(values[i][FOV_CHANNEL], values[i + 1][FOV_CHANNEL])));
                    float maxFov = Math.min(STRICT_MAX_FOV,
                            Math.max(MAX_FOV, Math.max(values[i][FOV_CHANNEL], values[i + 1][FOV_CHANNEL])));
                    v[FOV_CHANNEL] = clamp(v[FOV_CHANNEL], minFov, maxFov);
                }
                Camera camera = to.clone();
                camera.setX(v[0]);
                camera.setY(v[1]);
                camera.setZ(v[2]);
                camera.setYaw(v[3]);
                camera.setPitch(v[4]);
                camera.setFieldOfView(v[5]);
                if (targets != null) {
                    aim(camera, v[6], v[7], v[8]);
                }
                camera.setTime(from.getTime() + Math.round(((double) to.getTime() - from.getTime()) * s));
                camera.setLens(Camera.Lens.PINHOLE);
                frames.add(camera);
            }
        }
        return frames;
    }

    /**
     * Turns {@code camera} toward the point (x, y, z), with set_camera's lookAt convention:
     * yaw 0 looks toward +y, positive pitch looks down. Leaves it as is when the point is the camera itself.
     */
    public static void aim(Camera camera, float x, float y, float z) {
        double dx = x - camera.getX();
        double dy = y - camera.getY();
        double dz = z - camera.getZ();
        double horizontal = Math.sqrt(dx * dx + dy * dy);
        if (horizontal == 0 && dz == 0) {
            return;
        }
        camera.setYaw((float) Math.atan2(-dx, dy));
        camera.setPitch((float) Math.atan2(-dz, horizontal));
    }

    private static float[] concat(float[] a, float[] b) {
        float[] result = new float[a.length + b.length];
        System.arraycopy(a, 0, result, 0, a.length);
        System.arraycopy(b, 0, result, a.length, b.length);
        return result;
    }

    /**
     * Size of {@link #frames}'s result, without building it (paths can be absurdly long).
     * Saturates at {@code Long.MAX_VALUE} instead of overflowing for tiny speeds.
     */
    public static long frameCount(List<Camera> keyframes, float speed, int frameRate) {
        List<Camera> keys = unwrapYaw(keyframes);
        long[] segments = segmentCounts(keys, speed, frameRate);
        long count = 1;
        for (long segment : segments) {
            if (segment >= Long.MAX_VALUE - count) {
                return Long.MAX_VALUE;
            }
            count += segment;
        }
        return count;
    }

    /**
     * The slowest speed (m/s) whose path fits in {@code durationSec}. Sun time changes between keyframes take
     * frames whatever the speed, so a path can come out longer than asked; {@link #frameCount} tells.
     */
    public static float speedForDuration(List<Camera> keyframes, float durationSec, int frameRate) {
        long target = Math.max(1, Math.round((double) durationSec * frameRate));
        // frameCount never grows with speed: bisect on a log scale between 1 um/s and 1000 km/s
        double slow = 1e-6;
        double fast = 1e6;
        for (int i = 0; i < 64; i++) {
            double mid = Math.sqrt(slow * fast);
            if (frameCount(keyframes, (float) mid, frameRate) > target) {
                slow = mid;
            } else {
                fast = mid;
            }
        }
        return (float) fast;
    }

    /**
     * Clones of {@code keyframes} with each yaw shifted by whole turns to within PI of the previous one,
     * so 350 deg followed by 10 deg turns 20 deg, not 340 deg back the other way.
     */
    static List<Camera> unwrapYaw(List<Camera> keyframes) {
        List<Camera> keys = new ArrayList<>(keyframes.size());
        for (Camera keyframe : keyframes) {
            Camera key = keyframe.clone();
            if (!keys.isEmpty()) {
                float previous = keys.get(keys.size() - 1).getYaw();
                key.setYaw((float) (key.getYaw() + TWO_PI * Math.round((previous - key.getYaw()) / TWO_PI)));
            }
            keys.add(key);
        }
        return keys;
    }

    /**
     * Frame counts per segment for both {@link #frameCount} and {@link #frames}. On a multi-frame path, any
     * distinct short segment keeps at least one frame so the final keyframe is never dropped.
     */
    private static long[] segmentCounts(List<Camera> keys, float speed, int frameRate) {
        int count = Math.max(0, keys.size() - 1);
        long[] segments = new long[count];
        boolean hasPositiveSegment = false;
        for (int i = 0; i < count; i++) {
            segments[i] = segmentFrames(keys.get(i), keys.get(i + 1), speed, frameRate);
            if (segments[i] > 0) {
                hasPositiveSegment = true;
            }
        }
        if (hasPositiveSegment) {
            for (int i = 0; i < count; i++) {
                if (segments[i] == 0 && isDistinct(keys.get(i), keys.get(i + 1))) {
                    segments[i] = 1;
                }
            }
        }
        return segments;
    }

    private static boolean isDistinct(Camera a, Camera b) {
        return a.getX() != b.getX()
                || a.getY() != b.getY()
                || a.getZ() != b.getZ()
                || a.getYaw() != b.getYaw()
                || a.getPitch() != b.getPitch()
                || a.getFieldOfView() != b.getFieldOfView()
                || a.getTime() != b.getTime();
    }

    /** Frames between two keyframes: the slowest of moving, turning, zooming and sun time, as in SH3D. */
    private static long segmentFrames(Camera from, Camera to, float speed, int frameRate) {
        double moveDistancePerFrame = (double) speed * 100.0 / frameRate;
        double moveAnglePerFrame = (Math.PI / 120.0 * 30.0) * (double) speed / frameRate;
        double elapsedTimePerFrame = 345600.0 * 25.0 / frameRate;
        double dx = (double) to.getX() - from.getX();
        double dy = (double) to.getY() - from.getY();
        double dz = (double) to.getZ() - from.getZ();
        double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
        double maxSteps = frameSteps(distance, moveDistancePerFrame);
        maxSteps = Math.max(maxSteps, frameSteps(Math.abs((double) to.getYaw() - from.getYaw()), moveAnglePerFrame));
        maxSteps = Math.max(maxSteps, frameSteps(Math.abs((double) to.getPitch() - from.getPitch()), moveAnglePerFrame));
        maxSteps = Math.max(maxSteps,
                frameSteps(Math.abs((double) to.getFieldOfView() - from.getFieldOfView()), moveAnglePerFrame));
        maxSteps = Math.max(maxSteps,
                frameSteps(Math.abs((double) to.getTime() - (double) from.getTime()), elapsedTimePerFrame));
        if (maxSteps >= Long.MAX_VALUE) {
            return Long.MAX_VALUE;
        }
        return (long) maxSteps;
    }

    private static double frameSteps(double delta, double perFrame) {
        if (delta <= 0) {
            return 0.0;
        }
        if (perFrame <= 0) {
            return (double) Long.MAX_VALUE;
        }
        double steps = delta / perFrame;
        if (!Double.isFinite(steps) || steps >= Long.MAX_VALUE) {
            return (double) Long.MAX_VALUE;
        }
        return steps;
    }

    /**
     * Per-frame velocity at each keyframe: zero at the ends, Catmull-Rom difference over frame time inside.
     * Pitch and field of view use Fritsch-Carlson monotone tangents so easing never overshoots valid bounds.
     */
    private static float[][] tangents(float[][] values, double[] knots) {
        int n = values.length;
        int channels = values[0].length;
        float[][] tangents = new float[n][channels];
        for (int k = 1; k < n - 1; k++) {
            double span = knots[k + 1] - knots[k - 1];
            if (span > 0) {
                for (int c = 0; c < channels; c++) {
                    if (c == PITCH_CHANNEL || c == FOV_CHANNEL) {
                        tangents[k][c] = monotoneTangent(values, knots, k, c);
                    } else {
                        tangents[k][c] = (float) ((values[k + 1][c] - values[k - 1][c]) / span);
                    }
                }
            }
        }
        enforceFritschCarlson(values, knots, tangents, PITCH_CHANNEL);
        enforceFritschCarlson(values, knots, tangents, FOV_CHANNEL);
        return tangents;
    }

    private static float monotoneTangent(float[][] values, double[] knots, int k, int c) {
        double hPrev = knots[k] - knots[k - 1];
        double hNext = knots[k + 1] - knots[k];
        if (hPrev <= 0 || hNext <= 0) {
            return 0f;
        }
        double dPrev = (values[k][c] - values[k - 1][c]) / hPrev;
        double dNext = (values[k + 1][c] - values[k][c]) / hNext;
        if (dPrev == 0 || dNext == 0 || (dPrev > 0) != (dNext > 0)) {
            return 0f;
        }
        double tangent = (values[k + 1][c] - values[k - 1][c]) / (hPrev + hNext);
        double limit = 3.0 * Math.min(Math.abs(dPrev), Math.abs(dNext));
        if (Math.abs(tangent) > limit) {
            tangent = Math.copySign(limit, tangent);
        }
        return (float) tangent;
    }

    private static void enforceFritschCarlson(float[][] values, double[] knots, float[][] tangents, int c) {
        for (int i = 0; i < values.length - 1; i++) {
            double h = knots[i + 1] - knots[i];
            if (h <= 0) {
                continue;
            }
            double secant = (values[i + 1][c] - values[i][c]) / h;
            if (secant == 0) {
                tangents[i][c] = 0f;
                tangents[i + 1][c] = 0f;
                continue;
            }
            double alpha = tangents[i][c] / secant;
            double beta = tangents[i + 1][c] / secant;
            double norm = Math.hypot(alpha, beta);
            if (norm > 3.0) {
                double scale = 3.0 / norm;
                tangents[i][c] = (float) (scale * alpha * secant);
                tangents[i + 1][c] = (float) (scale * beta * secant);
            }
        }
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    /** Cubic Hermite between p0 and p1 with end tangents m0, m1 (per unit s), at s in [0, 1]. */
    private static float hermite(float p0, float p1, float m0, float m1, float s) {
        float s2 = s * s;
        float s3 = s2 * s;
        return (2 * s3 - 3 * s2 + 1) * p0 + (s3 - 2 * s2 + s) * m0 + (-2 * s3 + 3 * s2) * p1 + (s3 - s2) * m1;
    }
}
