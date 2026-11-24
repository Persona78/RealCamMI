package net.sourceforge.opencamera.realcammi;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

/** [REALCAMMI FORK 2026-10-11] Stitches the photos of a Photo Sphere into one equirectangular
 *  (360 x 180 degree) image.
 *
 *  The photos are placed on the sphere using the gyro rotation matrix recorded for each of them
 *  (device -> world, the GyroSensor convention: x right, y up, camera looking along -z, world =
 *  the device at the moment recording started). Because the gyro drifts (mostly in yaw - roll and
 *  pitch are held by the accelerometer), the placement is then refined by measuring how much
 *  neighbouring photos are displaced against each other in their overlaps, and solving for one
 *  small yaw/pitch correction per photo. Brightness differences between photos are removed with a
 *  per-photo, per-channel scale and offset (exposure, contrast and colour) solved from the same overlaps
 *  and anchored to the FIRST photo, so the whole sphere takes on the look of the first photo, and the
 *  photos are finally blended
 *  with weights that fade out towards each photo's edges.
 *
 *  Everything here is pure Java (no Android or OpenCV classes), so it can run - and be tested -
 *  anywhere. Memory use is bounded: the output is produced in bands of rows through [Sink], so the
 *  caller never needs the whole equirectangular image as an array.
 *
 *  Each photo may be upright, sideways or upside down (its roll can differ from photo to photo): the
 *  caller converts each photo's gyro rotation with applyRoll() so that image right / image up are the
 *  camera model's x / y axes, and gives each photo its own field of view.
 */
public class SphereStitcher {
    /** One photo. */
    public static class Frame {
        public final int width;
        public final int height;
        /** width * height * 3 bytes, row-major, R,G,B. */
        public final byte [] rgb;
        /** 3x3 row-major rotation matrix, device -> world (GyroSensor convention), already converted to the
         *  photo's own axes with applyRoll(). */
        public final float [] rotation;
        /** Horizontal field of view across the photo's width, degrees. It differs between photos taken with the
         *  phone upright (the camera's short side spans the width) and sideways (the long side does). */
        public final float fov_deg;

        public Frame(int width, int height, byte [] rgb, float [] rotation, float fov_deg) {
            this.width = width;
            this.height = height;
            this.rgb = rgb;
            this.rotation = rotation;
            this.fov_deg = fov_deg;
        }
    }

    /** Receives the output a band of rows at a time, top to bottom. */
    public interface Sink {
        /** @param y0 First row of the band, relative to the top of the rendered part (Layout.y).
         *  @param argb n_rows * Layout.w pixels, 0xFFRRGGBB. The array is reused after the call returns.
         */
        void writeRows(int y0, int n_rows, int [] argb);
    }

    /** Provides the photos one at a time, so that not all of them have to be in memory at once (a sphere has dozens,
     *  and the sharper the working resolution the bigger each one is).
     */
    public interface FrameSource {
        int size();

        /** Decodes photo i at the working resolution (all photos at the same scale, i.e. the same focal length in
         *  pixels). It may be called more than once for the same photo: the stitcher drops what it doesn't need any
         *  more, so the caller should not keep decoded photos itself.
         */
        Frame load(int i);
    }

    /** Where the stitched image sits inside the whole 360 x 180 degree sphere, in pixels of the whole-sphere
     *  equirectangular image. Only the part that was actually photographed is rendered (x, y, w, h); for a partial
     *  sphere this is what GPano calls the "cropped area". The middle column of the whole sphere is the world yaw
     *  center_yaw, chosen so that the photographed part never wraps around the left/right edge.
     */
    public static class Layout {
        public final int full_w, full_h;
        public final int x, y, w, h;
        public final double center_yaw; // radians
        public final boolean complete; // the whole sphere was photographed (then x = y = 0, w = full_w, h = full_h)

        Layout(int full_w, int full_h, int x, int y, int w, int h, double center_yaw, boolean complete) {
            this.full_w = full_w;
            this.full_h = full_h;
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
            this.center_yaw = center_yaw;
            this.complete = complete;
        }
    }

    // Where two photos overlap, the one that sees a pixel furthest from its own edge supplies it and the other photos only blend in
    // within this fraction of the photo's shorter side (a narrow seam): averaging the whole overlap would blur fine detail, as the
    // photos are never aligned to better than about a pixel.
    private static final double BLEND_FRACTION = 0.04;
    // A photo is turned round if its colour structure fits its neighbours this much better the other way up (cost ratio)
    private static final double FLIP_COST_RATIO = 0.7;
    private static final int LOW_RES = 4; // analysis canvas is 1/4 of the output size
    private static final int REFINE_PASSES = 1; // placement measure+solve passes
    private static final int BAND_ROWS = 64;
    private static final int COARSE_STEP = 3; // coarse search step, in analysis pixels
    private static final int COARSE_RANGE = 10; // coarse search +/- this many steps (= +/- 30 analysis px, ~ +/- 10 degrees)
    private static final int FINE_RANGE = 3; // fine search +/- this many analysis pixels around the coarse best
    private static final int MIN_OVERLAP_PIXELS = 1500; // analysis pixels, for a pair to be used at all
    private static final double MAX_COST_RATIO = 0.85; // best/median cost must be below this for a measurement to be trusted

    // ------------------------------------------------------------------------------------------
    // public helpers

    /** Width of the equirectangular output for these photos: about one output pixel per photo
     *  pixel, within [1024, max_width], and even.
     */
    public static int recommendedWidth(int frame_width, float fov_h_deg, int max_width) {
        double f = focalLength(frame_width, fov_h_deg);
        int w = (int) Math.round(2.0 * Math.PI * f);
        w = Math.min(max_width, Math.max(1024, w));
        return w & ~1;
    }

    /** Focal length in pixels for a photo [frame_width] pixels wide with the given horizontal field of view. */
    public static double focalLength(int frame_width, float fov_h_deg) {
        return (frame_width * 0.5) / Math.tan(Math.toRadians(fov_h_deg) * 0.5);
    }

    /** Which way up a photo is, as a "roll" index: 0 = phone held upright (portrait); 1 = landscape with the
     *  device's +x axis pointing up; 2 = portrait upside down; 3 = landscape with -x pointing up. The device axes
     *  are fixed to the camera, so how the phone is held decides which device axis is "up" in the photo. The
     *  roll can differ from photo to photo: the phone's orientation sensor switches between upright and sideways
     *  as the phone is turned, especially when it is tilted up or down.
     *
     *  This version reads the roll from the photo's EXIF rotation (degrees clockwise to make it upright: 0, 90, 180
     *  or 270, or -1 for "no tag") and the camera's sensor orientation (90 for a typical back camera). The photo is
     *  upright for a phone turned (exif - sensor) degrees clockwise from natural. Returns -1 if there is no tag.
     *  (An EXIF rotation of 0 is a real answer: for sensor orientation 90 the phone was turned 270 degrees.)
     */
    public static int rollFromExif(int exif_rotation, int sensor_orientation) {
        if( exif_rotation < 0 )
            return -1;
        switch( ((exif_rotation - sensor_orientation) % 360 + 360) % 360 ) {
            case 0:
                return 0;
            case 90:
                return 3;
            case 180:
                return 2;
            case 270:
                return 1;
            default:
                return -1;
        }
    }

    /** Fallback when there is no usable EXIF tag: the photo's shape says upright or sideways, and gravity as seen
     *  from this photo's device orientation says which way. [rotation] is the photo's raw device -> world matrix and
     *  [up] the gravity-up direction in the world frame (null if unknown).
     */
    public static int rollFromGravity(float [] rotation, float [] up, boolean landscape_photo) {
        double ux = 0.0, uy = 1.0;
        if( up != null ) {
            // device frame up = R^T * up
            ux = rotation[0]*up[0] + rotation[3]*up[1] + rotation[6]*up[2];
            uy = rotation[1]*up[0] + rotation[4]*up[1] + rotation[7]*up[2];
        }
        if( landscape_photo )
            return ux >= 0.0 ? 1 : 3;
        return uy >= 0.0 ? 0 : 2;
    }

