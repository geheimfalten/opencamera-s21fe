package net.sourceforge.opencamera.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

/** S21FE clean UI: a single, minimal horizontal slider used for EV / shutter / ISO / white
 *  balance, so every clean-UI slider shares one look and one touch model (the mockups'
 *  "min ....... LABEL ....... max" row). Dragging the track changes the value; tapping the
 *  centre label toggles that one parameter between Auto and Manual (or resets, for EV).
 *
 *  All values are abstract fractions 0..1; the owner maps them to the real camera range and
 *  supplies the label/end texts. This View knows nothing about the camera.
 */
public class CleanSlider extends View {

    public interface Listener {
        /** The user dragged the thumb to this fraction (0..1). */
        void onValue(CleanSlider slider, float frac);
        /** The user tapped the centre label. */
        void onLabelTap(CleanSlider slider);
    }

    private final Paint track_paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumb_paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text_paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint end_paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private float frac = 0.5f;
    private boolean manual = false; // when false (Auto), the thumb is hidden and the row is dimmed
    private String left_text = "";
    private String right_text = "";
    private String centre_text = "";
    private Listener listener;

    private final float density;
    private float down_x, down_y;
    private boolean dragging;
    private boolean label_candidate;

    public CleanSlider(Context context) {
        this(context, null);
    }

    public CleanSlider(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;

        track_paint.setStyle(Paint.Style.STROKE);
        track_paint.setStrokeWidth(1.5f * density);
        track_paint.setColor(Color.WHITE);

        thumb_paint.setStyle(Paint.Style.FILL);
        thumb_paint.setColor(Color.WHITE);

        text_paint.setColor(Color.WHITE);
        text_paint.setTextSize(16 * getResources().getDisplayMetrics().scaledDensity);
        text_paint.setTextAlign(Paint.Align.CENTER);
        text_paint.setShadowLayer(4 * density, 0, 0, Color.BLACK);

        end_paint.setColor(Color.WHITE);
        end_paint.setTextSize(12 * getResources().getDisplayMetrics().scaledDensity);
        end_paint.setShadowLayer(4 * density, 0, 0, Color.BLACK);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /** Update the slider's displayed state. frac is clamped to 0..1. */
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
        int w = resolveSize((int)(260 * density), widthMeasureSpec);
        int h = resolveSize((int)(44 * density), heightMeasureSpec);
        setMeasuredDimension(w, h);
    }

    private float trackLeft() {
        return Math.max(end_paint.measureText(left_text) + 10 * density, 24 * density);
    }

    private float trackRight() {
        return getWidth() - Math.max(end_paint.measureText(right_text) + 10 * density, 24 * density);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float cy = getHeight() * 0.5f;
        float tl = trackLeft();
        float tr = trackRight();
        if( tr < tl )
            tr = tl;

        int alpha = manual ? 255 : 120;
        track_paint.setAlpha(manual ? 180 : 90);
        canvas.drawLine(tl, cy, tr, cy, track_paint);

        // end value labels
        end_paint.setAlpha(alpha);
        end_paint.setTextAlign(Paint.Align.LEFT);
        float text_cy = cy - (end_paint.descent() + end_paint.ascent()) / 2f;
        if( !left_text.isEmpty() )
            canvas.drawText(left_text, 0, text_cy, end_paint);
        end_paint.setTextAlign(Paint.Align.RIGHT);
        if( !right_text.isEmpty() )
            canvas.drawText(right_text, getWidth(), text_cy, end_paint);

        // thumb (only when manual)
        if( manual ) {
            float thumb_x = tl + frac * (tr - tl);
            thumb_paint.setAlpha(255);
            canvas.drawCircle(thumb_x, cy, 6 * density, thumb_paint);
        }

        // centre label, sitting on the track with a readable backing shadow
        text_paint.setAlpha(255);
        float label_cy = cy - (text_paint.descent() + text_paint.ascent()) / 2f;
        canvas.drawText(centre_text, getWidth() * 0.5f, label_cy, text_paint);
    }

    private boolean inCentreLabel(float x) {
        float half = Math.max(text_paint.measureText(centre_text) * 0.5f + 14 * density, 36 * density);
        return Math.abs(x - getWidth() * 0.5f) <= half;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        float x = event.getX();
        switch( event.getActionMasked() ) {
            case MotionEvent.ACTION_DOWN:
                down_x = x;
                down_y = event.getY();
                dragging = false;
                label_candidate = inCentreLabel(x);
                getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            case MotionEvent.ACTION_MOVE:
                if( !dragging && Math.abs(x - down_x) > 8 * density ) {
                    dragging = true;
                    label_candidate = false;
                }
                if( dragging ) {
                    updateFromX(x);
                }
                return true;
            case MotionEvent.ACTION_UP:
                if( label_candidate && !dragging ) {
                    if( listener != null )
                        listener.onLabelTap(this);
                }
                else if( dragging ) {
                    updateFromX(x);
                }
                getParent().requestDisallowInterceptTouchEvent(false);
                return true;
            case MotionEvent.ACTION_CANCEL:
                getParent().requestDisallowInterceptTouchEvent(false);
                return true;
        }
        return super.onTouchEvent(event);
    }

    private void updateFromX(float x) {
        float tl = trackLeft();
        float tr = trackRight();
        if( tr <= tl )
            return;
        float new_frac = (x - tl) / (tr - tl);
        new_frac = Math.max(0f, Math.min(1f, new_frac));
        this.frac = new_frac;
        this.manual = true; // dragging implies manual
        invalidate();
        if( listener != null )
            listener.onValue(this, new_frac);
    }
}
