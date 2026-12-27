package capdroid.engine;

import android.media.session.ISessionManager;
import android.os.Handler;
import android.view.KeyEvent;

/** The volume keys. */
class MediaSessionService {
    static final MediaSessionService sInstance = new MediaSessionService();
    private final Handler handler = new Handler(android.os.Looper.getMainLooper());
    final Service service = new Service(ISessionManager.class)
            .on("dispatchVolumeKeyEvent", a -> {
                KeyEvent key = (KeyEvent) a[3];
                if (key.getAction() == KeyEvent.ACTION_DOWN) {
                    int how = key.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP ? 1 : key.getKeyCode() == KeyEvent.KEYCODE_VOLUME_DOWN ? -1 : android.media.AudioManager.ADJUST_TOGGLE_MUTE;
                    handler.post(() -> AudioService.adjust((Integer) a[4], how));
                }
                return null;
            })
            .on("dispatchAdjustVolume", a -> handler.post(() -> AudioService.adjust((Integer) a[2], (Integer) a[3])));

    Handler handler() {
        return handler;
    }
}
