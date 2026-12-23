package net.sourceforge.opencamera.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

/** S21FE clean UI: one unified control used for EV / shutter / ISO / white balance, drawn as a
 *  horizontal <b>wheel/ruler</b> so you can always see where the value sits: a big value readout,
 *  a scrolling tick scale and a fixed centre marker (the value under the marker is the selected
 *  one). Every clean-UI control shares this one look and touch model.
 *
 *  Touch model: a plain tap toggles that parameter Auto<->Manual (or resets, for EV); a horizontal
 *  drag "spins the wheel" to change the value - drag left for higher, right for lower, like a ruler.
 *
 *  All values are abstract fractions 0..1; the owner maps them to the real camera range and
 *  supplies the readout/legend texts. This View knows nothing about the camera.
 */
public class CleanSlider extends View {

    public interface Listener {
        /** The user spun the wheel to this fraction (0..1). */
        void onValue(CleanSlider slider, float frac);
        /** The user tapped (no drag) - toggle Auto/Manual (or reset). */
        void onLabelTap(CleanSlider slider);
    }

    private static final int ACCENT = 0xFFFFC107; // amber centre marker - the one shared accent

    private final Paint value_paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tick_paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint caret_paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint legend_paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private float frac = 0.5f;
    private boolean manual = false; // when false (Auto) the wheel is dimmed
    private String left_text = "";
    private String right_text = "";
    private String centre_text = "";
    private Listener listener;

    private final float density;
    private final float scaled_density;
    private float down_x, down_frac;
    private boolean dragging;

    public CleanSlider(Context context) {
        this(context, null);
    }

    public CleanSlider(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;
        scaled_density = getResources().getDisplayMetrics().scaledDensity;

        value_paint.setColor(Color.WHITE);
        value_paint.setTextSize(17 * scaled_density);
        value_paint.setTextAlign(Paint.Align.CENTER);
        value_paint.setFakeBoldText(true);
        value_paint.setShadowLayer(4 * density, 0, 0, Color.BLACK);

        tick_paint.setStyle(Paint.Style.STROKE);
        tick_paint.setStrokeWidth(1.5f * density);
        tick_paint.setColor(Color.WHITE);

        caret_paint.setStyle(Paint.Style.FILL);
        caret_paint.setColor(ACCENT);
        caret_paint.setShadowLayer(3 * density, 0, 0, Color.BLACK);

        legend_paint.setColor(Color.WHITE);
        legend_paint.setTextSize(11 * scaled_density);
        legend_paint.setShadowLayer(3 * density, 0, 0, Color.BLACK);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /** Update the control's state. frac is clamped to 0..1. left/right are the range legends,
     *  centre is the big readout (e.g. "ISO 800" or "ISO (Auto)"). */
    public void setState(boolean manual, float frac, String left_text, String centre_text, String right_text) {
        this.manual = manual;
        this.frac = Math.max(0f, Math.min(1f, frac));
        this.left_text = left_text == null ? "" : left_text;
        this.centre_text = centre_text == null ? "" : centre_text;
        this.right_text = right_text == null ? "" : right_text;
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = resolveSize((int)(300 * density), widthMeasureSpec);
        int h = resolveSize((int)(60 * density), heightMeasureSpec);
        setMeasuredDimension(w, h);
    }

    /** The virtual pixel length that the whole 0..1 range spans; also the drag distance for a full
     *  sweep. Wider than the view so the wheel gives fine, multi-swipe control. */
    private float scaleWidth() {
        return Math.max(getWidth() * 1.5f, 1f);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        final float w = getWidth();
        final float h = getHeight();
        final float cx = w * 0.5f;
        final float pad = 6 * density;

        // --- value readout (top) ---
        value_paint.setAlpha(manual ? 255 : 140);
        float value_baseline = h * 0.30f - (value_paint.descent() + value_paint.ascent()) / 2f;
        canvas.drawText(centre_text, cx, value_baseline, value_paint);

        // --- tick scale (scrolls under the fixed centre marker) ---
        final float strip_mid = h * 0.62f;
        final float minor_half = 4 * density;
        final float major_half = 8 * density;
        final float scale_w = scaleWidth();
        final float minor_gap = 9 * density;
        int steps = Math.max(1, Math.round(scale_w / minor_gap));
        int base_alpha = manual ? 255 : 110;
        for(int i = 0; i <= steps; i++) {
            float p = (float)i / steps;                 // 0..1 position on the scale
            float x = cx + (p - frac) * scale_w;         // where that value sits right now
            if( x < pad || x > w - pad )
                continue;
            boolean major = (i % 5) == 0;
            float half = major ? major_half : minor_half;
            // fade towards the edges so it reads like a wheel
            float edge = 1f - Math.abs(x - cx) / (w * 0.5f);
            edge = Math.max(0.15f, Math.min(1f, edge));
            tick_paint.setAlpha((int)(base_alpha * edge));
            canvas.drawLine(x, strip_mid - half, x, strip_mid + half, tick_paint);
        }

        // --- fixed centre marker (the selected value) ---
        caret_paint.setAlpha(manual ? 255 : 150);
        canvas.drawRect(cx - 1.25f * density, strip_mid - major_half - 2 * density,
                cx + 1.25f * density, strip_mid + major_half + 2 * density, caret_paint);
        Path tri = new Path();
        float ty = strip_mid - major_half - 2 * density;
        tri.moveTo(cx - 4 * density, ty - 5 * density);
        tri.lineTo(cx + 4 * density, ty - 5 * density);
        tri.lineTo(cx, ty);
        tri.close();
        canvas.drawPath(tri, caret_paint);

        // --- range legends (bottom corners) ---
        legend_paint.setAlpha(manual ? 170 : 90);
        float legend_baseline = h - 3 * density;
        legend_paint.setTextAlign(Paint.Align.LEFT);
        if( !left_text.isEmpty() )
            canvas.drawText(left_text, pad, legend_baseline, legend_paint);
        legend_paint.setTextAlign(Paint.Align.RIGHT);
        if( !right_text.isEmpty() )
            canvas.drawText(right_text, w - pad, legend_baseline, legend_paint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        float x = event.getX();
        switch( event.getActionMasked() ) {
            case MotionEvent.ACTION_DOWN:
                down_x = x;
                down_frac = frac;
                dragging = false;
                getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            case MotionEvent.ACTION_MOVE:
                if( !dragging && Math.abs(x - down_x) > 6 * density )
                    dragging = true;
                if( dragging )
                    spinTo(x);
                return true;
            case MotionEvent.ACTION_UP:
                if( dragging )
                    spinTo(x);
                else if( listener != null )
                    listener.onLabelTap(this);
                getParent().requestDisallowInterceptTouchEvent(false);
                return true;
            case MotionEvent.ACTION_CANCEL:
                getParent().requestDisallowInterceptTouchEvent(false);
                return true;
        }
        return super.onTouchEvent(event);
    }

    /** Spin the wheel: dragging left raises the value, right lowers it (ruler convention). */
    private void spinTo(float x) {
        float new_frac = down_frac - (x - down_x) / scaleWidth();
        new_frac = Math.max(0f, Math.min(1f, new_frac));
        this.frac = new_frac;
        this.manual = true; // spinning implies manual
        invalidate();
        if( listener != null )
            listener.onValue(this, new_frac);
    }
}
