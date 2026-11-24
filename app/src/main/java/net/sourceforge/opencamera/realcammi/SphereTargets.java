package net.sourceforge.opencamera.realcammi;

import java.util.ArrayList;
import java.util.List;

/** [REALCAMMI FORK 2026-10-11] Plans the sequence of directions to shoot for a Photo Sphere
 *  (360 x 180 degree panorama).
 *
 *  Directions are unit vectors [x, y, z] in the gyro sensor's "world" frame: the frame of the
 *  device at the moment recording started, with x to the right, y up and the camera looking
 *  along -z (the same convention as GyroSensor targets and MyApplicationInterface's panorama
 *  strip). The first direction is always the starting direction (0, 0, -1), which is where the
 *  first photo is taken.
 *
 *  The sphere is covered with horizontal rows of shots: the centre row at pitch 0, then rows
 *  above and below. Each row has as many shots as are needed at its latitude (rows near the
 *  poles need far fewer, because the longitudes converge).
 *
 *  The centre row and the two rows next to it share the same columns (a regular grid), so any block of
 *  neighbouring points - say 4 columns by 2 rows - covers a clean rectangle: a user who doesn't finish the
 *  sphere still gets a tidy rectangular photo instead of a ragged shape. Each point has neighbours to the
 *  left, right, above, below AND diagonally, and the user can reach the next point in any direction. (The
 *  polar rows, which need far fewer columns, have their own.)
 *
 *  The list order is only the order in which the points were generated (the first is the
 *  starting direction): MyApplicationInterface shows ALL the points that are still to be shot
 *  and lets the user shoot them in any order.
 *
 *  Pure Java, no Android dependencies.
 */
public class SphereTargets {
    /** Fraction of the field of view moved between neighbouring shots (so 1 - this is the
     *  overlap): 0.6 means 40% overlap, enough for the stitcher's overlap-based refinement.
     */
    public static final float DEFAULT_STEP_FRACTION = 0.6f;

    /** @param fov_h_deg Horizontal field of view of one (portrait) photo, in degrees.
     *  @param fov_v_deg Vertical field of view of one (portrait) photo, in degrees.
     *  @param step_fraction See DEFAULT_STEP_FRACTION.
     */
    public static List<float []> plan(float fov_h_deg, float fov_v_deg, float step_fraction) {
        // rows above/below the centre: the outermost row is placed so that its frame reaches
        // past the pole (its centre pitch + 0.5 fov_v >= 90 + a small margin)
        float top_pitch = 90.0f - 0.45f * fov_v_deg;
        int n_up = Math.max(1, (int) Math.ceil(top_pitch / (step_fraction * fov_v_deg)));
        float pitch_step = top_pitch / n_up;

        List<float []> targets = new ArrayList<>();
        float [] last = {0.0f, 0.0f, -1.0f};

        // row order: centre, then up, then down
        List<Float> pitches = new ArrayList<>();
        List<Integer> row_numbers = new ArrayList<>(); // 0 for the centre row, then 1.. above and 1.. below
        pitches.add(0.0f);
        row_numbers.add(0);
        for(int k=1;k<=n_up;k++) {
            pitches.add(k * pitch_step);
            row_numbers.add(k);
        }
        for(int k=1;k<=n_up;k++) {
            pitches.add(- k * pitch_step);
            row_numbers.add(k);
        }

        for(int r=0;r<pitches.size();r++) {
            float pitch_deg = pitches.get(r);
            double pitch = Math.toRadians(pitch_deg);
            int n_cols = (int) Math.ceil(360.0 * Math.cos(pitch) / (step_fraction * fov_h_deg));
            n_cols = Math.max(1, n_cols);
            // The centre row and the rows next to it (up to 40 degrees) share the centre row's columns: that is a
            // little more than they need (their photos reach further round at that latitude) but makes a regular grid
            if( row_numbers.get(r) <= 1 && Math.abs(pitch_deg) <= 40.0f )
                n_cols = Math.max(n_cols, (int) Math.ceil(360.0 / (step_fraction * fov_h_deg)));
            List<float []> row = new ArrayList<>();
            for(int c=0;c<n_cols;c++) {
                double yaw = Math.toRadians(c * 360.0 / n_cols);
                row.add(direction(yaw, pitch));
            }
            if( pitch_deg == 0.0f ) {
                // the centre row starts at the starting direction (yaw 0) and sweeps to the right
                targets.addAll(row);
                last = row.get(row.size()-1);
            }
            else {
                // nearest-neighbour ordering, starting from where the previous row ended
                while( !row.isEmpty() ) {
                    int best = 0;
                    float best_dot = -2.0f;
                    for(int i=0;i<row.size();i++) {
                        float [] v = row.get(i);
                        float dot = v[0]*last[0] + v[1]*last[1] + v[2]*last[2];
                        if( dot > best_dot ) {
                            best_dot = dot;
                            best = i;
                        }
                    }
                    last = row.remove(best);
                    targets.add(last);
                }
            }
        }
        return targets;
    }

    /** Unit direction for a yaw (positive towards the right, 0 = starting direction) and pitch
     *  (positive = up), in radians.
     */
    public static float [] direction(double yaw, double pitch) {
        double cos_pitch = Math.cos(pitch);
        return new float[]{
                (float) (Math.sin(yaw) * cos_pitch),
                (float) Math.sin(pitch),
                (float) (-Math.cos(yaw) * cos_pitch)
        };
    }
}