    /** Returns [rotation] * Rz(roll): converts a device -> world matrix into the matrix for the photo's own axes
     *  (image right / image up / backwards), which is what the stitcher's camera model assumes (a photo taken
     *  with the phone held upright). roll is as in rollFromExif().
     */
    public static float [] applyRoll(float [] rotation, int roll) {
        float [] rz;
        switch( roll ) {
            case 1:
                rz = new float[]{0, 1, 0,  -1, 0, 0,  0, 0, 1};
                break;
            case 2:
                rz = new float[]{-1, 0, 0,  0, -1, 0,  0, 0, 1};
                break;
            case 3:
                rz = new float[]{0, -1, 0,  1, 0, 0,  0, 0, 1};
                break;
            default:
                return rotation.clone();
        }
        return multiply(rotation, rz);
    }

    /** Rotation that maps the world "up" given by [up] (a gravity-up vector in the world frame, or
     *  null) onto (0,1,0), as a 3x3 row-major matrix. Keeps the horizon level even if the device
     *  was tilted when recording started.
     */
    public static float [] levelRotation(float [] up) {
        float [] identity = {1,0,0, 0,1,0, 0,0,1};
        if( up == null )
            return identity;
        double mag = Math.sqrt(up[0]*up[0] + up[1]*up[1] + up[2]*up[2]);
        if( mag < 1.0e-6 )
            return identity;
        double ux = up[0]/mag, uy = up[1]/mag, uz = up[2]/mag;
        // axis = u x (0,1,0) = (-uz, 0, ux); sin = |axis|; cos = u.(0,1,0) = uy
        double ax = -uz, ay = 0.0, az = ux;
        double sin_a = Math.sqrt(ax*ax + az*az);
        double cos_a = uy;
        if( sin_a < 1.0e-6 ) {
            if( cos_a > 0.0 )
                return identity; // already level
            // exactly upside down (e.g. the phone was held upside down when recording started): turn the world
            // 180 degrees about the viewing axis, which levels it and keeps the starting direction in front
            return new float[]{-1, 0, 0,  0, -1, 0,  0, 0, 1};
        }
        ax /= sin_a;
        az /= sin_a;
        // Rodrigues: R = I + sin K + (1 - cos) K^2, K = skew(axis)
        double [] k = {0, -az, ay,  az, 0, -ax,  -ay, ax, 0};
        double [] k2 = new double[9];
        for(int i=0;i<3;i++)
            for(int j=0;j<3;j++)
                for(int m=0;m<3;m++)
                    k2[i*3+j] += k[i*3+m] * k[m*3+j];
        float [] r = new float[9];
        for(int i=0;i<9;i++) {
            double id = (i % 4 == 0) ? 1.0 : 0.0;
            r[i] = (float) (id + sin_a * k[i] + (1.0 - cos_a) * k2[i]);
        }
        return r;
    }

    // ------------------------------------------------------------------------------------------
    // main entry point

    /** Analyses the photos - placement (gyro rotation + drift correction from the overlaps), exposure / contrast /
     *  colour matching and which part of the sphere they cover - and returns a Prepared stitcher: its layout() says
     *  what part of the sphere, at what size, will be produced, and render() produces it. The photos are loaded one
     *  at a time (FrameSource), so memory use stays bounded.
     *  @param max_out_w Maximum width of the whole 360 degree sphere in pixels (the actual width follows the photos' resolution).
     *  @param up Gravity-up direction in the world frame (see levelRotation()), or null.
     *  @param refine Whether to refine the gyro placement from overlaps (should be true; false is for testing).
     */
    public static Prepared prepare(FrameSource source, int max_out_w, float [] up, boolean refine) {
        final int n = source.size();
        if( n == 0 )
            throw new IllegalArgumentException("no frames");

        // 1. load the photos ONE AT A TIME: keep their world rotation and a small (1/LOW_RES) copy for the analysis
        float [] level = levelRotation(up);
        final float [][] rot = new float[n][];
        final double [] focal = new double[n];
        final double [] cos_half_diag = new double[n];
        final double [] fwd_pitch = new double[n];
        final double [] half_diag = new double[n];
        final double [][] fwd = new double[n][3];
        final SmallImage [] small = new SmallImage[n];
        int sphere_w = 0;
        for(int i=0;i<n;i++) {
            Frame fr = source.load(i);
            rot[i] = multiply(level, fr.rotation);
            focal[i] = focalLength(fr.width, fr.fov_deg);
            double hd = Math.atan(Math.sqrt((fr.width*0.5)*(fr.width*0.5) + (fr.height*0.5)*(fr.height*0.5)) / focal[i]);
            half_diag[i] = hd;
            cos_half_diag[i] = Math.cos(hd);
            // forward = R * (0,0,-1)
            fwd[i][0] = -rot[i][2];
            fwd[i][1] = -rot[i][5];
            fwd[i][2] = -rot[i][8];
            fwd_pitch[i] = Math.asin(Math.max(-1.0, Math.min(1.0, fwd[i][1])));
            small[i] = makeSmall(fr);
            if( i == 0 )
                sphere_w = recommendedWidth(fr.width, fr.fov_deg, max_out_w);
        }
        final int full_w = sphere_w;
        final int full_h = sphere_w / 2;

        // 2. analysis windows (low resolution projections of each photo)
        final int low_w = Math.max(16, full_w / LOW_RES);
        final int low_h = Math.max(8, full_h / LOW_RES);
        final LowWindow [] windows = new LowWindow[n];
        buildWindows(windows, small, rot, focal, cos_half_diag, low_w, low_h, null, null);

        // 2b. A photo can end up turned 180 degrees: the camera's orientation data is not always right (e.g. when the phone is
        // tilted a lot), and then the photo is upside down in the sphere. Each photo is therefore tested against its
        // neighbours both ways up, and turned round if that fits clearly better. (Whether a photo is upright/sideways follows
        // from its shape, so a half turn is the only mistake possible.) Done before the drift correction: a photo that is
        // upside down fails by far more than any drift.
        final float [] half_turn = {-1, 0, 0,  0, -1, 0,  0, 0, 1};
        for(int pass=0;pass<2;pass++) {
            boolean changed = false;
            for(int i=0;i<n;i++) {
                double [] current = neighbourCost(windows, i, windows[i], low_w);
                if( current[1] < MIN_OVERLAP_PIXELS )
                    continue; // too little overlap with the others to tell
                float [] turned_rot = multiply(rot[i], half_turn);
                LowWindow turned = buildWindow(small[i], turned_rot, focal[i], cos_half_diag[i], low_w, low_h, 0.0, 0.0);
                double [] other = neighbourCost(windows, i, turned, low_w);
                if( other[1] >= 0.5 * current[1] && other[0] < FLIP_COST_RATIO * current[0] ) {
                    rot[i] = turned_rot;
                    windows[i] = turned;
                    changed = true;
                }
            }
            if( !changed )
                break;
        }

        // 3. placement: measure how neighbouring photos are displaced against each other in their
        // overlaps and solve one small yaw/pitch correction per photo.
        final double [] d_theta = new double[n]; // added to the longitude used to look up photo i
        final double [] d_phi = new double[n]; // added to the latitude used to look up photo i
        if( refine ) {
            for(int pass=0;pass<REFINE_PASSES;pass++) {
                List<Pair> shift_pairs = measurePairs(windows, low_w, low_h, true);
                double [] dt = new double[n];
                double [] dp = new double[n];
                solvePlacement(shift_pairs, n, low_w, low_h, dt, dp);
                for(int i=0;i<n;i++) {
                    d_theta[i] += dt[i];
                    d_phi[i] += dp[i];
                }
                buildWindows(windows, small, rot, focal, cos_half_diag, low_w, low_h, d_theta, d_phi);
            }
        }

        // 4. exposure / contrast / colour: one scale and offset per photo and channel, from the overlaps of
        // the final placement, anchored to the first photo
        List<Pair> pairs = measurePairs(windows, low_w, low_h, false);
        final double [][] scale = new double[n][3];
        final double [][] offset = new double[n][3];
        for(int i=0;i<n;i++)
            Arrays.fill(scale[i], 1.0);
        solveColour(pairs, n, scale, offset);

        // 5. coverage: which part of the sphere do the photos cover? Only the largest clean rectangle of it is rendered
        final boolean [] covered = new boolean[low_w * low_h];
        for(LowWindow win : windows) {
            for(int wy=0;wy<win.h;wy++) {
                int ly = win.y0 + wy;
                for(int wx=0;wx<win.w;wx++)
                    if( win.valid[wy * win.w + wx] )
                        covered[ly * low_w + (win.x0 + wx) % low_w] = true;
            }
        }
        final Layout layout = layoutFromCoverage(covered, low_w, low_h, full_w, full_h);

        // 6. per-row fill colours, only used for the odd uncovered pixel left inside the rendered rectangle
        final float [][] fill = computeRowFill(windows, scale, offset, low_w, low_h, full_h);

        return new Prepared(source, layout, rot, focal, cos_half_diag, half_diag, fwd, fwd_pitch, d_theta, d_phi, scale, offset, fill);
    }

