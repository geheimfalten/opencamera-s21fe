package net.sourceforge.opencamera.preview;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.HapticFeedbackConstants;
import android.view.View;

import net.sourceforge.opencamera.MainActivity;
import net.sourceforge.opencamera.MyDebug;
import net.sourceforge.opencamera.R;
import net.sourceforge.opencamera.cameracontroller.CameraController;

import java.util.ArrayList;

/** S21FE AUG mode ("augmentierter manueller Fokus"): the user keeps manual focus, the app helps.
 *
 *  - Einmessen: tapping a subject runs one autofocus scan there (the phone's own phase-detect AF),
 *    reads the lens distance it settles on, and hands the lens straight back to manual focus.
 *  - Nachführen: afterwards the subject is followed (face rect, or the patch tracker for anything
 *    else). Focus distance in diopters is proportional to 1/distance, and so is the subject's
 *    apparent size, so the target distance is scaled with the subject's size - no depth sensor
 *    needed. The lens is moved through the FocusDamper with a deadband, so it does not hunt.
 *  - Einrasten: while the user drags the manual focus slider, it snaps onto the measured subject
 *    (and onto faces, once one face has been measured or if the lens reports calibrated
 *    distances), with a haptic tick. Snapping onto the subject resumes following; dragging away
 *    hands control back to the user.
 *  - Schärfe-Kanten: while the user drags the focus slider, the strongest in-focus edges are
 *    drawn thin in one muted colour from a half-resolution frame, fading out on release.
 *
 *  All public methods except wantEdges() and computeEdges() run on the UI thread.
 */
public class AugFocus {
    private static final String TAG = "AugFocus";

    private static final float FACE_WIDTH_M = 0.15f;     // typical face rect width
    private static final float SNAP_WINDOW = 0.035f;     // fraction of the focus range
    private static final float FOLLOW_DEADBAND = 0.012f; // fraction of the focus range
    private static final int FOLLOW_RAMP_MS = 600;       // full-range travel time while following
    private static final long MEASURE_TIMEOUT_MS = 1800;
    private static final long EDGES_FADE_MS = 700;      // edge overlay fade-out after the slider is released
    public static final int PLANE_COLOR = 0xffa8dcea;    // muted light cyan

    private enum Subject { NONE, OBJECT, FACE }

    private final Preview preview;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private volatile boolean enabled;

    private Subject subject = Subject.NONE;
    private boolean measuring;
    private long measure_start;
    private boolean following;
    private float d0 = -1.0f;        // measured subject distance (diopters)
    private float size0;             // subject size at measurement (face width or tracker scale)
    private float subject_d = -1.0f; // current estimated subject distance (diopters)
    private float smooth_d = -1.0f;
    private long last_sent_ms;
    private long last_move_ms;
    private float face_k = -1.0f;    // learned diopters per face-width unit (camera coords)

    // tracked subject, in view coordinates
    private final RectF subject_view = new RectF();
    private boolean subject_visible;
    private float face_cam_x, face_cam_y;

    // user interaction
    private boolean user_touching;
    private boolean snapped;
    private boolean updating_slider;
    private long last_tap_ms;
    private float last_tap_x, last_tap_y;

    // focus plane
    private volatile long edges_until;
    private Bitmap plane;

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

    private boolean face_restart_tried;

    private boolean inited;

    AugFocus(Preview preview) {
        this.preview = preview;
    }

    /** Reads the mode from the preferences the first time it is needed, so face detection is
     *  already set up right when the camera opens in AUG mode. */
    private void init() {
        inited = true;
        try {
            android.content.SharedPreferences sp = android.preference.PreferenceManager.getDefaultSharedPreferences(preview.getContext());
            enabled = sp.getBoolean(net.sourceforge.opencamera.PreferenceKeys.CleanUIPreferenceKey, true)
                    && "aug".equals(sp.getString(net.sourceforge.opencamera.PreferenceKeys.CleanUIModePreferenceKey, "auto"));
        }
        catch(Exception e) {
            enabled = false;
        }
    }

    /** Whether the camera may be reopened once to switch face detection on for AUG. */
    public boolean takeFaceRestart() {
        if( face_restart_tried )
            return false;
        face_restart_tried = true;
        return true;
    }

    private Context ctx() {
        return preview.getContext();
    }

