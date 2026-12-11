package net.sourceforge.opencamera.preview;

import android.graphics.Bitmap;
import android.util.Log;

import net.sourceforge.opencamera.MyDebug;

/** S21FE: lightweight tap-to-track object tracker, in the spirit of Magic Lantern's
 *  (Canon EOS-M) focus tracking: it is NOT machine learning. The user taps a subject;
 *  we grab a small luminance patch (template) around that point from the downscaled
 *  preview bitmap, and each subsequent frame we search a small window for the best
 *  matching position (minimum sum-of-absolute-differences / SAD). The tracked point is
 *  then used to steer the autofocus/metering region.
 *
 *  Deliberately simple and cheap (runs on the already-existing small preview bitmap, a
 *  few hundred pixels across), so it is robust for calm motion and inexpensive on battery,
 *  but — like Magic Lantern's — it can lose fast or occluded subjects. The caller should
 *  re-tap to re-acquire.
 *
 *  All coordinates here are in preview-bitmap pixel space (the "natural" orientation,
 *  downscaled). The caller maps them to camera coordinates.
 */
public class ObjectTracker {
    private static final String TAG = "ObjectTracker";

    private static final int TEMPLATE_HALF = 8;   // template is (2*HALF+1) square
    private static final int SEARCH_RADIUS = 12;   // how far we look around last position each frame
    private static final int LOST_SAD_PER_PIXEL = 42; // mean abs luma diff above which we consider the match lost
    private static final long LOST_TIMEOUT_MS = 2000; // give up (deactivate) after this long with no good match
    private static final float ADAPT = 0.08f; // slow template adaptation on good matches (0 = fixed template)

    private boolean active;
    private int[] template; // luma template, (2*HALF+1)^2
    private int template_size; // side length
    private float center_x, center_y; // current tracked centre, bitmap pixels
    private long last_good_match_time;
    private boolean last_update_found;

    private float scale = 1.0f; // S21FE AUG: subject size relative to when tracking started

    private int[] luma_cache; // reused per-frame luma buffer
    private int cache_w, cache_h;

    public boolean isActive() {
        return active;
    }

    public float getCenterX() {
        return center_x;
    }

    public float getCenterY() {
        return center_y;
    }

    /** S21FE AUG: apparent subject size relative to when tracking started (1 = unchanged). */
    public float getScale() {
        return scale;
    }

    /** Whether the most recent update() located the subject with acceptable confidence. */
    public boolean lastUpdateFound() {
        return last_update_found;
    }

    public synchronized void stop() {
        if( MyDebug.LOG )
            Log.d(TAG, "stop tracking");
        active = false;
        template = null;
        luma_cache = null;
    }

    private int[] extractLuma(Bitmap bitmap) {
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        if( luma_cache == null || cache_w != w || cache_h != h ) {
            luma_cache = new int[w * h];
            cache_w = w;
            cache_h = h;
        }
        // reuse luma_cache as a scratch int[] for ARGB, then convert in place
        bitmap.getPixels(luma_cache, 0, w, 0, 0, w, h);
        for(int i = 0; i < luma_cache.length; i++) {
            int p = luma_cache[i];
            int r = (p >> 16) & 0xff;
            int g = (p >> 8) & 0xff;
            int b = p & 0xff;
            // fast approximate luma (weighted toward green)
            luma_cache[i] = (r + 2 * g + b) >> 2;
        }
        return luma_cache;
    }