    /** What to render, given which cells of an equirectangular grid (low_w x low_h cells) are covered by photos, for a whole
     *  sphere of full_w x full_h pixels. A partial sphere is cut down to the largest rectangle that is covered everywhere
     *  (so the result is a tidy rectangle, never a ragged shape with empty corners); if that is practically the whole
     *  sphere the whole sphere is kept. The sphere is re-centred first so the covered part never wraps round the
     *  left/right edge.
     */
    static Layout layoutFromCoverage(boolean [] covered, int low_w, int low_h, int full_w, int full_h) {
        final int cell_w = Math.max(1, full_w / low_w);
        final int cell_h = Math.max(1, full_h / low_h);
        boolean [] col_has = new boolean[low_w];
        boolean any = false;
        for(int ly=0;ly<low_h;ly++)
            for(int lx=0;lx<low_w;lx++)
                if( covered[ly * low_w + lx] ) {
                    col_has[lx] = true;
                    any = true;
                }
        if( !any )
            return new Layout(full_w, full_h, 0, 0, full_w, full_h, 0.0, true);
        int [] arc = coveredArc(col_has, low_w);
        boolean full_columns = arc[1] >= low_w - 1;
        int shift = 0;
        double center_yaw = 0.0;
        if( !full_columns ) {
            int center_col = ( arc[0] + (arc[1] - 1) / 2 ) % low_w; // middle of the covered arc
            center_yaw = ((center_col + 0.5) / low_w - 0.5) * 2.0 * Math.PI;
            shift = low_w / 2 - center_col;
        }
        boolean [] inside = new boolean[low_w * low_h];
        for(int ly=0;ly<low_h;ly++)
            for(int lx=0;lx<low_w;lx++)
                if( covered[ly * low_w + lx] )
                    inside[ly * low_w + ((lx + shift) % low_w + low_w) % low_w] = true;
        // one cell in from the edge of the covered area, so the photos' own edges stay outside the rectangle
        int [] rect = largestRectangle(erode(inside, low_w, low_h), low_w, low_h);
        if( rect[2] <= 0 || rect[3] <= 0 )
            rect = largestRectangle(inside, low_w, low_h); // too little covered to erode
        if( rect[2] <= 0 || rect[3] <= 0 || ( rect[2] >= 0.9 * low_w && rect[3] >= 0.9 * low_h ) )
            return new Layout(full_w, full_h, 0, 0, full_w, full_h, 0.0, true);
        int x = rect[0] * cell_w;
        int y = rect[1] * cell_h;
        int w = Math.min(rect[2] * cell_w, full_w - x);
        int h = Math.min(rect[3] * cell_h, full_h - y);
        return new Layout(full_w, full_h, x, y, w, h, center_yaw, false);
    }

    /** A cell stays covered only if its four neighbours are covered too (vertically the grid ends are the poles, which
     *  count as covered; horizontally the grid wraps round).
     */
    private static boolean [] erode(boolean [] g, int w, int h) {
        boolean [] out = new boolean[w * h];
        for(int y=0;y<h;y++)
            for(int x=0;x<w;x++) {
                if( !g[y * w + x] )
                    continue;
                boolean up_ok = y == 0 || g[(y - 1) * w + x];
                boolean down_ok = y == h - 1 || g[(y + 1) * w + x];
                boolean left_ok = g[y * w + (x + w - 1) % w];
                boolean right_ok = g[y * w + (x + 1) % w];
                out[y * w + x] = up_ok && down_ok && left_ok && right_ok;
            }
        return out;
    }

    /** The largest rectangle made only of true cells, as {x, y, width, height} (width 0 if there is none). */
    private static int [] largestRectangle(boolean [] g, int w, int h) {
        int [] heights = new int[w];
        int [] stack = new int[w + 1];
        int best_area = 0;
        int [] best = {0, 0, 0, 0};
        for(int y=0;y<h;y++) {
            for(int x=0;x<w;x++)
                heights[x] = g[y * w + x] ? heights[x] + 1 : 0;
            int sp = 0;
            for(int x=0;x<=w;x++) {
                int current = ( x == w ) ? 0 : heights[x];
                while( sp > 0 && heights[stack[sp - 1]] >= current ) {
                    int height = heights[stack[--sp]];
                    int left = ( sp == 0 ) ? 0 : stack[sp - 1] + 1;
                    int width = x - left;
                    if( height * width > best_area ) {
                        best_area = height * width;
                        best = new int[]{left, y - height + 1, width, height};
                    }
                }
                stack[sp++] = x;
            }
        }
        return best;
    }

    /** Estimates, from the photos' placement alone (no pixels needed), which fraction of the whole sphere's width and
     *  height the rendered rectangle will have: {width fraction, height fraction}. Used to choose the working resolution
     *  before the photos are decoded: a small partial sphere can be rendered at the photos' full resolution, a complete
     *  one has to be scaled down to fit in memory.
     *  @param rotations Each photo's device -> world matrix converted to its own axes (applyRoll()).
     */
    public static double [] estimateCoverageFractions(float [][] rotations, int [] width, int [] height, float [] fov_deg, float [] up) {
        final int n = rotations.length;
        final int cw = 360, ch = 180; // one degree cells
        float [] level = levelRotation(up);
        float [][] rot = new float[n][];
        double [] focal = new double[n];
        double [] cos_half_diag = new double[n];
        double [][] fwd = new double[n][3];
        for(int i=0;i<n;i++) {
            rot[i] = multiply(level, rotations[i]);
            focal[i] = focalLength(width[i], fov_deg[i]);
            cos_half_diag[i] = Math.cos(Math.atan(Math.sqrt((width[i]*0.5)*(width[i]*0.5) + (height[i]*0.5)*(height[i]*0.5)) / focal[i]));
            fwd[i][0] = -rot[i][2];
            fwd[i][1] = -rot[i][5];
            fwd[i][2] = -rot[i][8];
        }
        boolean [] covered = new boolean[cw * ch];
        double [] uv = new double[2];
        for(int ly=0;ly<ch;ly++) {
            double phi = (0.5 - (ly + 0.5) / ch) * Math.PI;
            for(int lx=0;lx<cw;lx++) {
                double theta = ((lx + 0.5) / cw - 0.5) * 2.0 * Math.PI;
                double wx = Math.sin(theta) * Math.cos(phi);
                double wy = Math.sin(phi);
                double wz = -Math.cos(theta) * Math.cos(phi);
                for(int i=0;i<n;i++) {
                    if( wx*fwd[i][0] + wy*fwd[i][1] + wz*fwd[i][2] < cos_half_diag[i] )
                        continue;
                    if( project(rot[i], focal[i], (width[i] - 1) * 0.5, (height[i] - 1) * 0.5, wx, wy, wz, uv)
                            && uv[0] >= 0 && uv[0] <= width[i] - 1 && uv[1] >= 0 && uv[1] <= height[i] - 1 ) {
                        covered[ly * cw + lx] = true;
                        break;
                    }
                }
            }
        }
        Layout layout = layoutFromCoverage(covered, cw, ch, cw, ch);
        return new double[]{ (double) layout.w / cw, (double) layout.h / ch };
    }

