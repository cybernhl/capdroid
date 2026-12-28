package capdroid.engine;

import android.app.IServiceConnection;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.RemoteException;
import android.util.Log;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ImeTracker;
import android.view.inputmethod.InputBinding;
import android.view.inputmethod.InputMethod;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodSubtype;
import com.android.internal.inputmethod.IInputMethod;
import com.android.internal.inputmethod.IInputMethodClient;
import com.android.internal.inputmethod.IInputMethodPrivilegedOperations;
import com.android.internal.inputmethod.IInputMethodSession;
import com.android.internal.inputmethod.IInputMethodSessionCallback;
import com.android.internal.inputmethod.IRemoteInputConnection;
import com.android.internal.inputmethod.InputBindResult;
import com.android.internal.infra.AndroidFuture;
import com.android.internal.inputmethod.InputMethodInfoSafeList;
import com.android.internal.inputmethod.InputMethodSubtypeSafeList;
import com.android.internal.view.IInputMethodManager;
import java.util.List;

/** Gboard, when it is installed and Settings has not turned it off. */
class InputMethods {
    static final String PACKAGE = "com.google.android.inputmethod.latin";
    static final String SERVICE = "com.android.inputmethod.latin.LatinIME";
    static final String ID = PACKAGE + "/" + SERVICE;

    private static final InputMethods one = new InputMethods();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Binder token = new Binder();
    final Service service;
    private IInputMethodClient client;
    private IRemoteInputConnection connection;
    private IInputMethod method;
    private IInputMethodSession session;
    private EditorInfo editor;
    private int sequence;
    private boolean bound, shown, wantVisible;

    private InputMethods() {
        service = new Service(IInputMethodManager.class)
                .on("addClient", a -> {
                    client = (IInputMethodClient) a[0];
                    connection = (IRemoteInputConnection) a[1];
                    return null;
                })
                .on("getCurrentInputMethodInfoAsUser", a -> on() ? info() : null)
                .on("getInputMethodList", a -> InputMethodInfoSafeList.create(on() ? List.of(info()) : List.of()))
                .on("getEnabledInputMethodList", a -> InputMethodInfoSafeList.create(on() ? List.of(info()) : List.of()))
                .on("getEnabledInputMethodSubtypeList", a -> InputMethodSubtypeSafeList.create(List.of()))
                .on("getCurrentInputMethodSubtype", a -> (InputMethodSubtype) null)
                .on("startInputOrWindowGainedFocus", a -> {
                    start((IInputMethodClient) a[1], (EditorInfo) a[6], (IRemoteInputConnection) a[7], (Boolean) a[13], (Integer) a[14]);
                    return null;
                });
    }

    static InputMethods get() {
        return one;
    }

    static boolean installed() {
        return InstalledPackages.current().get(PACKAGE) != null;
    }

    /** Settings and the environment can turn Gboard off. The Mac's keyboard still types. */
    static boolean on() {
        return installed() && !"off".equals(System.getenv("CAPDROID_GBOARD"));
    }

    private static InputMethodInfo info() {
        return new InputMethodInfo(PACKAGE, SERVICE, "Gboard", "");
    }

    private void start(IInputMethodClient who, EditorInfo editorInfo, IRemoteInputConnection input, boolean want, int seq) {
        client = who != null ? who : client;
        connection = input != null ? input : connection;
        editor = editorInfo;
        if (want) {
            wantVisible = true;
        }
        if (!on() || editorInfo == null) {
            tell(new InputBindResult(editorInfo == null ? InputBindResult.ResultCode.SUCCESS_REPORT_WINDOW_FOCUS_ONLY
                    : InputBindResult.ResultCode.ERROR_NO_IME, null, null, null, null, sequence, false), seq);
            if (!on() || editorInfo == null) {
                hide();
            }
            return;
        }
        main.post(() -> bind(want, seq));
    }

    private void bind(boolean want, int seq) {
        try {
            if (method == null) {
                Intent intent = new Intent(InputMethod.SERVICE_INTERFACE).setClassName(PACKAGE, SERVICE);
                int ok = ActiveServices.get().bind(intent, null, connected, Context.BIND_AUTO_CREATE | Context.BIND_NOT_FOREGROUND);
                if (ok == 0) {
                    Log.e("capdroid", "Gboard's keyboard is not there to bind");
                    tell(new InputBindResult(InputBindResult.ResultCode.ERROR_NO_IME, null, null, null, null, sequence, false), seq);
                    return;
                }
                pendingWant = want;
                pendingSeq = seq;
                return;
            }
            attach(want, seq);
        } catch (Exception e) {
            Log.e("capdroid", "cannot start Gboard", e);
            tell(new InputBindResult(InputBindResult.ResultCode.ERROR_IME_NOT_CONNECTED, null, null, null, null, sequence, false), seq);
        }
    }

