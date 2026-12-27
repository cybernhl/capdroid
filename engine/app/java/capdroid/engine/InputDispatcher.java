package capdroid.engine;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ViewRootImpl;
import android.view.WindowManager;

/** Brings touches, the scroll wheel and keys to the window that they are for. */
class InputDispatcher {
    private static final int DOWN = 0, MOVE = 1, UP = 2, CANCEL = 3, SCROLL = 4;
    private static final InputDispatcher one = new InputDispatcher();
    private final Handler main = new Handler(Looper.getMainLooper(), null, true);
    private WindowState touched;
    private long down;

    static InputDispatcher get() {
        return one;
    }

    /** Six numbers for each event: where, and how far the wheel turned, down and to the side. */
    void hostPointerEvents(int[] kinds, float[] numbers, long[] nanos) {
        for (int i = 0; i < kinds.length; i++) {
            int kind = kinds[i];
            float x = numbers[i * 6], y = numbers[i * 6 + 1], dy = numbers[i * 6 + 2], dx = numbers[i * 6 + 3];
            long when = nanos[i] / 1_000_000;
            main.post(() -> pointer(kind, x, y, dy, dx, when));
        }
    }

    /** On the main thread. False if there is no window for it. */
    boolean pointer(int kind, float x, float y, float dy, float dx, long when) {
        WindowManagerState windows = WindowManagerState.get();
        if (kind == SCROLL) {
            WindowState under = windows.at(x, y);
            ViewRootImpl root = under == null ? null : WindowManagerState.root(under);
            if (root == null) {
                return false;
            }
            MotionEvent.PointerProperties[] who = {new MotionEvent.PointerProperties()};
            who[0].id = 0;
            who[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;
            MotionEvent.PointerCoords[] where = {new MotionEvent.PointerCoords()};
            where[0].x = x - under.frames.frame.left;
            where[0].y = y - under.frames.frame.top;
            where[0].setAxisValue(MotionEvent.AXIS_VSCROLL, dy);
            where[0].setAxisValue(MotionEvent.AXIS_HSCROLL, dx);
            root.dispatchInputEvent(MotionEvent.obtain(when, when, MotionEvent.ACTION_SCROLL, 1, who, where, 0, 0, 1, 1, 0, 0, InputDevice.SOURCE_MOUSE, 0));
            return true;
        }
        if (kind == DOWN) {
            touched = windows.at(x, y);
            down = when;
            for (WindowState w : windows.stackingOrder()) {
                if (w != touched && w.shown() && w.has(WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH)) {
                    send(w, MotionEvent.ACTION_OUTSIDE, x, y, when);
                }
            }
        }
        if (touched == null) {
            return false;
        }
        boolean fine = send(touched, kind == DOWN ? MotionEvent.ACTION_DOWN : kind == MOVE ? MotionEvent.ACTION_MOVE : kind == UP ? MotionEvent.ACTION_UP : MotionEvent.ACTION_CANCEL, x, y, when);
        if (kind == UP || kind == CANCEL) {
            touched = null;
        }
        return fine;
    }

    private boolean send(WindowState to, int action, float x, float y, long when) {
        ViewRootImpl root = WindowManagerState.root(to);
        if (root == null) {
            return false;
        }
        MotionEvent event = MotionEvent.obtain(down, when, action, x, y, 1, 1, 0, 1, 1, 0, 0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        event.offsetLocation(-to.frames.frame.left, -to.frames.frame.top);
        root.dispatchInputEvent(event);
        return true;
    }

    /** Two fingers, each so far from x,y. */
    String pinch(float x, float y, float away, boolean first, boolean last) {
        if (first) {
            touched = WindowManagerState.get().at(x, y);
            down = now();
        }
        ViewRootImpl root = touched == null ? null : WindowManagerState.root(touched);
        if (root == null) {
            return "";
        }
        MotionEvent.PointerProperties[] who = new MotionEvent.PointerProperties[2];
        MotionEvent.PointerCoords[] where = new MotionEvent.PointerCoords[2];
        for (int i = 0; i < 2; i++) {
            who[i] = new MotionEvent.PointerProperties();
            who[i].id = i;
            who[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            where[i] = new MotionEvent.PointerCoords();
            where[i].x = x + (i == 0 ? -away : away) - touched.frames.frame.left;
            where[i].y = y - touched.frames.frame.top;
            where[i].pressure = where[i].size = 1;
        }
        int second = 1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT;
        int[] actions = first ? new int[] {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN | second}
                : last ? new int[] {MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_UP | second, MotionEvent.ACTION_UP} : new int[] {MotionEvent.ACTION_MOVE};
        for (int action : actions) {
            int fingers = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP ? 1 : 2;
            root.dispatchInputEvent(MotionEvent.obtain(down, now(), action, fingers, who, where, 0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0));
        }
        if (last) {
            touched = null;
        }
        return "";
    }

    boolean key(KeyEvent event) {
        WindowState to = WindowManagerState.get().focused();
        ViewRootImpl root = to == null ? null : WindowManagerState.root(to);
        if (root == null) {
            return false;
        }
        root.dispatchInputEvent(event);
        return true;
    }

    /** The keys with these names, down and up again, one after the other. */
    String keyPress(java.util.List<String> names) {
        for (String name : names) {
            int code = KeyEvent.keyCodeFromString(name);
            for (int action : new int[] {KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP}) {
                KeyEvent event = new KeyEvent(now(), now(), action, code, 0);
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    key(event);
                } else {
                    main.post(() -> key(event));
                }
            }
        }
        return "";
    }

    static long now() {
        return SystemClock.uptimeMillis();
    }
}
