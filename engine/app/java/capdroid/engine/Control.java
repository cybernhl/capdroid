package capdroid.engine;

import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.UnixSocketAddress;
import android.util.Log;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewRootImpl;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.widget.TextView;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Answers the engine's commands on a socket: one line is asked, "OK" and the length of the answer come back, and then the answer, or "ERR" and why. */
class Control extends Thread {
    private final File socket;
    private final Handler main = new Handler(Looper.getMainLooper());

    Control(File socket) {
        super("capdroid control");
        this.socket = socket;
        setDaemon(true);
    }

    @Override
    public void run() {
        try {
            FileDescriptor server = Os.socket(OsConstants.AF_UNIX, OsConstants.SOCK_STREAM, 0);
            socket.delete();
            Os.bind(server, UnixSocketAddress.createFileSystem(socket.getPath()));
            Os.chmod(socket.getPath(), 0600);
            Os.listen(server, 16);
            while (true) {
                FileDescriptor one = Os.accept(server, null);
                new Thread(() -> serve(one), "capdroid control").start();
            }
        } catch (ErrnoException | java.io.IOException e) {
            Log.e("capdroid", "nobody can control this app", e);
        }
    }

    private void serve(FileDescriptor one) {
        try (FileOutputStream out = new FileOutputStream(one)) {
            BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(one), StandardCharsets.UTF_8));
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                byte[] head, body = {};
                try {
                    body = answer(line);
                    head = ("OK " + body.length + "\n").getBytes(StandardCharsets.UTF_8);
                } catch (Exception e) {
                    Throwable why = e instanceof java.util.concurrent.ExecutionException ? e.getCause() : e;
                    String text = why.getMessage() == null ? why.toString() : why.getMessage();
                    head = ("ERR " + text.replace('\n', ' ') + "\n").getBytes(StandardCharsets.UTF_8);
                }
                out.write(head);
                out.write(body);
            }
        } catch (java.io.IOException e) {
            Log.i("capdroid", "a client left: " + e.getMessage());
        }
    }

    private interface Work {
        String run() throws Exception;
    }

    private String onMain(Work work) throws Exception {
        CompletableFuture<String> done = new CompletableFuture<>();
        main.post(() -> {
            try {
                done.complete(work.run());
            } catch (Exception e) {
                done.completeExceptionally(e);
            }
        });
        return done.get(20, TimeUnit.SECONDS);
    }

    /**
     * Waits until the screen stands still, as only then one can tell where things are: windows that just opened are in their place,
     * and what was scrolled has stopped. Not longer than 400 ms, as something may move for ever.
     */
    private void calm() throws Exception {
        long start = SystemClock.uptimeMillis(), seen = -1, since = start;
        for (long now = start; now - start < 400; Thread.sleep(8), now = SystemClock.uptimeMillis()) {
            long shown = SurfaceFlinger.shown(), at = now;
            if (shown != seen) {
                since = seen < 0 ? now - 30 : now;
                seen = shown;
            }
            if (now - since >= 50 && !onMain(() -> WindowManagerState.get().stackingOrder().stream().allMatch(w -> !w.shown() || w.width <= 0
                    || w.drawn > 0 && at - w.since > 100) ? "yes" : "").isEmpty()) {
                return;
            }
        }
    }

    /** As on a phone, input waits until the app is ready for it: a window that just opened is drawn and has the focus. A second at most. */
    private void settle() throws Exception {
        for (long end = SystemClock.uptimeMillis() + 1000; SystemClock.uptimeMillis() < end; Thread.sleep(8)) {
            String ready = onMain(() -> {
                WindowState front = WindowManagerState.get().focused();
                ViewRootImpl root = front == null ? null : WindowManagerState.root(front);
                boolean all = WindowManagerState.get().stackingOrder().stream().allMatch(w -> !w.shown() || w.drawn > 0 || w.width <= 0);
                return root != null && root.getView() != null && root.getView().hasWindowFocus() && all ? "yes" : "";
            });
            if (!ready.isEmpty()) {
                CompletableFuture<Boolean> idle = new CompletableFuture<>();
                main.getLooper().getQueue().addIdleHandler(() -> !idle.complete(true));
                try {
                    idle.get(200, TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException e) {
                    // it is busy, and may be for long
                }
                return;
            }
        }
    }

    private byte[] answer(String line) throws Exception {
        if (line.equals("screenshot")) {
            return SurfaceFlinger.png();
        }
        return words(line.startsWith("input ") ? line.substring(6) : line).getBytes(StandardCharsets.UTF_8);
    }

    private String words(String line) throws Exception {
        String[] w = line.split(" ", 2);
        String rest = w.length > 1 ? w[1] : "";
        String[] a = rest.split(" ");
        return switch (w[0]) {
            case "ping" -> "pong";
            case "windows" -> onMain(() -> windows(false));
            case "dump-views" -> {
                calm();
                yield onMain(() -> windows(true));
            }
            case "news" -> Main.news.take();
            case "quit" -> {
                Quit.request("quit");
                yield "";
            }
            case "gpu" -> SurfaceFlinger.stats();
            case "layers" -> SurfaceFlinger.layers();
            case "display" -> new JSONObject().put("width", DeviceConfiguration.width).put("height", DeviceConfiguration.height).put("rotation", DeviceConfiguration.rotation * 90).toString();
            case "vsync" -> "delivered=" + SurfaceFlinger.shown();
            case "resize" -> {
                String[] size = a[0].split("x");
                DisplayController.get().run(Integer.parseInt(size[0]), Integer.parseInt(size.length > 1 ? size[1] : a[1]), DeviceConfiguration.rotation, "resize", false);
                yield "";
            }
            case "rotate" -> {
                DisplayController.get().rotate(a[0]);
                yield "";
            }
            case "night" -> {
                DisplayController.get().night(a[0].equals("yes") || a[0].equals("on"));
                yield "Night mode: " + (a[0].equals("yes") || a[0].equals("on") ? "yes" : "no");
            }
            case "location" -> LocationService.get().command(rest);
            case "am" -> onMain(() -> am(rest.startsWith("[") ? list(new JSONArray(rest)) : a));
            case "dumpsys" -> onMain(() -> Dump.of(a[0], rest.substring(a[0].length()).trim()));
            case "home" -> onMain(() -> {
                ActivityRecord top = ActivityTasks.get().resumed();
                return "" + (top != null && ActivityTasks.get().moveActivityTaskToBack(top.token, true));
            });
            case "front" -> onMain(() -> {
                ActivityTasks.get().bringBack();
                return "";
            });
            case "down", "move", "up", "cancel" -> onMain(() -> touch(w[0], Float.parseFloat(a[0]), Float.parseFloat(a[1])));
            case "scroll" -> onMain(() -> {
                InputDispatcher.get().pointer(4, Float.parseFloat(a[0]), Float.parseFloat(a[1]), Float.parseFloat(a[2]), a.length > 3 ? Float.parseFloat(a[3]) : 0, SystemClock.uptimeMillis());
                return "";
            });
            case "longpress" -> {
                float x = Float.parseFloat(a[0]), y = Float.parseFloat(a[1]);
                settle();
                onMain(() -> touch("down", x, y));
                Thread.sleep(android.view.ViewConfiguration.getLongPressTimeout() + 150);
                yield onMain(() -> touch("up", x, y));
            }
            case "pinch" -> {       // two fingers beside x,y, so many pixels from it at first and at the end
                float x = Float.parseFloat(a[0]), y = Float.parseFloat(a[1]), from = Float.parseFloat(a[2]), to = Float.parseFloat(a[3]);
                int steps = Math.max(2, (a.length > 4 ? Integer.parseInt(a[4]) : 300) / 8);
                settle();
                for (int i = 0; i <= steps; i++) {
                    int step = i;
                    onMain(() -> InputDispatcher.get().pinch(x, y, from + (to - from) * step / steps, step == 0, step == steps));
                    Thread.sleep(8);
                }
                yield "";
            }
            case "back" -> onMain(() -> {
                long now = SystemClock.uptimeMillis();
                KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0);
                key(down);
                return key(KeyEvent.changeAction(down, KeyEvent.ACTION_UP));
            });
            case "ime" -> onMain(Control::editor);
            case "tap" -> {
                float x = Float.parseFloat(a[0]), y = Float.parseFloat(a[1]);
                settle();
                onMain(() -> touch("down", x, y));
                Thread.sleep(40);
                yield onMain(() -> touch("up", x, y));
            }
            case "swipe" -> {
                float x = Float.parseFloat(a[0]), y = Float.parseFloat(a[1]), x2 = Float.parseFloat(a[2]), y2 = Float.parseFloat(a[3]);
                int steps = Math.max(2, (a.length > 4 ? Integer.parseInt(a[4]) : 300) / 8);
                settle();
                onMain(() -> touch("down", x, y));
                for (int i = 1; i <= steps; i++) {
                    float part = (float) i / steps;
                    Thread.sleep(8);
                    onMain(() -> touch("move", x + (x2 - x) * part, y + (y2 - y) * part));
                }
                yield onMain(() -> touch("up", x2, y2));
            }
            case "key" -> {
                settle();
                for (String one : a) {      // such as CTRL+SHIFT+Z
                    String k = one.substring(one.lastIndexOf('+') + 1);
                    int code = k.matches("\\d+") ? Integer.parseInt(k) : KeyEvent.keyCodeFromString(k), meta = 0;
                    for (String with : one.substring(0, one.length() - k.length()).split("\\+")) {
                        meta |= switch (with) {
                            case "CTRL" -> KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
                            case "SHIFT" -> KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
                            case "ALT" -> KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
                            case "META" -> KeyEvent.META_META_ON | KeyEvent.META_META_LEFT_ON;
                            case "" -> 0;
                            default -> throw new IllegalArgumentException("no key goes with others by the name " + with);
                        };
                    }
                    long now = SystemClock.uptimeMillis();
                    KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta, KeyCharacterMap.VIRTUAL_KEYBOARD, 0);
                    onMain(() -> key(down));
                    onMain(() -> key(KeyEvent.changeAction(down, KeyEvent.ACTION_UP)));
                }
                yield "";
            }
            case "text" -> onMain(() -> type(rest.startsWith("\"") ? (String) new org.json.JSONTokener(rest).nextValue() : rest));
            case "grant", "revoke" -> onMain(() -> {
                if (w[0].equals("grant")) {
                    RuntimePermissions.grantRuntimePermission(AppRunner.app, a[0]);
                } else {
                    RuntimePermissions.revokeRuntimePermission(AppRunner.app, a[0]);
                }
                return "";
            });
            default -> throw new IllegalArgumentException("this engine does not know " + w[0]);
        };
    }

    // ---- input -------------------------------------------------------------------------------------------------------------------

    private static String[] list(JSONArray words) throws JSONException {
        String[] all = new String[words.length()];
        for (int i = 0; i < all.length; i++) {
            all[i] = words.getString(i);
        }
        return all;
    }

    private static String am(String[] a) {
        android.content.Intent i = Main.intent(java.util.Arrays.copyOfRange(a, 1, a.length));
        switch (a[0]) {
            case "start", "start-activity" -> {
                int how = ActivityTasks.get().startActivity(null, "com.android.shell", i, i.getType(), null, null, -1, 0, null);
                if (how < 0) {
                    throw new IllegalStateException("cannot start " + i + " (" + how + ")");
                }
                return "Starting: " + i;
            }
            case "broadcast" -> {
                i.setFlags(i.getFlags() & ~android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                BroadcastQueue.get().broadcast(i, i.getType(), null, 0, null, null, false, false, true);
                return "Broadcasting: " + i + "\nBroadcast completed: result=0";
            }
            case "startservice", "start-service", "start-foreground-service" -> {
                try {
                    if (ActiveServices.get().start(i, i.getType()) == null) {
                        throw new IllegalStateException("not found; no service started");
                    }
                } catch (android.os.RemoteException e) {
                    throw e.rethrowFromSystemServer();
                }
                return "Starting service: " + i;
            }
            default -> throw new IllegalArgumentException("this engine does not know am " + a[0]);
        }
    }

    private String touch(String what, float x, float y) {
        int kind = java.util.List.of("down", "move", "up", "cancel").indexOf(what);
        if (!InputDispatcher.get().pointer(kind, x, y, 0, 0, SystemClock.uptimeMillis())) {
            throw new IllegalStateException("there is no window at " + x + "," + y);
        }
        return "";
    }

    /** What kind of text the user is typing. */
    private static String editor() throws JSONException {
        WindowState front = WindowManagerState.get().focused();
        ViewRootImpl root = front == null ? null : WindowManagerState.root(front);
        View typed = root == null || root.getView() == null ? null : root.getView().findFocus();
        android.view.inputmethod.EditorInfo info = new android.view.inputmethod.EditorInfo();
        if (typed != null && typed.onCheckIsTextEditor()) {
            typed.onCreateInputConnection(info);
        }
        return new JSONObject().put("editorInputType", "0x" + Integer.toHexString(info.inputType)).toString();
    }

    private String key(KeyEvent event) {
        if (!InputDispatcher.get().key(event)) {
            throw new IllegalStateException("no window has the focus");
        }
        return "";
    }

    private String type(String text) {
        KeyEvent[] keys = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray());
        if (keys == null) {
            keys = new KeyEvent[] {new KeyEvent(SystemClock.uptimeMillis(), text, KeyCharacterMap.VIRTUAL_KEYBOARD, 0)};
        }
        for (KeyEvent k : keys) {
            key(k);
        }
        return "";
    }

    // ---- what is on the screen ---------------------------------------------------------------------------------------------------

    private String windows(boolean views) throws JSONException {
        JSONArray all = new JSONArray();
        WindowState focused = WindowManagerState.get().focused();
        for (WindowState p : WindowManagerState.get().stackingOrder()) {
            JSONObject one = new JSONObject();
            ViewRootImpl root = views ? WindowManagerState.root(p) : null;
            one.put("name", String.valueOf(root));      // the bridge knows a window by it
            one.put("title", String.valueOf(p.attrs.getTitle()));
            one.put("type", p.attrs.type);
            one.put("shown", p.shown());
            one.put("drawsFinished", p.drawn);
            one.put("focused", p == focused);
            one.put("secure", (p.attrs.flags & android.view.WindowManager.LayoutParams.FLAG_SECURE) != 0);
            one.put("frame", bounds(p.frames.frame));
            if (root != null && root.getView() != null) {
                one.put("root", view(root.getView(), p.frames.frame));
            }
            all.put(one);
        }
        return new JSONObject().put("windows", all).toString();
    }

    private static JSONArray bounds(Rect r) {
        return new JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom);
    }

    private static JSONObject view(View v, Rect window) throws JSONException {
        JSONObject o = new JSONObject();
        int[] at = new int[2];
        v.getLocationInWindow(at);
        o.put("class", v.getClass().getName());
        o.put("bounds", new JSONArray().put(window.left + at[0]).put(window.top + at[1]).put(window.left + at[0] + v.getWidth()).put(window.top + at[1] + v.getHeight()));
        o.put("shown", v.isShown());
        o.put("visibility", v.getVisibility() == View.VISIBLE ? "VISIBLE" : v.getVisibility() == View.INVISIBLE ? "INVISIBLE" : "GONE");
        if (v.getId() != View.NO_ID) {
            String name = "0x" + Integer.toHexString(v.getId());
            try {
                String whole = v.getId() >>> 24 == 0 ? name : v.getResources().getResourceName(v.getId());
                o.put("id", whole.substring(whole.indexOf('/') + 1)).put("resourceId", whole);
            } catch (android.content.res.Resources.NotFoundException e) {
                o.put("id", name);
            }
        }
        if (v instanceof TextView t) {
            o.put("text", t.getText().toString());
            o.put("selection", new JSONArray().put(t.getSelectionStart()).put(t.getSelectionEnd()));
        }
        if (v.getContentDescription() != null) {
            o.put("desc", v.getContentDescription().toString());
        }
        o.put("clickable", v.isClickable());
        o.put("focusable", v.isFocusable());
        o.put("enabled", v.isEnabled());
        o.put("focused", v.isFocused());
        o.put("hasFocus", v.hasFocus());
        AccessibilityNodeProvider parts = v.getAccessibilityNodeProvider();
        AccessibilityNodeInfo whole = parts == null ? null : parts.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID);
        if (whole != null) {
            o.put("children", parts(parts, whole, 0));
        }
        if (v instanceof ViewGroup g) {
            JSONArray children = o.optJSONArray("children") == null ? new JSONArray() : o.getJSONArray("children");
            for (int i = 0; i < g.getChildCount(); i++) {
                children.put(view(g.getChildAt(i), window));
            }
            o.put("children", children);
        }
        return o;
    }

    /** What a view says about the things that it draws itself, as Compose does. */
    private static JSONArray parts(AccessibilityNodeProvider from, AccessibilityNodeInfo above, int depth) throws JSONException {
        JSONArray all = new JSONArray();
        for (int i = 0; depth < 60 && i < above.getChildCount(); i++) {
            int id = AccessibilityNodeInfo.getVirtualDescendantId(above.getChildId(i));
            AccessibilityNodeInfo info = id == AccessibilityNodeProvider.HOST_VIEW_ID ? null : from.createAccessibilityNodeInfo(id);
            if (info == null) {
                continue;
            }
            Rect at = new Rect();
            info.getBoundsInScreen(at);
            JSONObject o = new JSONObject().put("virtual", true).put("virtualId", id).put("class", String.valueOf(info.getClassName())).put("bounds", bounds(at))
                    .put("shown", info.isVisibleToUser()).put("clickable", info.isClickable()).put("enabled", info.isEnabled()).put("focused", info.isFocused());
            if (info.getText() != null) {
                o.put("text", info.getText().toString());
            }
            if (info.getContentDescription() != null) {
                o.put("desc", info.getContentDescription().toString());
            }
            all.put(o.put("children", parts(from, info, depth + 1)));
        }
        return all;
    }
}
