// S21FE: JNI wrapper around mozjpeg for lossless JPEG re-optimization.
//
// We take an existing JPEG (either the hardware-encoded capture, or the result of
// Android's Bitmap.compress) and recompress its DCT coefficients with optimized Huffman
// tables and a progressive scan script. This is PIXEL-IDENTICAL (no re-quantization, no
// generational quality loss) and typically shaves 5-20% off the file size. EXIF/ICC and
// other metadata markers are preserved.

#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <setjmp.h>

#include "jpeglib.h"

struct my_error_mgr {
    struct jpeg_error_mgr pub;
    jmp_buf setjmp_buffer;
};

static void my_error_exit(j_common_ptr cinfo) {
    struct my_error_mgr *myerr = (struct my_error_mgr *) cinfo->err;
    longjmp(myerr->setjmp_buffer, 1);
}

JNIEXPORT jbyteArray JNICALL
Java_net_sourceforge_opencamera_MozJpeg_nativeOptimize(JNIEnv *env, jclass clazz, jbyteArray input) {
    (void) clazz;

    jsize in_len = (*env)->GetArrayLength(env, input);
    if (in_len <= 0)
        return NULL;
    jbyte *in_buf = (*env)->GetByteArrayElements(env, input, NULL);
    if (in_buf == NULL)
        return NULL;

    struct jpeg_decompress_struct srcinfo;
    struct jpeg_compress_struct dstinfo;
    struct my_error_mgr jsrcerr, jdsterr;
    unsigned char *out_buf = NULL;
    unsigned long out_size = 0;
    jbyteArray result = NULL;

    srcinfo.err = jpeg_std_error(&jsrcerr.pub);
    jsrcerr.pub.error_exit = my_error_exit;
    dstinfo.err = jpeg_std_error(&jdsterr.pub);
    jdsterr.pub.error_exit = my_error_exit;

    // on any libjpeg error, bail out cleanly and let the Java side keep the original bytes
    if (setjmp(jsrcerr.setjmp_buffer) || setjmp(jdsterr.setjmp_buffer)) {
        jpeg_destroy_decompress(&srcinfo);
        jpeg_destroy_compress(&dstinfo);
        if (out_buf)
            free(out_buf);
        (*env)->ReleaseByteArrayElements(env, input, in_buf, JNI_ABORT);
        return NULL;
    }

    jpeg_create_decompress(&srcinfo);
    jpeg_create_compress(&dstinfo);

    jpeg_mem_src(&srcinfo, (unsigned char *) in_buf, (unsigned long) in_len);

    // keep all metadata markers (EXIF in APP1, ICC in APP2, comments, etc.)
    jpeg_save_markers(&srcinfo, JPEG_COM, 0xFFFF);
    for (int m = 0; m < 16; m++)
        jpeg_save_markers(&srcinfo, JPEG_APP0 + m, 0xFFFF);

    jpeg_read_header(&srcinfo, TRUE);
    jvirt_barray_ptr *coef_arrays = jpeg_read_coefficients(&srcinfo);

    jpeg_copy_critical_parameters(&srcinfo, &dstinfo);
    dstinfo.optimize_coding = TRUE;     // optimized Huffman tables
    jpeg_simple_progression(&dstinfo);  // progressive scan script (smaller)

    jpeg_mem_dest(&dstinfo, &out_buf, &out_size);
    jpeg_write_coefficients(&dstinfo, coef_arrays);

    // copy saved markers across, skipping the JFIF/Adobe markers libjpeg writes itself
    for (jpeg_saved_marker_ptr marker = srcinfo.marker_list; marker != NULL; marker = marker->next) {
        if (dstinfo.write_JFIF_header &&
            marker->marker == JPEG_APP0 && marker->data_length >= 5 &&
            marker->data[0] == 'J' && marker->data[1] == 'F' && marker->data[2] == 'I' &&
            marker->data[3] == 'F' && marker->data[4] == 0)
            continue;
        if (dstinfo.write_Adobe_marker &&
            marker->marker == JPEG_APP0 + 14 && marker->data_length >= 5 &&
            marker->data[0] == 'A' && marker->data[1] == 'd' && marker->data[2] == 'o' &&
            marker->data[3] == 'b' && marker->data[4] == 'e')
            continue;
        jpeg_write_marker(&dstinfo, marker->marker, marker->data, marker->data_length);
    }

    jpeg_finish_compress(&dstinfo);
    jpeg_finish_decompress(&srcinfo);

    // only return the result if it actually came out smaller
    if (out_buf != NULL && out_size > 0 && out_size < (unsigned long) in_len) {
        result = (*env)->NewByteArray(env, (jsize) out_size);
        if (result != NULL)
            (*env)->SetByteArrayRegion(env, result, 0, (jsize) out_size, (jbyte *) out_buf);
    }

    jpeg_destroy_compress(&dstinfo);
    jpeg_destroy_decompress(&srcinfo);
    if (out_buf)
        free(out_buf);
    (*env)->ReleaseByteArrayElements(env, input, in_buf, JNI_ABORT);
    return result;
}
