package net.sourceforge.opencamera.realcammi;

import android.graphics.Rect;
import android.media.Image;
import android.util.Log;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.objects.DetectedObject;
import com.google.mlkit.vision.objects.ObjectDetection;
import com.google.mlkit.vision.objects.ObjectDetector;
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions;

import java.nio.ByteBuffer;
import java.util.List;

/** [REALCAMMI FORK 2026-10-08] "Object tracking focus": after the user taps to focus on an
 *  object, keeps following that object with ML Kit Object Detection and Tracking (STREAM_MODE,
 *  bundled model) and reports its new position so the focus/metering area can follow it.
 *
 *  Coordinates: everything in and out of this class is in Open Camera's "camera coordinates",
 *  i.e. -1000..1000 on both axes over the camera's (zoomed) field of view, in the sensor's own
 *  orientation - the same space Preview.touchEvent() already works in after
 *  preview_to_camera_matrix, and that CameraController.Area / setFocusAndMeteringArea() expect.
 *  [rotation_degrees] is how many degrees clockwise the analysis frame must be rotated to be
 *  upright for the user (Preview computes it as (sensor orientation - display rotation) mod
 *  360, the same rotation calculateCameraToPreviewMatrix() uses). It is given to ML Kit so the
 *  detector sees upright images; ML Kit returns bounding boxes in that upright space, which
 *  this class rotates back to camera coordinates.
 *
 *  Threading: onFrame() is called on the camera background thread and only copies the frame
 *  (the Image is NOT closed here - the caller still owns it). ML Kit delivers results, and so
 *  the Listener is called, on the main thread. start()/stop() are called from the main thread.
 *  Only the back camera is supported (a front camera would need mirroring).
 */
public class ObjectTracker {
    private static final String TAG = "ObjectTracker";

    /** Camera-coordinate range is [-1000, 1000]. */
    private static final float RANGE = 2000.0f;
    // Don't report movements smaller than this (camera units, 2% of the range): avoids constantly
    // rewriting the AF/AE regions - and so possible focus hunting - for detector jitter.
    private static final float MOVE_THRESHOLD = 40.0f;
    // A detected object may be selected by the tap if its centre is within this distance (20% of
    // the range) of the tap and no object contains the tap.
    private static final float SELECT_MAX_DISTANCE = 400.0f;
    // If the tracked ID disappears but another object is this close to the last position, adopt
    // it (ML Kit sometimes gives the same object a new ID after a brief occlusion).
    private static final float REACQUIRE_MAX_DISTANCE = 250.0f;
    // Frames (at ~7 fps) to keep trying to find the tapped object before giving up (~1.5 s)...
    private static final int MAX_SELECT_ATTEMPTS = 10;
    // ...and frames the tracked object may go missing before tracking is considered lost (~1.7 s).
    private static final int MAX_MISSED_FRAMES = 12;
    // Smoothing of the reported position: new = old + alpha * (measured - old).
    private static final float SMOOTHING_ALPHA = 0.6f;
    private static final int NO_ID = -1;

    public interface Listener {
        /** The tracked object moved to (camera_x, camera_y), in camera coordinates. Main thread. */
        void onTargetMoved(float camera_x, float camera_y);

        /** The object could not be found (any more). Tracking has stopped. Main thread. */
        void onTargetLost();
    }

    private final ObjectDetector detector;
    private final Listener listener;

    private volatile boolean active = false;
    private volatile boolean busy = false; // a frame is being processed by ML Kit
    private volatile int rotation_degrees = 0;

    // State below is only touched on the main thread (start/stop and ML Kit's callbacks).
    private float target_x, target_y; // last known position (the tap, until the object is found)
    private int target_id = NO_ID;
    private int select_attempts = 0;
    private int missed_frames = 0;
    private float last_reported_x, last_reported_y;
    private int session = 0; // bumped by start()/stop(): results from an older session are ignored

    public ObjectTracker(Listener listener) {
        this.listener = listener;
        ObjectDetectorOptions options = new ObjectDetectorOptions.Builder()
                .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
                .enableMultipleObjects()
                .build();
        detector = ObjectDetection.getClient(options);
    }

    public boolean isActive() {
        return active;
    }

    /** Starts tracking the object at the given camera-coordinate position (the user's tap). */
    public void start(float camera_x, float camera_y, int rotation_degrees) {
        session++;
        this.rotation_degrees = rotation_degrees;
        target_x = camera_x;
        target_y = camera_y;
        last_reported_x = camera_x;
        last_reported_y = camera_y;
        target_id = NO_ID;
        select_attempts = 0;
        missed_frames = 0;
        busy = false;
        active = true;
        if( MyDebug.LOG )
            Log.d(TAG, "start at " + camera_x + ", " + camera_y + ", rotation " + rotation_degrees);
    }