    public boolean isEnabled() {
        if( !inited )
            init();
        return enabled;
    }

    /** Called by MainActivity when the clean-UI mode changes. */
    public void setEnabled(boolean enabled) {
        inited = true;
        if( this.enabled == enabled )
            return;
        this.enabled = enabled;
        if( !enabled )
            reset();
    }

    /** Forget the subject (mode switch, camera closed, double tap). */
    public void reset() {
        handler.removeCallbacksAndMessages(null);
        if( measuring )
            finishMeasure(false);
        subject = Subject.NONE;
        following = false;
        snapped = false;
        d0 = subject_d = smooth_d = -1.0f;
        subject_visible = false;
        preview.getObjectTracker().stop();
        if( plane != null ) {
            plane.recycle();
            plane = null;
        }
    }

    private float range() {
        float r = preview.getMinimumFocusDistance();
        return r > 0.0f ? r : 10.0f;
    }

    private float lensDistance() {
        CameraController c = preview.getCameraController();
        if( c == null )
            return 0.0f;
        return preview.getFocusDamper().isRunning() ? preview.getFocusDamper().getCurrent() : c.getFocusDistance();
    }

    // ---------- tapping and measuring ----------

    /** A tap on the preview in AUG mode. Single tap: measure and follow the subject under the
     *  finger. Double tap: release the subject. */
    public void onTap(float vx, float vy) {
        long now = System.currentTimeMillis();
        boolean is_double = now - last_tap_ms < 350 && Math.hypot(vx - last_tap_x, vy - last_tap_y) < 80;
        last_tap_ms = now;
        last_tap_x = vx;
        last_tap_y = vy;
        if( is_double ) {
            if( MyDebug.LOG )
                Log.d(TAG, "double tap: release subject");
            reset();
            return;
        }
        CameraController c = preview.getCameraController();
        if( c == null || measuring )
            return;

        float[] cam = preview.viewToCamera(vx, vy);
        CameraController.Face face = faceAt(cam[0], cam[1]);
        preview.getObjectTracker().stop();
        if( face != null ) {
            subject = Subject.FACE;
            face_cam_x = face.rect.centerX();
            face_cam_y = face.rect.centerY();
            size0 = face.rect.width();
            measure(face_cam_x, face_cam_y);
        }
        else {
            subject = Subject.OBJECT;
            size0 = 1.0f;
            preview.requestObjectTrackAt(vx, vy);
            measure(cam[0], cam[1]);
        }
        subject_view.set(vx - 60, vy - 60, vx + 60, vy + 60);
        subject_visible = true;
    }

    private CameraController.Face faceAt(float cx, float cy) {
        CameraController.Face[] faces = preview.getFacesDetectedRaw();
        if( faces == null )
            return null;
        CameraController.Face best = null;
        float best_d = Float.MAX_VALUE;
        for(CameraController.Face f : faces) {
            float m = Math.max(f.rect.width(), f.rect.height()) * 0.35f; // generous hit area
            if( cx >= f.rect.left - m && cx <= f.rect.right + m && cy >= f.rect.top - m && cy <= f.rect.bottom + m ) {
                float d = Math.abs(cx - f.rect.centerX()) + Math.abs(cy - f.rect.centerY());
                if( d < best_d ) {
                    best_d = d;
                    best = f;
                }
            }
        }
        return best;
    }