    /** The covered columns as an arc: {start, width} (circular) - the complement of the largest run of columns without
     *  coverage. width == low_w if there is no gap at all.
     */
    private static int [] coveredArc(boolean [] col_has, int low_w) {
        int best_gap = 0, best_gap_end = 0;
        int run = 0;
        for(int k=0;k<2*low_w;k++) {
            int lx = k % low_w;
            if( !col_has[lx] ) {
                run++;
                if( run > best_gap && run < low_w ) {
                    best_gap = run;
                    best_gap_end = k;
                }
            }
            else
                run = 0;
        }
        if( best_gap == 0 )
            return new int[]{0, low_w};
        return new int[]{(best_gap_end + 1) % low_w, low_w - best_gap};
    }

    // ------------------------------------------------------------------------------------------
    // projection model

    /** Projects the world direction (wx,wy,wz) into the photo with rotation [r] (device -> world).
     *  Returns false if the direction is behind the camera; otherwise writes pixel coordinates to uv.
     */
    private static boolean project(float [] r, double focal, double cx, double cy, double wx, double wy, double wz, double [] uv) {
        // device = R^T * world
        double dx = r[0]*wx + r[3]*wy + r[6]*wz;
        double dy = r[1]*wx + r[4]*wy + r[7]*wz;
        double dz = r[2]*wx + r[5]*wy + r[8]*wz;
        if( dz >= -1.0e-9 )
            return false;
        double t = -dz;
        uv[0] = cx + focal * dx / t;
        uv[1] = cy - focal * dy / t;
        return true;
    }

    private static float [] multiply(float [] a, float [] b) {
        float [] c = new float[9];
        for(int i=0;i<3;i++)
            for(int j=0;j<3;j++) {
                float s = 0.0f;
                for(int k=0;k<3;k++)
                    s += a[i*3+k] * b[k*3+j];
                c[i*3+j] = s;
            }
        return c;
    }

    // ------------------------------------------------------------------------------------------
    // low resolution analysis

    /** Low-resolution projection of one photo onto the analysis canvas, cropped to the canvas area
     *  the photo actually covers (the x range may wrap around the 0/low_w seam).
     */
    private static class LowWindow {
        int x0, y0, w, h; // canvas position of the window; x wraps modulo canvas width
        byte [] rgb; // w*h*3
        boolean [] valid; // w*h
        int count; // number of valid pixels
    }

    /** Builds the analysis window of every photo, in parallel but never with more photos at once than fit in about 40 MB of
     *  temporary arrays (each one needs ~4 bytes per cell of the analysis canvas, which is big when the photos are rendered at a
     *  high resolution). d_theta / d_phi are the placement corrections, or null for none.
     */
    private static void buildWindows(LowWindow [] windows, SmallImage [] small, float [][] rot, double [] focal, double [] cos_half_diag,
                                     int low_w, int low_h, double [] d_theta, double [] d_phi) {
        final int n = windows.length;
        final int chunk = Math.max(1, Math.min(16, (int) (40.0e6 / (4.0 * low_w * low_h))));
        for(int c0=0;c0<n;c0+=chunk) {
            IntStream.range(c0, Math.min(n, c0 + chunk)).parallel().forEach(i ->
                    windows[i] = buildWindow(small[i], rot[i], focal[i], cos_half_diag[i], low_w, low_h,
                            d_theta == null ? 0.0 : d_theta[i], d_phi == null ? 0.0 : d_phi[i]));
        }
    }

    /** A photo reduced by LOW_RES (box filter, so sampling it at the analysis resolution doesn't alias), 8-bit RGB. */
    private static class SmallImage {
        int w, h; // size of the full photo
        int sw, sh; // size of the reduced copy
        byte [] data; // sw * sh * 3
    }

    private static SmallImage makeSmall(Frame fr) {
        SmallImage sm = new SmallImage();
        sm.w = fr.width;
        sm.h = fr.height;
        sm.sw = Math.max(1, fr.width / LOW_RES);
        sm.sh = Math.max(1, fr.height / LOW_RES);
        sm.data = new byte[sm.sw * sm.sh * 3];
        for(int y=0;y<sm.sh;y++)
            for(int x=0;x<sm.sw;x++) {
                int y0 = y * LOW_RES, x0 = x * LOW_RES;
                int y1 = Math.min(fr.height, y0 + LOW_RES), x1 = Math.min(fr.width, x0 + LOW_RES);
                int r = 0, g = 0, b = 0, cnt = 0;
                for(int yy=y0;yy<y1;yy++) {
                    int row = yy * fr.width;
                    for(int xx=x0;xx<x1;xx++) {
                        int o = (row + xx) * 3;
                        r += fr.rgb[o] & 0xFF;
                        g += fr.rgb[o+1] & 0xFF;
                        b += fr.rgb[o+2] & 0xFF;
                        cnt++;
                    }
                }
                int oo = (y * sm.sw + x) * 3;
                sm.data[oo] = (byte) ((r + cnt / 2) / cnt);
                sm.data[oo+1] = (byte) ((g + cnt / 2) / cnt);
                sm.data[oo+2] = (byte) ((b + cnt / 2) / cnt);
            }
        return sm;
    }

    private static LowWindow buildWindow(SmallImage sm, float [] r, double focal, double cos_half_diag, int low_w, int low_h, double d_theta, double d_phi) {
        double cx = (sm.w - 1) * 0.5;
        double cy = (sm.h - 1) * 0.5;
        double [] uv = new double[2];
        double fwx = -r[2], fwy = -r[5], fwz = -r[8];

        // first pass: which canvas pixels does this photo cover
        boolean [] covered = new boolean[low_w * low_h];
        // 8-bit colours (what the window stores anyway): a float canvas would cost ~10 MB per photo being
        // processed in parallel
        byte [] colour = new byte[low_w * low_h * 3];
        float [] sample = new float[3];
        double ct = Math.cos(d_theta), st = Math.sin(d_theta);
        for(int ly=0;ly<low_h;ly++) {
            double phi = (0.5 - (ly + 0.5) / low_h) * Math.PI + d_phi;
            double cos_phi = Math.cos(phi);
            double sin_phi = Math.sin(phi);
            for(int lx=0;lx<low_w;lx++) {
                double theta = ((lx + 0.5) / low_w - 0.5) * 2.0 * Math.PI;
                double sin_t = Math.sin(theta) * ct + Math.cos(theta) * st; // sin(theta + d_theta)
                double cos_t = Math.cos(theta) * ct - Math.sin(theta) * st; // cos(theta + d_theta)
                double wx = sin_t * cos_phi;
                double wy = sin_phi;
                double wz = -cos_t * cos_phi;
                if( wx*fwx + wy*fwy + wz*fwz < cos_half_diag )
                    continue;
                if( !project(r, focal, cx, cy, wx, wy, wz, uv) )
                    continue;
                if( uv[0] < 0 || uv[0] > sm.w - 1 || uv[1] < 0 || uv[1] > sm.h - 1 )
                    continue;
                int idx = ly * low_w + lx;
                covered[idx] = true;
                sampleSmall(sm.data, sm.sw, sm.sh, (uv[0] + 0.5) / LOW_RES - 0.5, (uv[1] + 0.5) / LOW_RES - 0.5, sample, 0);
                for(int c=0;c<3;c++)
                    colour[idx*3+c] = (byte) Math.max(0, Math.min(255, Math.round(sample[c])));
            }
        }

        // bounding box: rows, and the columns as the complement of the largest circular gap
        int min_y = Integer.MAX_VALUE, max_y = -1;
        boolean [] col_has = new boolean[low_w];
        for(int ly=0;ly<low_h;ly++)
            for(int lx=0;lx<low_w;lx++)
                if( covered[ly * low_w + lx] ) {
                    col_has[lx] = true;
                    min_y = Math.min(min_y, ly);
                    max_y = Math.max(max_y, ly);
                }
        LowWindow win = new LowWindow();
        if( max_y < 0 ) {
            win.w = 0;
            win.h = 0;
            win.rgb = new byte[0];
            win.valid = new boolean[0];
            return win;
        }
        int [] arc = coveredArc(col_has, low_w);
        win.x0 = arc[0];
        win.y0 = min_y;
        win.w = arc[1];
        win.h = max_y - min_y + 1;
        win.rgb = new byte[win.w * win.h * 3];
        win.valid = new boolean[win.w * win.h];
        for(int wy=0;wy<win.h;wy++)
            for(int wx=0;wx<win.w;wx++) {
                int lx = (win.x0 + wx) % low_w;
                int ly = win.y0 + wy;
                int idx = ly * low_w + lx;
                if( !covered[idx] )
                    continue;
                int o = wy * win.w + wx;
                win.valid[o] = true;
                win.count++;
                for(int c=0;c<3;c++)
                    win.rgb[o*3+c] = colour[idx*3+c];
            }
        return win;
    }

