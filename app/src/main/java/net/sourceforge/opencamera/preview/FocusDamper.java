package net.sourceforge.opencamera.preview;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.preference.PreferenceManager;
import android.util.Log;

import net.sourceforge.opencamera.MyDebug;
import net.sourceforge.opencamera.PreferenceKeys;

/** Smooths changes to the manual focus distance (and cinematic focus pulls) so that the
 *  physical lens / voice-coil actuator is driven gently instead of being slammed directly to
 *  every requested value.
 *
 *  Stock Open Camera applies each requested focus distance immediately (CameraController2
 *  writes LENS_FOCUS_DISTANCE and re-submits the repeating request straight away). When the
 *  user drags the manual focus seekbar, that means a hard lens move on every single progress
 *  tick, which causes overshoot, oscillation, audible buzzing and mechanical wear, and makes
 *  it hard to land on an exact depth.
 *
 *  This class instead ramps the applied focus distance towards the requested target with a
 *  bounded slew rate (range traversed over a configurable duration), coalescing rapid input.
 *  The result is a smooth, damped focus travel that is kinder to the actuator and easier to
 *  control precisely. The same mechanism powers cinematic A/B rack-focus pulls.
 */
public class FocusDamper {
    private static final String TAG = "FocusDamper";

    private final Preview preview;
    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private static final long TICK_MS = 16; // ~60fps update of the ramp
    private static final float MIN_DELTA = 0.005f; // diopters; below this we snap to target
    private static final float FALLBACK_RANGE = 10.0f; // used if minimum focus distance unknown

    private boolean running;
    private boolean has_current;
    private float current; // focus distance currently applied to the camera (diopters)
    private float target;  // requested target focus distance (diopters)
    private int ramp_ms;   // duration (ms) to traverse the full focus range for the active ramp
    private long last_tick_ms;

    public FocusDamper(Preview preview, Context context) {
        this.preview = preview;
        this.context = context;
    }

    /** Reads the user's manual focus smoothing duration from preferences. "0" means disabled. */
    private int getManualRampMs() {
        try {
            SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(context);
            String value = sharedPreferences.getString(PreferenceKeys.FocusSmoothingPreferenceKey, "250");
            return Integer.parseInt(value);
        }
        catch(NumberFormatException e) {
            return 250;
        }
    }

    /** Request a new target focus distance for the live (manual) focus, honouring the user's
     *  smoothing preference. If smoothing is disabled the value is applied immediately. */
    public void setTarget(float value) {
        setTarget(value, getManualRampMs());
    }

    /** Request a new target focus distance ramped over the given duration (ms). A duration of
     *  0 (or less) applies the value immediately. Used both for manual focus smoothing and for
     *  cinematic focus pulls (which pass an explicit, usually longer, duration). */
    public void setTarget(float value, int duration_ms) {
        if( MyDebug.LOG )
            Log.d(TAG, "setTarget: " + value + " duration_ms: " + duration_ms);
        if( duration_ms <= 0 ) {
            stop();
            current = value;
            target = value;
            has_current = true;
            applyToCamera(value);
            return;
        }
        this.ramp_ms = duration_ms;
        this.target = value;
        if( !has_current ) {
            current = currentCameraDistance();
            has_current = true;
        }
        if( !running ) {
            running = true;
            last_tick_ms = System.currentTimeMillis();
            handler.postDelayed(tick, TICK_MS);
        }
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if( !running )
                return;
            long now = System.currentTimeMillis();
            long dt = now - last_tick_ms;
            if( dt <= 0 )
                dt = TICK_MS;
            last_tick_ms = now;

            float range = preview.getMinimumFocusDistance();
            if( range <= 0.0f )
                range = FALLBACK_RANGE;
            int use_ramp_ms = ramp_ms > 0 ? ramp_ms : 1;
            float max_step = range * ((float)dt / (float)use_ramp_ms);
            if( max_step <= 0.0f )
                max_step = range; // degenerate; just snap

            float delta = target - current;
            if( Math.abs(delta) <= max_step || Math.abs(delta) < MIN_DELTA ) {
                current = target;
                applyToCamera(current);
                running = false;
                return;
            }
            current += Math.signum(delta) * max_step;
            applyToCamera(current);
            handler.postDelayed(this, TICK_MS);
        }
    };

    private float currentCameraDistance() {
        if( preview.getCameraController() != null )
            return preview.getCameraController().getFocusDistance();
        return 0.0f;
    }

    private void applyToCamera(float value) {
        if( preview.getCameraController() != null ) {
            preview.getCameraController().setFocusDistance(value);
        }
    }

    /** Jump immediately to a value with no ramp (e.g. when switching focus mode or camera). */
    public void jumpTo(float value) {
        stop();
        current = value;
        target = value;
        has_current = true;
        applyToCamera(value);
    }

    /** The target we are currently ramping towards (or the last value set). */
    public float getTarget() {
        return target;
    }

    /** S21FE AUG: whether a ramp is in progress. */
    public boolean isRunning() {
        return running;
    }

    /** S21FE AUG: the distance currently applied to the camera (diopters). */
    public float getCurrent() {
        return has_current ? current : currentCameraDistance();
    }

    /** Stop any in-progress ramp. */
    public void stop() {
        running = false;
        handler.removeCallbacks(tick);
    }

    /** Forget any cached state (call when the camera is closed/reopened). */
    public void reset() {
        stop();
        has_current = false;
    }
}