    /** Begin tracking a subject centred at (cx, cy) in the supplied preview bitmap. */
    public synchronized void start(Bitmap bitmap, float cx, float cy) {
        if( bitmap == null )
            return;
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        int icx = Math.round(cx);
        int icy = Math.round(cy);
        // clamp so the template fits fully inside the bitmap
        icx = Math.max(TEMPLATE_HALF, Math.min(w - 1 - TEMPLATE_HALF, icx));
        icy = Math.max(TEMPLATE_HALF, Math.min(h - 1 - TEMPLATE_HALF, icy));
        if( w < 2 * TEMPLATE_HALF + 1 || h < 2 * TEMPLATE_HALF + 1 ) {
            if( MyDebug.LOG )
                Log.d(TAG, "bitmap too small to track");
            return;
        }
        int[] luma = extractLuma(bitmap);
        template_size = 2 * TEMPLATE_HALF + 1;
        template = new int[template_size * template_size];
        int idx = 0;
        for(int dy = -TEMPLATE_HALF; dy <= TEMPLATE_HALF; dy++) {
            int row = (icy + dy) * w;
            for(int dx = -TEMPLATE_HALF; dx <= TEMPLATE_HALF; dx++) {
                template[idx++] = luma[row + icx + dx];
            }
        }
        center_x = icx;
        center_y = icy;
        scale = 1.0f;
        ref = null;
        ref_pending = false;
        active = true;
        last_good_match_time = System.currentTimeMillis();
        last_update_found = true;
        if( MyDebug.LOG )
            Log.d(TAG, "start tracking at " + icx + ", " + icy);
    }

    // S21FE AUG: size estimate against a fixed reference patch taken once the subject is in focus.
    // The tracking template adapts slowly and must not be used for this: comparing against an
    // ever-changing template (and resampling it) lets small errors add up into a steady drift.
    private static final int REF_HALF = 12;
    private static final float SCALE_STEP = 1.04f;
    private static final int SCALE_VOTES = 3;    // consecutive frames (at ~25/s) that must agree before the size changes
    private int[] ref;                           // zero-mean reference patch at scale 1
    private boolean ref_pending;
    private volatile boolean scale_frozen;
    private int vote_dir, vote_n;

    /** S21FE AUG: take a new reference patch on the next good frame; the size there counts as 1. */
    public synchronized void captureReference() {
        ref = null;
        ref_pending = true;
    }

    public boolean hasReference() {
        return ref != null;
    }

    /** S21FE AUG: while the lens moves, blur changes the subject's look, so size is not read then. */
    public void setScaleFrozen(boolean frozen) {
        scale_frozen = frozen;
    }

    private boolean fits(int w, int h, float cx, float cy, float s) {
        float r = REF_HALF * s + 1;
        return cx - r >= 0 && cy - r >= 0 && cx + r < w - 1 && cy + r < h - 1;
    }

    private void updateScale(int[] luma, int w, int h, int bx, int by) {
        int n = 2 * REF_HALF + 1;
        if( ref_pending ) {
            if( !fits(w, h, bx, by, 1.0f) )
                return;
            ref = new int[n * n];
            long sum = 0;
            for(int dy = -REF_HALF, i = 0; dy <= REF_HALF; dy++)
                for(int dx = -REF_HALF; dx <= REF_HALF; dx++, i++)
                    sum += ref[i] = luma[(by + dy) * w + bx + dx];
            int mean = (int)(sum / ref.length);
            for(int i = 0; i < ref.length; i++)
                ref[i] -= mean;
            ref_pending = false;
            scale = 1.0f;
            vote_n = 0;
            return;
        }
        if( ref == null || scale_frozen ) {
            vote_n = 0;
            return;
        }
        float[] cand = {scale / SCALE_STEP, scale, scale * SCALE_STEP};
        long[] cost = new long[3];
        int[] v = new int[n * n];
        for(int k = 0; k < 3; k++) {
            float s = cand[k];
            if( !fits(w, h, bx, by, s) ) {
                cost[k] = Long.MAX_VALUE;
                continue;
            }
            long sum = 0;
            for(int dy = -REF_HALF, i = 0; dy <= REF_HALF; dy++)
                for(int dx = -REF_HALF; dx <= REF_HALF; dx++, i++)
                    sum += v[i] = sample(luma, w, bx + dx * s, by + dy * s);
            int mean = (int)(sum / v.length);
            long c = 0;
            for(int i = 0; i < v.length; i++) {
                int d = v[i] - mean - ref[i];
                c += d < 0 ? -d : d;
            }
            cost[k] = c;
        }
        int best = cost[0] < cost[2] ? 0 : 2;
        int dir = cost[1] != Long.MAX_VALUE && cost[best] < cost[1] * 0.94f ? (best == 0 ? -1 : 1) : 0;
        if( dir != 0 && dir == vote_dir ) {
            vote_n++;
        }
        else {
            vote_dir = dir;
            vote_n = dir != 0 ? 1 : 0;
        }
        if( vote_n >= SCALE_VOTES ) {
            scale = Math.max(0.35f, Math.min(3.0f, cand[best]));
            vote_n = 0;
        }
    }

