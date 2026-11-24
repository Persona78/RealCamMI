package net.sourceforge.opencamera.realcammi;

import android.graphics.Bitmap;
import android.util.Log;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.face.Face;
import com.google.mlkit.vision.face.FaceDetection;
import com.google.mlkit.vision.face.FaceDetector;
import com.google.mlkit.vision.face.FaceDetectorOptions;

import java.util.List;

/** [REALCAMMI FORK 2026-10-08] Scores how "good" the faces in one Best Shot candidate frame
 *  look (eyes open, smiling), so MyApplicationInterface.handleBestShotFrame() can combine that
 *  with the existing sharpness score instead of choosing on sharpness alone.
 *
 *  Uses ML Kit Face Detection (bundled model - no Google Play services download), with
 *  classification enabled (eye-open and smiling probabilities). Detection is asynchronous: the
 *  result is delivered to the [Callback] on the main thread (ML Kit's default Task executor),
 *  which is the same thread the camera delivers onPictureTaken() on, so Best Shot's state
 *  needs no extra locking.
 *
 *  Score meaning ([0,1], higher = better): 0.7 * (worst eyes-open probability among the faces,
 *  so ONE blinking person penalises the whole frame) + 0.3 * (average smiling probability).
 *  Returns {@link #NO_SCORE} (-1) when no face is found or detection fails - callers must treat
 *  that as "no information", never as "bad".
 */
public class BestShotFaceScorer {
    private static final String TAG = "BestShotFaceScorer";

    /** Returned when there is no usable face information for a frame. */
    public static final float NO_SCORE = -1.0f;

    // Faces whose head is narrower than this fraction of the image width are ignored (background
    // people): their eye/smile probabilities are unreliable and shouldn't decide the winner.
    private static final float MIN_FACE_SIZE = 0.08f;

    // Neutral values used when ML Kit can't estimate a probability for a face (e.g. sunglasses).
    private static final float NEUTRAL_EYES_OPEN = 0.7f;
    private static final float NEUTRAL_SMILE = 0.5f;

    public interface Callback {
        /** Called once per score() call, on the main thread. [face_score] is in [0,1], or NO_SCORE. */
        void onScore(float face_score);
    }

    private final FaceDetector detector;

    public BestShotFaceScorer() {
        FaceDetectorOptions options = new FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
                .setContourMode(FaceDetectorOptions.CONTOUR_MODE_NONE)
                .setMinFaceSize(MIN_FACE_SIZE)
                .build();
        detector = FaceDetection.getClient(options);
    }

    /** Starts scoring [bitmap]. [rotation_degrees] is how much the bitmap must be rotated
     *  clockwise to be upright (0/90/180/270). [callback] is ALWAYS called exactly once, even on
     *  failure (with NO_SCORE). The caller keeps ownership of [bitmap] and may only recycle it
     *  after the callback has been called.
     */
    public void score(Bitmap bitmap, int rotation_degrees, final Callback callback) {
        try {
            InputImage input = InputImage.fromBitmap(bitmap, rotation_degrees);
            detector.process(input)
                    .addOnSuccessListener(faces -> callback.onScore(computeScore(faces)))
                    .addOnFailureListener(e -> {
                        if( MyDebug.LOG )
                            Log.e(TAG, "face detection failed: " + e.getMessage());
                        callback.onScore(NO_SCORE);
                    });
        }
        catch(Throwable t) {
            if( MyDebug.LOG )
                Log.e(TAG, "couldn't start face detection: " + t.getMessage());
            callback.onScore(NO_SCORE);
        }
    }

    /** Package-private so it could be unit-tested without ML Kit running. */
    static float computeScore(List<Face> faces) {
        if( faces == null || faces.isEmpty() )
            return NO_SCORE;
        float worst_eyes = 1.0f;
        float smile_sum = 0.0f;
        for(Face face : faces) {
            Float left = face.getLeftEyeOpenProbability();
            Float right = face.getRightEyeOpenProbability();
            float eyes;
            if( left != null && right != null )
                eyes = Math.min(left, right);
            else if( left != null )
                eyes = left;
            else if( right != null )
                eyes = right;
            else
                eyes = NEUTRAL_EYES_OPEN;
            worst_eyes = Math.min(worst_eyes, eyes);

            Float smile = face.getSmilingProbability();
            smile_sum += ( smile != null ) ? smile : NEUTRAL_SMILE;
        }
        float avg_smile = smile_sum / faces.size();
        return 0.7f * worst_eyes + 0.3f * avg_smile;
    }

    public void close() {
        try {
            detector.close();
        }
        catch(Exception e) {
            // nothing useful to do if releasing the detector fails
        }
    }
}