    /** Bilinear sample of an 8-bit RGB image at (x,y) (pixel centres at integers), clamped to the edges. */
    private static void sampleSmall(byte [] img, int w, int h, double x, double y, float [] out, int out_offset) {
        if( x < 0 ) x = 0; else if( x > w - 1 ) x = w - 1;
        if( y < 0 ) y = 0; else if( y > h - 1 ) y = h - 1;
        int x0 = (int) x, y0 = (int) y;
        int x1 = Math.min(x0 + 1, w - 1), y1 = Math.min(y0 + 1, h - 1);
        float fx = (float) (x - x0), fy = (float) (y - y0);
        for(int c=0;c<3;c++) {
            float a = img[(y0 * w + x0) * 3 + c] & 0xFF;
            float b = img[(y0 * w + x1) * 3 + c] & 0xFF;
            float cc = img[(y1 * w + x0) * 3 + c] & 0xFF;
            float d = img[(y1 * w + x1) * 3 + c] & 0xFF;
            out[out_offset + c] = (a * (1 - fx) + b * fx) * (1 - fy) + (cc * (1 - fx) + d * fx) * fy;
        }
    }

    /** How badly window [w] (photo [skip]'s placement, or an alternative to it) fits the other photos' windows: the mean absolute
     *  difference of luminance relative to each side's mean (so exposure differences don't matter), over its overlaps with
     *  them, weighted by the size of the overlap. Returns {cost, overlap pixels}.
     */
    private static double [] neighbourCost(LowWindow [] windows, int skip, LowWindow w, int low_w) {
        double total_cost = 0.0;
        double total_n = 0.0;
        if( w.w == 0 )
            return new double[]{0.0, 0.0};
        for(int j=0;j<windows.length;j++) {
            if( j == skip || windows[j].w == 0 )
                continue;
            LowWindow o = windows[j];
            double sum_a = 0.0, sum_b = 0.0;
            int count = 0;
            for(int wy=0;wy<w.h;wy++)
                for(int wx=0;wx<w.w;wx++) {
                    int a = wy * w.w + wx;
                    if( !w.valid[a] )
                        continue;
                    int b = windowIndex(o, low_w, (w.x0 + wx) % low_w, w.y0 + wy);
                    if( b < 0 )
                        continue;
                    sum_a += luminance(w, a);
                    sum_b += luminance(o, b);
                    count++;
                }
            if( count < MIN_OVERLAP_PIXELS )
                continue;
            double mean_a = sum_a / count, mean_b = sum_b / count;
            if( mean_a < 1.0 || mean_b < 1.0 )
                continue;
            double diff = 0.0;
            for(int wy=0;wy<w.h;wy++)
                for(int wx=0;wx<w.w;wx++) {
                    int a = wy * w.w + wx;
                    if( !w.valid[a] )
                        continue;
                    int b = windowIndex(o, low_w, (w.x0 + wx) % low_w, w.y0 + wy);
                    if( b < 0 )
                        continue;
                    diff += Math.abs(luminance(w, a) / mean_a - luminance(o, b) / mean_b);
                }
            total_cost += diff;
            total_n += count;
        }
        return new double[]{ total_n > 0.0 ? total_cost / total_n : 0.0, total_n };
    }

    /** Index into the window's arrays of the canvas pixel (cx, cy), or -1 if outside the window or not covered. */
    private static int windowIndex(LowWindow win, int low_w, int cx, int cy) {
        if( win.w == 0 )
            return -1;
        int dy = cy - win.y0;
        if( dy < 0 || dy >= win.h )
            return -1;
        int dx = ((cx - win.x0) % low_w + low_w) % low_w;
        if( dx >= win.w )
            return -1;
        int idx = dy * win.w + dx;
        return win.valid[idx] ? idx : -1;
    }

    private static float luminance(LowWindow win, int idx) {
        int o = idx * 3;
        return 0.299f * (win.rgb[o] & 0xFF) + 0.587f * (win.rgb[o+1] & 0xFF) + 0.114f * (win.rgb[o+2] & 0xFF);
    }

    // ------------------------------------------------------------------------------------------
    // pair measurements

    /** Overlap statistics and measured displacement between two photos. */
    private static class Pair {
        int i, j;
        int n; // overlap pixels (analysis canvas)
        double [] mean_i = new double[3]; // mean colour of photo i over the overlap
        double [] mean_j = new double[3];
        double [] std_i = new double[3]; // standard deviation of photo i's colour over the overlap (contrast)
        double [] std_j = new double[3];
        boolean has_shift;
        double dx, dy; // P_j(x) = P_i(x - d), in analysis pixels
    }

    private static List<Pair> measurePairs(LowWindow [] windows, int low_w, int low_h, boolean measure_shifts) {
        final int n = windows.length;
        List<int []> candidates = new ArrayList<>();
        for(int i=0;i<n;i++)
            for(int j=i+1;j<n;j++)
                if( windows[i].w > 0 && windows[j].w > 0 )
                    candidates.add(new int[]{i, j});
        final Pair [] results = new Pair[candidates.size()];
        IntStream.range(0, candidates.size()).parallel().forEach(k -> {
            int i = candidates.get(k)[0];
            int j = candidates.get(k)[1];
            results[k] = measurePair(windows[i], windows[j], i, j, low_w, measure_shifts);
        });
        List<Pair> out = new ArrayList<>();
        for(Pair p : results)
            if( p != null )
                out.add(p);
        return out;
    }

    private static Pair measurePair(LowWindow wi, LowWindow wj, int i, int j, int low_w, boolean measure_shift) {
        // overlap statistics (iterate over j's window, look up i)
        double [] sum_i = new double[3];
        double [] sum_j = new double[3];
        double [] sq_i = new double[3];
        double [] sq_j = new double[3];
        int count = 0;
        for(int wy=0;wy<wj.h;wy++)
            for(int wx=0;wx<wj.w;wx++) {
                int oj = wy * wj.w + wx;
                if( !wj.valid[oj] )
                    continue;
                int cx = (wj.x0 + wx) % low_w;
                int cy = wj.y0 + wy;
                int oi = windowIndex(wi, low_w, cx, cy);
                if( oi < 0 )
                    continue;
                count++;
                for(int c=0;c<3;c++) {
                    int vi = wi.rgb[oi*3+c] & 0xFF;
                    int vj = wj.rgb[oj*3+c] & 0xFF;
                    sum_i[c] += vi;
                    sum_j[c] += vj;
                    sq_i[c] += (double) vi * vi;
                    sq_j[c] += (double) vj * vj;
                }
            }
        if( count < MIN_OVERLAP_PIXELS )
            return null;
        Pair p = new Pair();
        p.i = i;
        p.j = j;
        p.n = count;
        for(int c=0;c<3;c++) {
            p.mean_i[c] = sum_i[c] / count;
            p.mean_j[c] = sum_j[c] / count;
            p.std_i[c] = Math.sqrt(Math.max(0.0, sq_i[c] / count - p.mean_i[c] * p.mean_i[c]));
            p.std_j[c] = Math.sqrt(Math.max(0.0, sq_j[c] / count - p.mean_j[c] * p.mean_j[c]));
        }
        if( measure_shift )
            measureShift(p, wi, wj, low_w, count);
        return p;
    }

