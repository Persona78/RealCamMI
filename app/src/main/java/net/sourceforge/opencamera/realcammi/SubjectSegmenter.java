package net.sourceforge.opencamera.realcammi;

import android.graphics.Bitmap;
import android.os.Looper;
import android.util.Log;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.segmentation.Segmentation;
import com.google.mlkit.vision.segmentation.SegmentationMask;
import com.google.mlkit.vision.segmentation.Segmenter;
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.concurrent.TimeUnit;

/** [REALCAMMI FORK 2026-10-08] Finds the PEOPLE in a photo, for DepthEffect's subject-aware
 *  refinement. Wraps ML Kit Selfie Segmentation (bundled model, ~4.5 MB, no Google Play
 *  services download) in SINGLE_IMAGE_MODE.
 *
 *  Only detects people - not pets, objects, etc. For photos without a person the mask is mostly
 *  empty and DepthEffect ignores it, falling back to its depth-only behaviour.
 *
 *  segment() BLOCKS until ML Kit finishes, so it must not be called on the main thread (it
 *  refuses, returning null). DepthEffect.apply() runs on ImageSaver's background thread.
 */
public class SubjectSegmenter {
    private static final String TAG = "SubjectSegmenter";
    private static final long TIMEOUT_SECONDS = 5;

    /** Foreground confidence per pixel, row-major, each value in [0,1] (1 = person). */
    public static class Mask {
        public final int width;
        public final int height;
        public final float [] data;

        Mask(int width, int height, float [] data) {
            this.width = width;
            this.height = height;
            this.data = data;
        }
    }

    private final Segmenter segmenter;

    public SubjectSegmenter() {
        SelfieSegmenterOptions options = new SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
                .build();
        segmenter = Segmentation.getClient(options);
    }

    /** Returns the person mask for [bitmap] (the mask has the same size as the bitmap), or null if
     *  it couldn't be computed (called on the main thread, timeout, ML Kit failure...). Never throws.
     *  ML Kit needs the image to be at least 256x256 for an accurate result.
     */
    public Mask segment(Bitmap bitmap) {
        if( Looper.myLooper() == Looper.getMainLooper() ) {
            if( MyDebug.LOG )
                Log.e(TAG, "segment() must not be called on the main thread");
            return null;
        }
        try {
            InputImage input = InputImage.fromBitmap(bitmap, 0);
            SegmentationMask mask = Tasks.await(segmenter.process(input), TIMEOUT_SECONDS, TimeUnit.SECONDS);
            int w = mask.getWidth();
            int h = mask.getHeight();
            ByteBuffer buffer = mask.getBuffer();
            buffer.rewind();
            FloatBuffer floats = buffer.asFloatBuffer();
            if( w <= 0 || h <= 0 || floats.remaining() < w * h ) {
                if( MyDebug.LOG )
                    Log.e(TAG, "unexpected mask size: " + w + "x" + h + ", floats: " + floats.remaining());
                return null;
            }
            float [] data = new float[w * h];
            floats.get(data, 0, w * h);
            return new Mask(w, h, data);
        }
        catch(Throwable t) {
            if( MyDebug.LOG )
                Log.e(TAG, "person segmentation failed: " + t.getMessage());
            return null;
        }
    }

    public void close() {
        try {
            segmenter.close();
        }
        catch(Exception e) {
            // nothing useful to do if releasing the segmenter fails
        }
    }
}