    /** One autofocus scan at the subject, then back to manual focus at the distance it found. */
    private void measure(float cam_x, float cam_y) {
        CameraController c = preview.getCameraController();
        if( c == null )
            return;
        measuring = true;
        following = false;
        measure_start = System.currentTimeMillis();
        preview.getFocusDamper().reset();
        try {
            c.setFocusAndMeteringArea(preview.getAreasPublic(cam_x, cam_y));
            c.setFocusValue("focus_mode_auto");
            c.autoFocus(new CameraController.AutoFocusCallback() {
                @Override
                public void onAutoFocus(final boolean success) {
                    // give the capture result one more frame to report the settled lens position
                    handler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if( measuring )
                                finishMeasure(success);
                        }
                    }, 90);
                }
            }, false);
        }
        catch(RuntimeException e) {
            MyDebug.logStackTrace(TAG, "autofocus for measuring failed", e);
            finishMeasure(false);
            return;
        }
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if( measuring )
                    finishMeasure(false);
            }
        }, MEASURE_TIMEOUT_MS);
    }

    private void finishMeasure(boolean success) {
        measuring = false;
        CameraController c = preview.getCameraController();
        if( c == null )
            return;
        float d = c.captureResultHasFocusDistance() ? c.captureResultFocusDistance() : c.getFocusDistance();
        try {
            c.cancelAutoFocus();
        }
        catch(RuntimeException ignored) {
        }
        c.setFocusValue("focus_mode_manual2");
        preview.getFocusDamper().jumpTo(d);
        if( MyDebug.LOG )
            Log.d(TAG, "measured subject at " + d + " diopters, af success: " + success + ", took " + (System.currentTimeMillis() - measure_start) + "ms");
        if( !success && subject == Subject.NONE )
            return;
        d0 = subject_d = smooth_d = d;
        following = true;
        last_sent_ms = System.currentTimeMillis();
        if( subject == Subject.FACE && size0 > 0 && d > 0 )
            face_k = d / size0;
        if( subject == Subject.OBJECT ) {
            size0 = 1.0f;
            preview.getObjectTracker().captureReference(); // sharp now: the reference for the size estimate
        }
        setSlider(d);
    }

    // ---------- following ----------

    /** Faces from the camera's face detection (UI thread). */
    public void onFaces(CameraController.Face[] faces) {
        if( subject != Subject.FACE || faces == null || faces.length == 0 )
            return;
        CameraController.Face best = null;
        float best_d = Float.MAX_VALUE;
        for(CameraController.Face f : faces) {
            float d = Math.abs(f.rect.centerX() - face_cam_x) + Math.abs(f.rect.centerY() - face_cam_y);
            if( d < best_d ) {
                best_d = d;
                best = f;
            }
        }
        if( best == null || best_d > 700 )
            return;
        face_cam_x = best.rect.centerX();
        face_cam_y = best.rect.centerY();
        RectF r = new RectF(best.rect);
        preview.cameraToView(r);
        subject_view.set(r);
        subject_visible = true;
        if( d0 > 0 && size0 > 0 && !measuring )
            follow(d0 * best.rect.width() / size0);
    }

    /** The patch tracker found the subject (UI thread). Position in view coordinates. */
    public void onObject(float vx, float vy, float scale) {
        if( subject != Subject.OBJECT )
            return;
        float half = 55 * ctx().getResources().getDisplayMetrics().density * Math.max(0.6f, Math.min(1.8f, scale));
        subject_view.set(vx - half, vy - half, vx + half, vy + half);
        subject_visible = true;
        // read size only while the lens stands still, so focus changes can't feed back into it
        long now = System.currentTimeMillis();
        if( preview.getFocusDamper().isRunning() )
            last_move_ms = now;
        preview.getObjectTracker().setScaleFrozen(measuring || user_touching || now - last_move_ms < 200);
        if( d0 > 0 && size0 > 0 && !measuring && preview.getObjectTracker().hasReference() )
            follow(d0 * scale / size0);
    }

    private void follow(float target) {
        if( target < 0 )
            return;
        float r = range();
        target = Math.min(target, r);
        smooth_d = smooth_d < 0 ? target : smooth_d + (target - smooth_d) * 0.35f;
        subject_d = smooth_d;
        if( !following || user_touching )
            return;
        long now = System.currentTimeMillis();
        float lens = preview.getFocusDamper().getTarget();
        if( Math.abs(smooth_d - lens) < FOLLOW_DEADBAND * r || now - last_sent_ms < 60 )
            return;
        last_sent_ms = now;
        preview.getFocusDamper().setTarget(smooth_d, FOLLOW_RAMP_MS);
        setSlider(smooth_d);
    }

    // ---------- the manual focus slider ----------

    public void setUserTouching(boolean touching) {
        this.user_touching = touching;
        if( touching )
            setPlane(null); // no stale edges from the last time
        if( !touching ) {
            snapped = false;
            edges_until = System.currentTimeMillis() + EDGES_FADE_MS;
        }
    }

    /** True while AUG itself moves the slider, so the slider listener should not re-apply it. */
    public boolean isUpdatingSlider() {
        return updating_slider;
    }

    private void setSlider(float d) {
        if( !(ctx() instanceof MainActivity) )
            return;
        updating_slider = true;
        try {
            ((MainActivity)ctx()).setManualFocusSeekbarProgress(false, d);
        }
        finally {
            updating_slider = false;
        }
    }

    /** The user dragged the slider to d (diopters). Returns the distance to apply: snapped onto a
     *  subject if close enough. */
    public float onUserFocus(float d) {
        float window = SNAP_WINDOW * range();
        float best = -1.0f;
        boolean is_subject = false;
        if( subject_d >= 0 && Math.abs(d - subject_d) < window ) {
            best = subject_d;
            is_subject = true;
        }
        else {
            for(float f : faceDistances()) {
                if( Math.abs(d - f) < window && (best < 0 || Math.abs(d - f) < Math.abs(d - best)) )
                    best = f;
            }
        }
        if( best >= 0 ) {
            if( !snapped ) {
                snapped = true;
                tick();
            }
            following = is_subject;
            return best;
        }
        snapped = false;
        following = false;
        return d;
    }

    private void tick() {
        if( ctx() instanceof MainActivity ) {
            View v = ((MainActivity)ctx()).findViewById(R.id.focus_seekbar);
            if( v != null )
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        }
    }

    /** Estimated distances of all detected faces: from a measured face, or from the lens
     *  calibration and the field of view. */
    private ArrayList<Float> faceDistances() {
        ArrayList<Float> out = new ArrayList<>();
        CameraController.Face[] faces = preview.getFacesDetectedRaw();
        CameraController c = preview.getCameraController();
        if( faces == null || c == null )
            return out;
        float k = face_k;
        if( k <= 0 && c.isFocusDistanceCalibrated() ) {
            double tan = Math.tan(Math.toRadians(preview.getViewAngleX(true)) / 2.0);
            k = (float)(2.0 * tan / 2000.0 / FACE_WIDTH_M);
        }
        if( k <= 0 )
            return out;
        for(CameraController.Face f : faces)
            out.add(Math.min(range(), k * f.rect.width()));
        return out;
    }

    // ---------- focus edges while focusing (background thread) ----------

    /** Whether the edge overlay is wanted: only while the user drags the focus slider, plus a
     *  short fade-out afterwards. Read from the background task. */
    boolean wantEdges() {
        return user_touching || System.currentTimeMillis() < edges_until;
    }

    /** Thin edge mask of the in-focus detail at the given (half-resolution) preview frame.
     *  Sharpness is judged per edge, independent of its contrast: the step across two pixels is
     *  compared with the brightness range around it. A crisp edge covers most of its range within
     *  that step; a blurred one spreads it out. So when nothing is sharp, nothing is drawn.
     *  Returns a bitmap in the frame's natural orientation. */
    Bitmap computeEdges(Bitmap src) {
        int w = src.getWidth(), h = src.getHeight();
        if( w < 8 || h < 8 )
            return null;
        int[] px = new int[w * h];
        src.getPixels(px, 0, w, 0, 0, w, h);
        int[] l = new int[w * h];
        for(int i = 0; i < l.length; i++)
            l[i] = lum(px[i]);
        int rgb = PLANE_COLOR & 0xffffff;
        java.util.Arrays.fill(px, 0);
        for(int y = 2; y < h - 2; y++) {
            for(int x = 2; x < w - 2; x++) {
                int i = y * w + x;
                int g = Math.max(Math.abs(l[i + 1] - l[i - 1]), Math.abs(l[i + w] - l[i - w]));
                if( g < 14 )
                    continue;
                int mn = 255, mx = 0;
                for(int dy = -2; dy <= 2; dy++) {
                    int row = i + dy * w;
                    for(int dx = -2; dx <= 2; dx++) {
                        int v = l[row + dx];
                        if( v < mn ) mn = v;
                        if( v > mx ) mx = v;
                    }
                }
                int range = mx - mn;
                if( range < 28 ) // too little contrast to judge, mostly noise
                    continue;
                float a = smoothstep(0.62f, 0.85f, g / (float)range);
                if( a > 0 )
                    px[i] = ((int)(a * 230.0f) << 24) | rgb;
            }
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
    }

    private static int lum(int c) {
        return (((c >> 16) & 0xff) + 2 * ((c >> 8) & 0xff) + (c & 0xff)) >> 2;
    }

    private static float smoothstep(float a, float b, float x) {
        float t = Math.max(0.0f, Math.min(1.0f, (x - a) / (b - a)));
        return t * t * (3 - 2 * t);
    }

    void setPlane(Bitmap b) {
        if( plane != null && plane != b )
            plane.recycle();
        plane = b;
    }

    public Bitmap getPlane() {
        return isEnabled() && wantEdges() ? plane : null;
    }

    /** Opacity of the edge overlay: full while focusing, then fading out. */
    public int getPlaneAlpha() {
        if( user_touching )
            return 255;
        long left = edges_until - System.currentTimeMillis();
        return (int)Math.max(0, Math.min(255, 255 * left / (float)EDGES_FADE_MS));
    }

    // ---------- on-screen marker ----------

    /** Draws the subject brackets and the focus gauge (white only, no colour). */
    public void draw(Canvas canvas) {
        if( !isEnabled() || subject == Subject.NONE || !subject_visible )
            return;
        float s = ctx().getResources().getDisplayMetrics().density;
        RectF r = subject_view;
        float len = Math.min(r.width(), r.height()) * 0.25f;
        float lens = lensDistance();
        float diff = subject_d >= 0 ? lens - subject_d : 0;
        float rel = subject_d >= 0 ? Math.max(-1.0f, Math.min(1.0f, diff / (0.12f * range()))) : 0;
        boolean sharp = subject_d >= 0 && Math.abs(rel) < 0.12f;

        int alpha = measuring ? (int)(140 + 100 * Math.sin(System.currentTimeMillis() / 120.0)) : sharp ? 235 : 170;
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth((sharp ? 2.5f : 1.5f) * s);
        p.setColor(Color.BLACK);
        p.setAlpha(alpha / 3);
        drawBrackets(canvas, r, len, 1.0f * s);
        p.setColor(Color.WHITE);
        p.setAlpha(alpha);
        drawBrackets(canvas, r, len, 0);

        if( subject_d >= 0 && !measuring ) {
            // gauge: left of the centre tick = focus lies in front of the subject, right = behind
            float gy = r.bottom + 12 * s, half = 28 * s, cx = r.centerX();
            p.setStrokeWidth(1.2f * s);
            p.setAlpha(120);
            canvas.drawLine(cx - half, gy, cx + half, gy, p);
            canvas.drawLine(cx, gy - 4 * s, cx, gy + 4 * s, p);
            p.setStyle(Paint.Style.FILL);
            p.setAlpha(sharp ? 255 : 200);
            // larger diopters = nearer, so a positive diff means focus sits in front of the subject
            canvas.drawCircle(cx - rel * half, gy, (sharp ? 3.2f : 2.6f) * s, p);
            if( following ) {
                p.setAlpha(150);
                canvas.drawCircle(r.right - 3 * s, r.top + 3 * s, 1.8f * s, p);
            }
        }
        p.setStyle(Paint.Style.FILL);
        p.setAlpha(255);
    }

    private void drawBrackets(Canvas c, RectF r, float len, float o) {
        float l = r.left + o, t = r.top + o, rr = r.right + o, b = r.bottom + o;
        c.drawLine(l, t, l + len, t, p);
        c.drawLine(l, t, l, t + len, p);
        c.drawLine(rr, t, rr - len, t, p);
        c.drawLine(rr, t, rr, t + len, p);
        c.drawLine(l, b, l + len, b, p);
        c.drawLine(l, b, l, b - len, p);
        c.drawLine(rr, b, rr - len, b, p);
        c.drawLine(rr, b, rr, b - len, p);
    }

    /** Whether a subject is being held in focus (the preview is then checked more often). */
    public boolean isFollowing() {
        return isEnabled() && subject != Subject.NONE && !measuring;
    }

    /** Whether the overlay is animating (measuring) and the preview should keep redrawing. */
    public boolean isMeasuring() {
        return measuring;
    }

    /** Maps a point in preview-bitmap space to view space. */
    static float[] bitmapToView(Preview preview, float bx, float by, int bw, int bh) {
        float[] pt = {bx, by};
        Matrix m = preview.getPreviewBitmapToViewMatrix(bw, bh);
        m.mapPoints(pt);
        return pt;
    }
}