    /** Finds d minimising the difference between P_j(x) and P_i(x - d) over the overlap. */
    private static void measureShift(Pair p, LowWindow wi, LowWindow wj, int low_w, int zero_shift_count) {
        double lum_i = 0.299 * p.mean_i[0] + 0.587 * p.mean_i[1] + 0.114 * p.mean_i[2];
        double lum_j = 0.299 * p.mean_j[0] + 0.587 * p.mean_j[1] + 0.114 * p.mean_j[2];
        if( lum_j < 1.0 || lum_i < 1.0 )
            return;
        final float ratio = (float) (lum_i / lum_j); // brings j to i's exposure

        // coarse search on a grid, using every COARSE_STEP-th pixel of j
        int grid = 2 * COARSE_RANGE + 1;
        double [] costs = new double[grid * grid];
        double best_cost = Double.MAX_VALUE;
        int best_gx = 0, best_gy = 0;
        int n_costs = 0;
        double [] valid_costs = new double[grid * grid];
        for(int gy=-COARSE_RANGE;gy<=COARSE_RANGE;gy++)
            for(int gx=-COARSE_RANGE;gx<=COARSE_RANGE;gx++) {
                double cost = shiftCost(wi, wj, low_w, gx * COARSE_STEP, gy * COARSE_STEP, ratio, COARSE_STEP, zero_shift_count);
                costs[(gy + COARSE_RANGE) * grid + (gx + COARSE_RANGE)] = cost;
                if( cost < Double.MAX_VALUE ) {
                    valid_costs[n_costs++] = cost;
                    if( cost < best_cost ) {
                        best_cost = cost;
                        best_gx = gx;
                        best_gy = gy;
                    }
                }
            }
        if( n_costs < grid * grid / 4 )
            return;
        // the coarse best must not be at the edge of the search range
        if( Math.abs(best_gx) == COARSE_RANGE || Math.abs(best_gy) == COARSE_RANGE )
            return;
        // and must clearly stand out from the typical cost (rejects textureless overlaps)
        double [] sorted = Arrays.copyOf(valid_costs, n_costs);
        Arrays.sort(sorted);
        double median = sorted[n_costs / 2];
        if( best_cost > MAX_COST_RATIO * median )
            return;

        // fine search, every pixel
        int cx0 = best_gx * COARSE_STEP;
        int cy0 = best_gy * COARSE_STEP;
        double fine_best = Double.MAX_VALUE;
        int fine_grid = 2 * FINE_RANGE + 1;
        double [] fine_costs = new double[fine_grid * fine_grid];
        int fbx = 0, fby = 0; // offsets from (cx0, cy0), in [-FINE_RANGE, FINE_RANGE]
        for(int dy=-FINE_RANGE;dy<=FINE_RANGE;dy++)
            for(int dx=-FINE_RANGE;dx<=FINE_RANGE;dx++) {
                double cost = shiftCost(wi, wj, low_w, cx0 + dx, cy0 + dy, ratio, 1, zero_shift_count);
                fine_costs[(dy + FINE_RANGE) * fine_grid + (dx + FINE_RANGE)] = cost;
                if( cost < fine_best ) {
                    fine_best = cost;
                    fbx = dx;
                    fby = dy;
                }
            }
        if( fine_best == Double.MAX_VALUE )
            return;
        // sub-pixel: fit a parabola through the best cost and its two neighbours, per axis
        double sub_x = 0.0, sub_y = 0.0;
        if( Math.abs(fbx) < FINE_RANGE ) {
            sub_x = parabolaOffset(fine_costs[(fby + FINE_RANGE) * fine_grid + (fbx - 1 + FINE_RANGE)], fine_best,
                    fine_costs[(fby + FINE_RANGE) * fine_grid + (fbx + 1 + FINE_RANGE)]);
        }
        if( Math.abs(fby) < FINE_RANGE ) {
            sub_y = parabolaOffset(fine_costs[(fby - 1 + FINE_RANGE) * fine_grid + (fbx + FINE_RANGE)], fine_best,
                    fine_costs[(fby + 1 + FINE_RANGE) * fine_grid + (fbx + FINE_RANGE)]);
        }
        p.has_shift = true;
        p.dx = cx0 + fbx + sub_x;
        p.dy = cy0 + fby + sub_y;
    }

    /** Offset (in [-0.5, 0.5]) of the minimum of the parabola through (-1, before), (0, centre), (1, after). */
    private static double parabolaOffset(double before, double centre, double after) {
        if( before == Double.MAX_VALUE || after == Double.MAX_VALUE )
            return 0.0;
        double denom = before - 2.0 * centre + after;
        if( denom <= 1.0e-9 )
            return 0.0;
        double offset = 0.5 * (before - after) / denom;
        return Math.max(-0.5, Math.min(0.5, offset));
    }

    /** Mean absolute luminance difference between P_j(x) * ratio and P_i(x - d), or MAX_VALUE if too few pixels overlap. */
    private static double shiftCost(LowWindow wi, LowWindow wj, int low_w, int sx, int sy, float ratio, int stride, int zero_shift_count) {
        double sum = 0.0;
        int count = 0;
        for(int wy=0;wy<wj.h;wy+=stride)
            for(int wx=0;wx<wj.w;wx+=stride) {
                int oj = wy * wj.w + wx;
                if( !wj.valid[oj] )
                    continue;
                int cx = (wj.x0 + wx) % low_w;
                int cy = wj.y0 + wy;
                int oi = windowIndex(wi, low_w, cx - sx, cy - sy);
                if( oi < 0 )
                    continue;
                sum += Math.abs(luminance(wj, oj) * ratio - luminance(wi, oi));
                count++;
            }
        int needed = Math.max(40, (int) (0.5 * zero_shift_count / (stride * stride)));
        if( count < needed )
            return Double.MAX_VALUE;
        return sum / count;
    }

    // ------------------------------------------------------------------------------------------
    // global solves

    /** Solves one (d_theta, d_phi) per photo from the pair displacements.
     *  P_j(x) = P_i(x - d_ij) means photo j's content appears displaced by e_j and i's by e_i with
     *  e_j - e_i = d_ij; the correction looks the photo up at x + e, i.e. angle offsets of +e.
     */
    private static void solvePlacement(List<Pair> pairs, int n, int low_w, int low_h, double [] d_theta, double [] d_phi) {
        double [][] ax = new double[n][n];
        double [][] ay = new double[n][n];
        double [] bx = new double[n];
        double [] by = new double[n];
        int used = 0;
        double total_w = 0.0;
        for(Pair p : pairs) {
            if( !p.has_shift )
                continue;
            used++;
            double w = p.n;
            total_w += w;
            for(double [][] a : new double [][][]{ax, ay}) {
                a[p.i][p.i] += w;
                a[p.j][p.j] += w;
                a[p.i][p.j] -= w;
                a[p.j][p.i] -= w;
            }
            // e_j - e_i = d
            bx[p.j] += w * p.dx;
            bx[p.i] -= w * p.dx;
            by[p.j] += w * p.dy;
            by[p.i] -= w * p.dy;
        }
        if( used == 0 )
            return;
        double avg_w = total_w / used;
        // Only DIFFERENCES between photos are measured, so the overall rotation is free: anchor
        // photo 0 (the starting direction stays where the user started, at the centre of the
        // image). A tiny prior on every photo keeps the system solvable if some photos aren't
        // connected to the rest. Pitch and roll are held by the accelerometer, so the vertical
        // correction also gets a moderate prior pulling it towards zero.
        for(int i=0;i<n;i++) {
            ax[i][i] += 1.0e-4 * avg_w;
            ay[i][i] += 1.0e-4 * avg_w + 1.0 * avg_w;
        }
        ax[0][0] += 1000.0 * avg_w;
        ay[0][0] += 1000.0 * avg_w;
        double [] ex = solve(ax, bx);
        double [] ey = solve(ay, by);
        if( ex == null || ey == null )
            return;
        double max_shift = LOW_RES * 0.5 * (COARSE_RANGE * COARSE_STEP + FINE_RANGE); // sanity limit in output px... keep generous
        for(int i=0;i<n;i++) {
            double ex_out = ex[i] * LOW_RES;
            double ey_out = ey[i] * LOW_RES;
            double w_out = (double) low_w * LOW_RES;
            double h_out = (double) low_h * LOW_RES;
            ex_out = Math.max(-max_shift * 2, Math.min(max_shift * 2, ex_out));
            ey_out = Math.max(-max_shift * 2, Math.min(max_shift * 2, ey_out));
            d_theta[i] = ex_out * (2.0 * Math.PI / w_out);
            d_phi[i] = - ey_out * (Math.PI / h_out); // canvas y grows downwards, latitude upwards
        }
    }