    private static int sample(int[] luma, int w, float x, float y) {
        int x0 = (int)x, y0 = (int)y;
        float fx = x - x0, fy = y - y0;
        int i = y0 * w + x0;
        float a = luma[i] + (luma[i + 1] - luma[i]) * fx;
        float b = luma[i + w] + (luma[i + w + 1] - luma[i + w]) * fx;
        return Math.round(a + (b - a) * fy);
    }

    /** Search the supplied frame for the template near the last known position and update
     *  the tracked centre. Returns true if a confident match was found this frame. */
    public synchronized boolean update(Bitmap bitmap) {
        last_update_found = false;
        if( !active || template == null || bitmap == null )
            return false;
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        int[] luma = extractLuma(bitmap);

        int cx = Math.round(center_x);
        int cy = Math.round(center_y);
        int best_x = cx;
        int best_y = cy;
        long best_sad = Long.MAX_VALUE;

        int half = TEMPLATE_HALF;
        // candidate centre ranges, kept so the template stays inside the frame
        int min_cx = half, max_cx = w - 1 - half;
        int min_cy = half, max_cy = h - 1 - half;

        for(int oy = -SEARCH_RADIUS; oy <= SEARCH_RADIUS; oy++) {
            int tcy = cy + oy;
            if( tcy < min_cy || tcy > max_cy )
                continue;
            for(int ox = -SEARCH_RADIUS; ox <= SEARCH_RADIUS; ox++) {
                int tcx = cx + ox;
                if( tcx < min_cx || tcx > max_cx )
                    continue;
                long sad = 0;
                int tidx = 0;
                for(int dy = -half; dy <= half; dy++) {
                    int row = (tcy + dy) * w + (tcx - half);
                    for(int dx = 0; dx < template_size; dx++) {
                        int diff = luma[row + dx] - template[tidx++];
                        sad += diff < 0 ? -diff : diff;
                    }
                    // early-out: if already worse than best, abandon this candidate
                    if( sad >= best_sad )
                        break;
                }
                if( sad < best_sad ) {
                    best_sad = sad;
                    best_x = tcx;
                    best_y = tcy;
                }
            }
        }

        int num_pixels = template_size * template_size;
        long mean_sad = best_sad == Long.MAX_VALUE ? Long.MAX_VALUE : best_sad / num_pixels;
        long now = System.currentTimeMillis();

        if( mean_sad <= LOST_SAD_PER_PIXEL ) {
            center_x = best_x;
            center_y = best_y;
            last_good_match_time = now;
            last_update_found = true;
            // slow template adaptation so gradual appearance changes don't accumulate into a loss
            updateScale(luma, w, h, best_x, best_y);
            if( ADAPT > 0.0f ) {
                int idx = 0;
                for(int dy = -half; dy <= half; dy++) {
                    int row = (best_y + dy) * w + (best_x - half);
                    for(int dx = 0; dx < template_size; dx++) {
                        int cur = luma[row + dx];
                        template[idx] = Math.round(template[idx] * (1.0f - ADAPT) + cur * ADAPT);
                        idx++;
                    }
                }
            }
            if( MyDebug.LOG )
                Log.d(TAG, "tracked to " + best_x + ", " + best_y + " (mean SAD " + mean_sad + ")");
            return true;
        }
        else {
            // no confident match this frame; keep last centre, give up after a timeout
            if( now - last_good_match_time > LOST_TIMEOUT_MS ) {
                if( MyDebug.LOG )
                    Log.d(TAG, "lost subject, deactivating (mean SAD " + mean_sad + ")");
                stop();
            }
            return false;
        }
    }
}