    public void stop() {
        if( active && MyDebug.LOG )
            Log.d(TAG, "stop");
        session++;
        active = false;
        busy = false;
        target_id = NO_ID;
    }

    public void close() {
        stop();
        try {
            detector.close();
        }
        catch(Exception e) {
            // nothing useful to do if releasing the detector fails
        }
    }

    /** Feeds one analysis frame (YUV_420_888). Copies what it needs and returns immediately; does
     *  NOT close [image]. Frames arriving while the previous one is still being processed are
     *  dropped.
     */
    public void onFrame(Image image) {
        if( !active || busy )
            return;
        final int rotation = rotation_degrees;
        final int width = image.getWidth();
        final int height = image.getHeight();
        byte [] nv21 = yuv420ToNv21(image);
        if( nv21 == null )
            return;
        final int current_session = session;
        busy = true;
        try {
            InputImage input = InputImage.fromByteArray(nv21, width, height, rotation, InputImage.IMAGE_FORMAT_NV21);
            detector.process(input)
                    .addOnSuccessListener(objects -> {
                        busy = false;
                        if( current_session == session && active )
                            handleObjects(objects, width, height, rotation);
                    })
                    .addOnFailureListener(e -> {
                        busy = false;
                        if( MyDebug.LOG )
                            Log.e(TAG, "object detection failed: " + e.getMessage());
                    });
        }
        catch(Throwable t) {
            busy = false;
            if( MyDebug.LOG )
                Log.e(TAG, "couldn't start object detection: " + t.getMessage());
        }
    }

    private void handleObjects(List<DetectedObject> objects, int frame_width, int frame_height, int rotation) {
        // Bounding boxes are in the upright (rotated) image, whose size swaps for 90/270.
        boolean swap = ( rotation == 90 || rotation == 270 );
        float upright_w = swap ? frame_height : frame_width;
        float upright_h = swap ? frame_width : frame_height;

        DetectedObject found = null;
        float found_x = 0.0f, found_y = 0.0f;

        if( target_id == NO_ID ) {
            // Still looking for the object the user tapped: prefer one whose box contains the tap,
            // otherwise the nearest centre within SELECT_MAX_DISTANCE.
            float best_distance = Float.MAX_VALUE;
            boolean best_contains = false;
            for(DetectedObject object : objects) {
                if( object.getTrackingId() == null )
                    continue;
                float [] box = toCameraRect(object.getBoundingBox(), upright_w, upright_h, rotation);
                float cx = (box[0] + box[2]) * 0.5f;
                float cy = (box[1] + box[3]) * 0.5f;
                boolean contains = target_x >= box[0] && target_x <= box[2] && target_y >= box[1] && target_y <= box[3];
                float distance = distance(cx, cy, target_x, target_y);
                if( contains && !best_contains ) {
                    best_contains = true;
                    best_distance = distance; // first container wins over any non-container
                    found = object;
                    found_x = cx;
                    found_y = cy;
                }
                else if( contains == best_contains && distance < best_distance && ( contains || distance <= SELECT_MAX_DISTANCE ) ) {
                    best_distance = distance;
                    found = object;
                    found_x = cx;
                    found_y = cy;
                }
            }
            if( found == null ) {
                select_attempts++;
                if( select_attempts >= MAX_SELECT_ATTEMPTS )
                    lost();
                return;
            }
            target_id = found.getTrackingId();
            if( MyDebug.LOG )
                Log.d(TAG, "selected object with tracking id " + target_id);
        }
        else {
            // Follow the tracked ID; if it vanished, fall back to a very close neighbour.
            float nearest_distance = Float.MAX_VALUE;
            DetectedObject nearest = null;
            float nearest_x = 0.0f, nearest_y = 0.0f;
            for(DetectedObject object : objects) {
                Integer id = object.getTrackingId();
                if( id == null )
                    continue;
                float [] box = toCameraRect(object.getBoundingBox(), upright_w, upright_h, rotation);
                float cx = (box[0] + box[2]) * 0.5f;
                float cy = (box[1] + box[3]) * 0.5f;
                if( id == target_id ) {
                    found = object;
                    found_x = cx;
                    found_y = cy;
                    break;
                }
                float distance = distance(cx, cy, target_x, target_y);
                if( distance < nearest_distance ) {
                    nearest_distance = distance;
                    nearest = object;
                    nearest_x = cx;
                    nearest_y = cy;
                }
            }
            if( found == null && nearest != null && nearest_distance <= REACQUIRE_MAX_DISTANCE ) {
                found = nearest;
                found_x = nearest_x;
                found_y = nearest_y;
                target_id = nearest.getTrackingId();
                if( MyDebug.LOG )
                    Log.d(TAG, "re-acquired object with new tracking id " + target_id);
            }
            if( found == null ) {
                missed_frames++;
                if( missed_frames >= MAX_MISSED_FRAMES )
                    lost();
                return;
            }
        }

        missed_frames = 0;
        // Smooth the measured position, then only report meaningful movement.
        target_x += SMOOTHING_ALPHA * (found_x - target_x);
        target_y += SMOOTHING_ALPHA * (found_y - target_y);
        if( distance(target_x, target_y, last_reported_x, last_reported_y) >= MOVE_THRESHOLD ) {
            last_reported_x = target_x;
            last_reported_y = target_y;
            listener.onTargetMoved(target_x, target_y);
        }
    }

