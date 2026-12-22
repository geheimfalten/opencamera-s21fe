package net.sourceforge.opencamera;

import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;
import android.util.Log;

/** S21FE: lossless JPEG re-optimization via mozjpeg (optimized Huffman tables + progressive
 *  scans). Makes JPG files smaller with no quality loss and full .jpg compatibility.
 *
 *  Everything here degrades gracefully: if the native library cannot be loaded or the
 *  optimization fails for any reason, the original bytes are returned unchanged, so a photo
 *  is never lost or corrupted by this feature. */
public class MozJpeg {
    private static final String TAG = "MozJpeg";

    private static boolean lib_loaded;
    private static boolean lib_load_failed;

    private static synchronized boolean ensureLoaded() {
        if( lib_loaded )
            return true;
        if( lib_load_failed )
            return false;
        try {
            System.loadLibrary("mozjpeg_jni");
            lib_loaded = true;
        }
        catch(Throwable t) {
            Log.e(TAG, "failed to load mozjpeg_jni", t);
            lib_load_failed = true;
        }
        return lib_loaded;
    }

    /** Whether mozjpeg optimization should be applied: enabled in preferences AND the output
     *  format is plain JPEG (not WebP/PNG/Ultra-HDR JPEG). */
    public static boolean isEnabled(Context context) {
        try {
            SharedPreferences p = PreferenceManager.getDefaultSharedPreferences(context);
            if( !p.getBoolean(PreferenceKeys.MozJpegPreferenceKey, true) )
                return false;
            String fmt = p.getString(PreferenceKeys.ImageFormatPreferenceKey, "preference_image_format_jpeg");
            return "preference_image_format_jpeg".equals(fmt);
        }
        catch(Exception e) {
            return false;
        }
    }

    /** Losslessly re-optimize a JPEG. Returns the smaller optimized bytes, or the original
     *  array if optimization failed or didn't reduce the size. Never throws. */
    public static byte[] optimize(byte[] jpeg) {
        if( jpeg == null || !ensureLoaded() )
            return jpeg;
        try {
            byte[] out = nativeOptimize(jpeg);
            if( out != null && out.length > 0 && out.length < jpeg.length )
                return out;
        }
        catch(Throwable t) {
            Log.e(TAG, "mozjpeg optimize failed", t);
        }
        return jpeg;
    }

    private static native byte[] nativeOptimize(byte[] jpeg);
}