    private boolean pendingWant;
    private int pendingSeq;

    private final IServiceConnection connected = new IServiceConnection.Stub() {
        @Override
        public void connected(ComponentName name, IBinder binder, android.app.IBinderSession session, boolean dead) {
            method = IInputMethod.Stub.asInterface(binder);
            main.post(() -> attach(pendingWant, pendingSeq));
        }
    };

    private void attach(boolean want, int seq) {
        if (method == null || editor == null || client == null) {
            return;
        }
        try {
            if (!bound) {
                IInputMethod.InitParams init = new IInputMethod.InitParams();
                init.token = token;
                init.privilegedOperations = privileged.as();
                init.navigationBarFlags = 0;
                method.initializeInternal(init);
                InputBinding binding = new InputBinding(null, connection == null ? token : connection.asBinder(), Process.myUid(), Process.myPid());
                method.bindInput(binding);
                bound = true;
            }
            IInputMethod.StartInputParams params = new IInputMethod.StartInputParams();
            params.startInputToken = token;
            params.remoteInputConnection = connection;
            params.editorInfo = editor;
            params.restarting = false;
            params.navigationBarFlags = 0;
            method.startInput(params);
            method.createSession(null, new IInputMethodSessionCallback.Stub() {
                @Override
                public void sessionCreated(IInputMethodSession created) {
                    session = created;
                    sequence++;
                    InputBindResult result = new InputBindResult(InputBindResult.ResultCode.SUCCESS_WITH_IME_SESSION, session, null, null, ID, sequence, false);
                    tell(result, seq);
                    try {
                        client.setActive(true, false);
                        client.setInteractive(true, false);
                    } catch (RemoteException e) {
                        Log.e("capdroid", "cannot tell the app that Gboard is ready", e);
                    }
                    if (want || wantVisible) {
                        show();
                    }
                }
            });
        } catch (Exception e) {
            Log.e("capdroid", "cannot start Gboard", e);
            tell(new InputBindResult(InputBindResult.ResultCode.ERROR_IME_NOT_CONNECTED, null, null, null, null, sequence, false), seq);
        }
    }

    /** The app asked for the keyboard through its window insets, as Android 17 does. */
    void imeVisible(boolean visible) {
        wantVisible = visible && on();
        main.post(() -> {
            if (wantVisible) {
                show();
            } else {
                hide();
            }
        });
    }

    private void show() {
        if (method == null) {
            return;
        }
        try {
            method.showSoftInput(ImeTracker.Token.empty());
            shown = true;
            if (client != null) {
                client.setImeVisibility(true, null);
            }
        } catch (Exception e) {
            Log.e("capdroid", "cannot show Gboard", e);
        }
    }

    private void hide() {
        if (method == null || !shown) {
            return;
        }
        try {
            method.hideSoftInput(ImeTracker.Token.empty());
            shown = false;
            if (client != null) {
                client.setImeVisibility(false, null);
            }
        } catch (Exception e) {
            Log.e("capdroid", "cannot hide Gboard", e);
        }
    }

    private void tell(InputBindResult result, int seq) {
        if (client == null) {
            return;
        }
        try {
            client.onStartInputResult(result, seq);
        } catch (RemoteException e) {
            Log.e("capdroid", "cannot tell the app about the keyboard", e);
        }
    }

    private final Service privileged = new Service(IInputMethodPrivilegedOperations.class)
            .on("setImeWindowStatusAsync", a -> null)
            .on("reportStartInputAsync", a -> null)
            .on("reportFullscreenModeAsync", a -> null)
            .on("createInputContentUriToken", a -> done(a, null))
            .on("setInputMethod", a -> done(a, null))
            .on("setInputMethodAndSubtype", a -> done(a, null))
            .on("hideMySoftInput", a -> {
                hide();
                return done(a, null);
            })
            .on("showMySoftInput", a -> {
                show();
                return done(a, null);
            })
            .on("switchToPreviousInputMethod", a -> done(a, false))
            .on("switchToNextInputMethod", a -> done(a, false))
            .on("shouldOfferSwitchingToNextInputMethod", a -> done(a, false))
            .on("notifyUserActionAsync", a -> null);

    /** The IME waits on the future that the oneway call carries. Leaving it unfinished parks the app's main thread. */
    private static Object done(Object[] a, Object value) {
        Object last = a.length == 0 ? null : a[a.length - 1];
        if (last instanceof AndroidFuture) {
            @SuppressWarnings("unchecked")
            AndroidFuture<Object> future = (AndroidFuture<Object>) last;
            future.complete(value);
        }
        return null;
    }
}
