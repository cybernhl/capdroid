package capdroid.engine;

import java.nio.ByteBuffer;

/** The finished picture of the screen, which crates/surface draws. CapDroid's window gets it by these names. */
class SurfaceFlinger {
    static final boolean sRgba = true;

    static void configure() {}

    /** The first number changes with every picture. */
    static String stats() {
        return "latches=" + shown() + " avg_ms=0";
    }

    static String nativeCapture(ByteBuffer to) {
        int[] size = DeviceConfiguration.displaySizePx();
        return to.capacity() < size[0] * size[1] * 4 || !draw(to, size[0], size[1]) ? null : size[0] + " " + size[1] + " 0";
    }

    static byte[] png() {
        int[] size = DeviceConfiguration.displaySizePx();
        return picture(size[0], size[1]);
    }

    private static native boolean draw(ByteBuffer to, int width, int height);

    /** What is on the screen now, as a PNG file. */
    private static native byte[] picture(int width, int height);

    /** How often the screen has changed. */
    static native long shown();

    /** The refreshes of the display in a second. */
    static native void rate(float rate);

    static native String layers();
}