    private void lost() {
        if( MyDebug.LOG )
            Log.d(TAG, "target lost");
        stop();
        listener.onTargetLost();
    }

    private static float distance(float x0, float y0, float x1, float y1) {
        float dx = x0 - x1;
        float dy = y0 - y1;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    /** Converts a bounding box in the upright image (pixels) to camera coordinates, returned as
     *  {left, top, right, bottom} (min/max sorted). Camera coordinates are the upright
     *  coordinates (scaled to -1000..1000) rotated back by -rotation_degrees: the inverse of
     *  the clockwise rotation Preview.calculateCameraToPreviewMatrix() applies.
     */
    static float [] toCameraRect(Rect box, float upright_w, float upright_h, int rotation_degrees) {
        float [] xs = { box.left, box.right };
        float [] ys = { box.top, box.bottom };
        float min_x = Float.MAX_VALUE, min_y = Float.MAX_VALUE;
        float max_x = -Float.MAX_VALUE, max_y = -Float.MAX_VALUE;
        for(float px : xs) {
            for(float py : ys) {
                // upright pixels -> centred -1000..1000
                float ux = (px / upright_w) * RANGE - RANGE / 2.0f;
                float uy = (py / upright_h) * RANGE - RANGE / 2.0f;
                float cx, cy;
                switch( rotation_degrees ) {
                    case 90:
                        cx = uy;
                        cy = -ux;
                        break;
                    case 180:
                        cx = -ux;
                        cy = -uy;
                        break;
                    case 270:
                        cx = -uy;
                        cy = ux;
                        break;
                    default:
                        cx = ux;
                        cy = uy;
                        break;
                }
                min_x = Math.min(min_x, cx);
                max_x = Math.max(max_x, cx);
                min_y = Math.min(min_y, cy);
                max_y = Math.max(max_y, cy);
            }
        }
        return new float[]{ min_x, min_y, max_x, max_y };
    }

    /** Copies a YUV_420_888 image to an NV21 byte array, honouring row/pixel strides. Returns null
     *  if the image doesn't have the expected three planes.
     */
    private static byte [] yuv420ToNv21(Image image) {
        Image.Plane [] planes = image.getPlanes();
        if( planes == null || planes.length < 3 )
            return null;
        int width = image.getWidth();
        int height = image.getHeight();
        byte [] nv21 = new byte[width * height * 3 / 2];

        // duplicate(): independent position, so the Image's own buffers (also read later by
        // SceneDetector / ML Kit for the same frame) are left untouched
        ByteBuffer y_buffer = planes[0].getBuffer().duplicate();
        int y_row_stride = planes[0].getRowStride();
        int y_pixel_stride = planes[0].getPixelStride();
        int pos = 0;
        for(int row = 0; row < height; row++) {
            int offset = row * y_row_stride;
            if( y_pixel_stride == 1 ) {
                y_buffer.position(offset);
                y_buffer.get(nv21, pos, width);
                pos += width;
            }
            else {
                for(int col = 0; col < width; col++)
                    nv21[pos++] = y_buffer.get(offset + col * y_pixel_stride);
            }
        }

        // NV21 is V then U, interleaved, at half resolution
        ByteBuffer u_buffer = planes[1].getBuffer().duplicate();
        ByteBuffer v_buffer = planes[2].getBuffer().duplicate();
        int u_row_stride = planes[1].getRowStride();
        int v_row_stride = planes[2].getRowStride();
        int u_pixel_stride = planes[1].getPixelStride();
        int v_pixel_stride = planes[2].getPixelStride();
        for(int row = 0; row < height / 2; row++) {
            for(int col = 0; col < width / 2; col++) {
                nv21[pos++] = v_buffer.get(row * v_row_stride + col * v_pixel_stride);
                nv21[pos++] = u_buffer.get(row * u_row_stride + col * u_pixel_stride);
            }
        }
        return nv21;
    }
}
