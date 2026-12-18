package ro.eldude.remotescreen;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.graphics.Path;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

/**
 * Serviciul de accesibilitate de pe Note 8: execută atingerile, glisările și Înapoi/Acasă/Recente
 * trimise de celălalt telefon. Din ecran citește doar câmpul de text selectat, ca să scrie în el
 * textul tastat pe telefonul tău.
 */
public class ControlService extends AccessibilityService {

    private static volatile ControlService instance;

    static boolean isRunning() {
        return instance != null;
    }

    static ControlService get() {
        return instance;
    }

    @Override
    protected void onServiceConnected() {
        instance = this;
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {}

    @Override
    public void onInterrupt() {}

    /** points: normalised x,y pairs (0..1) of the real screen. */
    void gesture(float[] points, long durationMs) {
        if (points.length < 2) return;
        DisplayMetrics dm = new DisplayMetrics();
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        wm.getDefaultDisplay().getRealMetrics(dm);
        float w = dm.widthPixels, h = dm.heightPixels;

        Path path = new Path();
        path.moveTo(clamp(points[0] * w, w), clamp(points[1] * h, h));
        if (points.length == 2) {
            path.lineTo(clamp(points[0] * w, w), clamp(points[1] * h, h));
        } else {
            for (int i = 2; i + 1 < points.length; i += 2) {
                path.lineTo(clamp(points[i] * w, w), clamp(points[i + 1] * h, h));
            }
        }
        long dur = Math.max(1, Math.min(durationMs, GestureDescription.getMaxGestureDuration()));
        reset();
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, dur))
                .build();
        dispatchGesture(g, null, null);
    }

    // ---------------------------------------------------------------- atingere în timp real
    //
    // La apăsare începe un gest care „rămâne apăsat” (willContinue); fiecare mișcare îl continuă
    // cu ritmul real al degetului, iar ridicarea îl termină. Așa apar apăsarea lungă,
    // drag-and-drop-ul și derularea naturală, ca pe ecranul adevărat.

    private GestureDescription.StrokeDescription cur;
    private boolean down = false, busy = false, upPending = false;
    private float lastX, lastY, scrW, scrH;
    private long lastDispatch;
    private final java.util.ArrayList<float[]> pending = new java.util.ArrayList<>();

    private float[] px(float nx, float ny) {
        return new float[]{clamp(nx * scrW, scrW), clamp(ny * scrH, scrH)};
    }

    void touchDown(float nx, float ny) {
        if (down) touchCancel();
        DisplayMetrics dm = new DisplayMetrics();
        ((WindowManager) getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(dm);
        scrW = dm.widthPixels;
        scrH = dm.heightPixels;
        float[] p = px(nx, ny);
        lastX = p[0];
        lastY = p[1];
        pending.clear();
        upPending = false;
        down = true;
        Path path = new Path();
        path.moveTo(lastX, lastY);
        path.lineTo(lastX, lastY);
        cur = new GestureDescription.StrokeDescription(path, 0, 1, true);
        dispatch(false);
    }

    void touchMove(float nx, float ny) {
        if (!down) return;
        pending.add(px(nx, ny));
        if (!busy) next();
    }

    void touchUp(float nx, float ny) {
        if (!down) return;
        pending.add(px(nx, ny));
        upPending = true;
        if (!busy) next();
    }

    /** Legătura a căzut în mijlocul unei atingeri: ridicăm degetul virtual. */
    void touchCancel() {
        if (!down) return;
        if (busy) { upPending = true; return; }
        pending.add(new float[]{lastX, lastY});
        upPending = true;
        next();
    }

    private void next() {
        if (!down || cur == null || pending.isEmpty()) return;
        Path path = new Path();
        path.moveTo(lastX, lastY);
        for (float[] p : pending) path.lineTo(p[0], p[1]);
        float[] last = pending.get(pending.size() - 1);
        lastX = last[0];
        lastY = last[1];
        pending.clear();
        boolean end = upPending;
        long dur = Math.max(8, Math.min(150, android.os.SystemClock.uptimeMillis() - lastDispatch));
        try {
            cur = cur.continueStroke(path, 0, dur, !end);
        } catch (Exception e) {
            reset();
            return;
        }
        if (end) {
            down = false;
            upPending = false;
        }
        dispatch(end);
    }

    private void dispatch(boolean end) {
        busy = true;
        lastDispatch = android.os.SystemClock.uptimeMillis();
        boolean ok;
        try {
            ok = dispatchGesture(new GestureDescription.Builder().addStroke(cur).build(),
                    new GestureResultCallback() {
                        @Override public void onCompleted(GestureDescription g) {
                            busy = false;
                            if (end) cur = null;
                            else if (down) {
                                if (!pending.isEmpty()) next();
                                else if (upPending) touchCancel();
                            }
                        }

                        @Override public void onCancelled(GestureDescription g) {
                            reset();
                        }
                    }, null);
        } catch (Exception e) {
            ok = false;
        }
        if (!ok) reset();
    }

    private void reset() {
        busy = false;
        down = false;
        upPending = false;
        cur = null;
        pending.clear();
    }

    // ---------------------------------------------------------------- tastatura telefonului tău

    static final int TEXT_OK = 0, TEXT_NO_FIELD = 1, TEXT_NO_ACCESS = 2, TEXT_FAILED = 3;

    /** Înlocuiește textul din câmpul selectat pe Note 8. */
    int setText(String text) {
        android.view.accessibility.AccessibilityNodeInfo root;
        try {
            root = getRootInActiveWindow();
        } catch (Exception e) {
            return TEXT_NO_ACCESS;
        }
        if (root == null) return TEXT_NO_ACCESS;
        android.view.accessibility.AccessibilityNodeInfo f = root.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT);
        if (f == null || !f.isEditable()) return TEXT_NO_FIELD;
        android.os.Bundle args = new android.os.Bundle();
        args.putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        boolean ok = f.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        if (ok) {
            // cursorul la final, ca la tastare normală
            android.os.Bundle sel = new android.os.Bundle();
            sel.putInt(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, text.length());
            sel.putInt(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, text.length());
            f.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_SELECTION, sel);
        }
        return ok ? TEXT_OK : TEXT_FAILED;
    }

    /** Enter / „Caută” în câmpul selectat. Android îl permite doar de la versiunea 11. */
    boolean enter() {
        if (android.os.Build.VERSION.SDK_INT < 30) return false;
        try {
            android.view.accessibility.AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return false;
            android.view.accessibility.AccessibilityNodeInfo f = root.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT);
            if (f == null) return false;
            return f.performAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
        } catch (Exception e) {
            return false;
        }
    }

    void key(String k) {
        switch (k) {
            case "BACK": performGlobalAction(GLOBAL_ACTION_BACK); break;
            case "HOME": performGlobalAction(GLOBAL_ACTION_HOME); break;
            case "RECENTS": performGlobalAction(GLOBAL_ACTION_RECENTS); break;
            default: break;
        }
    }

    private static float clamp(float v, float max) {
        return Math.max(0f, Math.min(v, max - 1f));
    }
}