    /** Solves, per colour channel, a scale a_i and an offset b_i for every photo (corrected = a_i * pixel + b_i) so
     *  that neighbouring photos agree in their overlaps in mean (exposure and colour) and in standard deviation
     *  (contrast). Photo 0 is the anchor (a = 1, b = 0): the rest of the sphere is matched to the look of the FIRST
     *  photo, which is how Google's Photo Sphere behaves too. Overlaps with too little texture say nothing reliable
     *  about contrast, so they only constrain the offsets.
     */
    private static void solveColour(List<Pair> pairs, int n, double [][] scale, double [][] offset) {
        final double min_std = 4.0; // 8-bit levels
        for(int c=0;c<3;c++) {
            // 1. contrast: a_i * std_i = a_j * std_j  <=>  ln a_i - ln a_j = ln(std_j / std_i)
            double [][] a = new double[n][n];
            double [] b = new double[n];
            double total_w = 0.0;
            int count = 0;
            for(Pair p : pairs) {
                double si = p.std_i[c], sj = p.std_j[c];
                if( si < min_std || sj < min_std )
                    continue;
                double w = p.n;
                double d = Math.log(sj / si);
                a[p.i][p.i] += w;
                a[p.j][p.j] += w;
                a[p.i][p.j] -= w;
                a[p.j][p.i] -= w;
                b[p.i] += w * d;
                b[p.j] -= w * d;
                total_w += w;
                count++;
            }
            double avg_w = count > 0 ? total_w / count : 1.0;
            for(int i=0;i<n;i++)
                a[i][i] += 0.02 * avg_w; // weak pull towards "no change" for photos with no reliable constraint
            a[0][0] += 1000.0 * avg_w; // anchor
            double [] x = solve(a, b);
            for(int i=0;i<n;i++)
                scale[i][c] = ( x == null ) ? 1.0 : Math.max(0.7, Math.min(1.4, Math.exp(x[i])));

            // 2. exposure and colour: a_i * mean_i + b_i = a_j * mean_j + b_j  <=>  b_i - b_j = a_j * mean_j - a_i * mean_i
            double [][] ao = new double[n][n];
            double [] bo = new double[n];
            double total_wo = 0.0;
            for(Pair p : pairs) {
                double w = p.n;
                double d = scale[p.j][c] * p.mean_j[c] - scale[p.i][c] * p.mean_i[c];
                ao[p.i][p.i] += w;
                ao[p.j][p.j] += w;
                ao[p.i][p.j] -= w;
                ao[p.j][p.i] -= w;
                bo[p.i] += w * d;
                bo[p.j] -= w * d;
                total_wo += w;
            }
            double avg_wo = pairs.isEmpty() ? 1.0 : total_wo / pairs.size();
            for(int i=0;i<n;i++)
                ao[i][i] += 0.02 * avg_wo;
            ao[0][0] += 1000.0 * avg_wo;
            double [] y = solve(ao, bo);
            for(int i=0;i<n;i++)
                offset[i][c] = ( y == null ) ? 0.0 : Math.max(-60.0, Math.min(60.0, y[i]));
        }
    }

    /** Solves A x = b by Gaussian elimination with partial pivoting; null if singular. */
    private static double [] solve(double [][] a, double [] b) {
        int n = b.length;
        double [][] m = new double[n][n + 1];
        for(int i=0;i<n;i++) {
            System.arraycopy(a[i], 0, m[i], 0, n);
            m[i][n] = b[i];
        }
        for(int col=0;col<n;col++) {
            int pivot = col;
            for(int r=col+1;r<n;r++)
                if( Math.abs(m[r][col]) > Math.abs(m[pivot][col]) )
                    pivot = r;
            if( Math.abs(m[pivot][col]) < 1.0e-12 )
                return null;
            double [] tmp = m[col]; m[col] = m[pivot]; m[pivot] = tmp;
            for(int r=col+1;r<n;r++) {
                double f = m[r][col] / m[col][col];
                if( f == 0.0 )
                    continue;
                for(int k=col;k<=n;k++)
                    m[r][k] -= f * m[col][k];
            }
        }
        double [] x = new double[n];
        for(int i=n-1;i>=0;i--) {
            double s = m[i][n];
            for(int k=i+1;k<n;k++)
                s -= m[i][k] * x[k];
            x[i] = s / m[i][i];
        }
        return x;
    }

    // ------------------------------------------------------------------------------------------
    // fill colours for areas no photo covers

    /** Per output row: the mean colour of what is covered in that row (nearest covered row if none),
     *  used to fill the parts of the sphere the user didn't capture (typically sky above / ground below).
     */
    private static float [][] computeRowFill(LowWindow [] windows, double [][] scale, double [][] offset, int low_w, int low_h, int out_h) {
        double [][] sum = new double[low_h][3];
        int [] cnt = new int[low_h];
        for(int i=0;i<windows.length;i++) {
            LowWindow win = windows[i];
            for(int wy=0;wy<win.h;wy++) {
                int ly = win.y0 + wy;
                for(int wx=0;wx<win.w;wx++) {
                    int o = wy * win.w + wx;
                    if( !win.valid[o] )
                        continue;
                    for(int c=0;c<3;c++)
                        sum[ly][c] += (win.rgb[o*3+c] & 0xFF) * scale[i][c] + offset[i][c];
                    cnt[ly]++;
                }
            }
        }
        float [][] row_colour = new float[low_h][3];
        boolean [] has = new boolean[low_h];
        for(int y=0;y<low_h;y++)
            if( cnt[y] > 0 ) {
                has[y] = true;
                for(int c=0;c<3;c++)
                    row_colour[y][c] = (float) (sum[y][c] / cnt[y]);
            }
        // nearest covered row for the others
        for(int y=0;y<low_h;y++) {
            if( has[y] )
                continue;
            int best = -1;
            for(int d=1;d<low_h && best < 0;d++) {
                if( y - d >= 0 && has[y - d] )
                    best = y - d;
                else if( y + d < low_h && has[y + d] )
                    best = y + d;
            }
            if( best >= 0 )
                row_colour[y] = row_colour[best].clone();
            else
                row_colour[y] = new float[]{ 128, 128, 128 };
        }
        float [][] out = new float[out_h][];
        for(int y=0;y<out_h;y++)
            out[y] = row_colour[Math.min(low_h - 1, y * low_h / out_h)];
        return out;
    }

    // ------------------------------------------------------------------------------------------
    // final rendering

    /** The result of prepare(): knows where every photo goes and how to match them, and renders the part of the sphere
     *  that was photographed.
     */
    public static class Prepared {
        private final FrameSource source;
        private final Layout layout;
        private final int n;
        private double blend; // width (in photo pixels) of the blend between neighbouring photos; set when the first photo is loaded
        private final float [][] rot;
        private final double [] focal, cos_half_diag, half_diag, fwd_pitch, d_theta, d_phi;
        private final double [][] fwd, scale, offset;
        private final float [][] fill; // per row of the whole sphere

        Prepared(FrameSource source, Layout layout, float [][] rot, double [] focal, double [] cos_half_diag, double [] half_diag, double [][] fwd,
                 double [] fwd_pitch, double [] d_theta, double [] d_phi, double [][] scale, double [][] offset, float [][] fill) {
            this.source = source;
            this.layout = layout;
            this.n = source.size();
            this.rot = rot;
            this.focal = focal;
            this.cos_half_diag = cos_half_diag;
            this.half_diag = half_diag;
            this.fwd = fwd;
            this.fwd_pitch = fwd_pitch;
            this.d_theta = d_theta;
            this.d_phi = d_phi;
            this.scale = scale;
            this.offset = offset;
            this.fill = fill;
        }

        public Layout layout() {
            return layout;
        }

