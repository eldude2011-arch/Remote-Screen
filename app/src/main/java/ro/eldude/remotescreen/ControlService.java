package ro.eldude.remotescreen;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.graphics.Path;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

/**
 * Accessibility service on the shared phone. It only performs the taps, swipes
 * and Back/Home/Recents sent by the controlling phone; it reads nothing.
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
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, dur))
                .build();
        dispatchGesture(g, null, null);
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
