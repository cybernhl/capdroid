package capdroid.engine;

import android.graphics.Bitmap;
import java.nio.ByteBuffer;

class Screenshot {
    static Bitmap capture() {
        int[] size = DeviceConfiguration.displaySizePx();
        ByteBuffer pixels = ByteBuffer.allocateDirect(size[0] * size[1] * 4);
        if (SurfaceFlinger.nativeCapture(pixels) == null) {
            return null;
        }
        Bitmap picture = Bitmap.createBitmap(size[0], size[1], Bitmap.Config.ARGB_8888);
        picture.copyPixelsFromBuffer(pixels);
        return picture;
    }
}