        /** Renders the photographed part (layout().w x layout().h pixels) into [sink], top to bottom. Photos are loaded
         *  on demand and dropped as soon as the bands being rendered no longer reach them.
         */
        public void render(Sink sink) {
            final int w = layout.w;
            final int [] band = new int[w * BAND_ROWS];
            // longitude of each output column: the whole sphere's column, plus the yaw at its middle
            final double [] sin_theta = new double[w];
            final double [] cos_theta = new double[w];
            for(int k=0;k<w;k++) {
                double theta = ((layout.x + k + 0.5) / layout.full_w - 0.5) * 2.0 * Math.PI + layout.center_yaw;
                sin_theta[k] = Math.sin(theta);
                cos_theta[k] = Math.cos(theta);
            }
            final Frame [] loaded = new Frame[n];
            for(int r0=0;r0<layout.h;r0+=BAND_ROWS) {
                final int rows = Math.min(BAND_ROWS, layout.h - r0);
                final boolean [] need = neededFrames(layout.y + r0, rows);
                final boolean [] need_next = ( r0 + rows < layout.h ) ? neededFrames(layout.y + r0 + rows, Math.min(BAND_ROWS, layout.h - r0 - rows)) : new boolean[n];
                for(int i=0;i<n;i++) {
                    if( need[i] && loaded[i] == null ) {
                        loaded[i] = source.load(i);
                        if( blend <= 0.0 )
                            blend = BLEND_FRACTION * Math.min(loaded[i].width, loaded[i].height);
                    }
                    else if( !need[i] && !need_next[i] )
                        loaded[i] = null; // not needed now or in the next band: let it go
                }
                final int fr0 = r0;
                IntStream.range(0, rows).parallel().forEach(r -> renderRow(layout.y + fr0 + r, loaded, sin_theta, cos_theta, band, r * w));
                sink.writeRows(r0, rows, band);
            }
        }

        /** Which photos can reach the rows y .. y + rows - 1 of the whole sphere. */
        private boolean [] neededFrames(int y, int rows) {
            double phi_top = (0.5 - (y + 0.5) / layout.full_h) * Math.PI;
            double phi_bottom = (0.5 - (y + rows - 0.5) / layout.full_h) * Math.PI;
            boolean [] need = new boolean[n];
            for(int i=0;i<n;i++) {
                double lat_lo = fwd_pitch[i] - half_diag[i] - 0.02;
                double lat_hi = fwd_pitch[i] + half_diag[i] + 0.02;
                need[i] = phi_top + d_phi[i] >= lat_lo - 0.001 && phi_bottom + d_phi[i] <= lat_hi + 0.001;
            }
            return need;
        }

        private void renderRow(int y, Frame [] loaded, double [] sin_theta, double [] cos_theta, int [] dest, int dest_offset) {
            double phi = (0.5 - (y + 0.5) / layout.full_h) * Math.PI;

            // frames that can possibly reach this latitude, and for each the per-row trig of the shifted latitude
            int [] cand = new int[n];
            int n_cand = 0;
            for(int i=0;i<n;i++) {
                double lat_lo = fwd_pitch[i] - half_diag[i] - 0.02;
                double lat_hi = fwd_pitch[i] + half_diag[i] + 0.02;
                double p = phi + d_phi[i];
                if( p >= lat_lo && p <= lat_hi && loaded[i] != null )
                    cand[n_cand++] = i;
            }
            double [] cos_p = new double[n_cand];
            double [] sin_p = new double[n_cand];
            double [] cd = new double[n_cand];
            double [] sd = new double[n_cand];
            for(int k=0;k<n_cand;k++) {
                int i = cand[k];
                double p = phi + d_phi[i];
                cos_p[k] = Math.cos(p);
                sin_p[k] = Math.sin(p);
                cd[k] = Math.cos(d_theta[i]);
                sd[k] = Math.sin(d_theta[i]);
            }

            final double blend_width = Math.max(1.0, blend);
            double [] cu = new double[n_cand];
            double [] cv = new double[n_cand];
            double [] ce = new double[n_cand];
            boolean [] sees = new boolean[n_cand];
            double [] uv = new double[2];
            float [] fill_colour = fill[y];
            for(int k=0;k<layout.w;k++) {
                // pass 1: where does each photo see this pixel, and how far from its own edge
                double best_edge = -1.0;
                for(int c=0;c<n_cand;c++) {
                    sees[c] = false;
                    int i = cand[c];
                    Frame fr = loaded[i];
                    // sin/cos of (theta + d_theta)
                    double st = sin_theta[k] * cd[c] + cos_theta[k] * sd[c];
                    double ct = cos_theta[k] * cd[c] - sin_theta[k] * sd[c];
                    double wx = st * cos_p[c];
                    double wy = sin_p[c];
                    double wz = -ct * cos_p[c];
                    if( wx*fwd[i][0] + wy*fwd[i][1] + wz*fwd[i][2] < cos_half_diag[i] )
                        continue;
                    if( !project(rot[i], focal[i], (fr.width - 1) * 0.5, (fr.height - 1) * 0.5, wx, wy, wz, uv) )
                        continue;
                    double u = uv[0], v = uv[1];
                    if( u < 0 || u > fr.width - 1 || v < 0 || v > fr.height - 1 )
                        continue;
                    double edge = Math.min(Math.min(u, fr.width - 1 - u), Math.min(v, fr.height - 1 - v));
                    sees[c] = true;
                    cu[c] = u;
                    cv[c] = v;
                    ce[c] = edge;
                    if( edge > best_edge )
                        best_edge = edge;
                }
                int argb;
                if( best_edge < 0.0 ) {
                    // no photo sees this pixel (only an odd pixel left inside the rendered rectangle): the row's colour
                    argb = 0xFF000000 | (clamp255(fill_colour[0]) << 16) | (clamp255(fill_colour[1]) << 8) | clamp255(fill_colour[2]);
                }
                else {
                    // pass 2: the photo that sees the pixel furthest from its edge supplies it; the others only blend in close
                    // to where the choice switches, so overlaps are not averaged (see BLEND_FRACTION)
                    double acc_r = 0, acc_g = 0, acc_b = 0, acc_w = 0;
                    for(int c=0;c<n_cand;c++) {
                        if( !sees[c] || ce[c] < best_edge - blend_width )
                            continue;
                        int i = cand[c];
                        Frame fr = loaded[i];
                        double wgt = 1.0 - (best_edge - ce[c]) / blend_width;
                        wgt = wgt * wgt + 1.0e-4;
                        double u = cu[c], v = cv[c];
                        int x0 = (int) u, y0 = (int) v;
                        int x1 = Math.min(x0 + 1, fr.width - 1), y1 = Math.min(y0 + 1, fr.height - 1);
                        double fx = u - x0, fy = v - y0;
                        int o00 = (y0 * fr.width + x0) * 3, o10 = (y0 * fr.width + x1) * 3;
                        int o01 = (y1 * fr.width + x0) * 3, o11 = (y1 * fr.width + x1) * 3;
                        double w00 = (1 - fx) * (1 - fy), w10 = fx * (1 - fy), w01 = (1 - fx) * fy, w11 = fx * fy;
                        double r = (fr.rgb[o00] & 0xFF) * w00 + (fr.rgb[o10] & 0xFF) * w10 + (fr.rgb[o01] & 0xFF) * w01 + (fr.rgb[o11] & 0xFF) * w11;
                        double g = (fr.rgb[o00+1] & 0xFF) * w00 + (fr.rgb[o10+1] & 0xFF) * w10 + (fr.rgb[o01+1] & 0xFF) * w01 + (fr.rgb[o11+1] & 0xFF) * w11;
                        double b = (fr.rgb[o00+2] & 0xFF) * w00 + (fr.rgb[o10+2] & 0xFF) * w10 + (fr.rgb[o01+2] & 0xFF) * w01 + (fr.rgb[o11+2] & 0xFF) * w11;
                        acc_r += (r * scale[i][0] + offset[i][0]) * wgt;
                        acc_g += (g * scale[i][1] + offset[i][1]) * wgt;
                        acc_b += (b * scale[i][2] + offset[i][2]) * wgt;
                        acc_w += wgt;
                    }
                    argb = 0xFF000000 | (clamp255(acc_r / acc_w) << 16) | (clamp255(acc_g / acc_w) << 8) | clamp255(acc_b / acc_w);
                }
                dest[dest_offset + k] = argb;
            }
        }

        private static int clamp255(double v) {
            int i = (int) Math.round(v);
            return i < 0 ? 0 : Math.min(i, 255);
        }
    }
}
