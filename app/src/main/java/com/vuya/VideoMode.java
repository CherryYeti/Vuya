package com.vuya;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Video layout encoding shared with native code: projection * 3 + stereo. */
final class VideoMode {
    static final int FLAT = 0, P180 = 1, P360 = 2, FISHEYE = 3;
    static final int MONO = 0, SBS = 1, TB = 2;

    private static final String[] PROJECTION_NAMES = {"Flat", "180°", "360°", "Fisheye"};
    private static final String[] STEREO_NAMES = {"2D", "3D SBS", "3D TB"};

    private static final Pattern P360_PATTERN = Pattern.compile("(^|[^0-9])360(?![0-9p])");
    private static final Pattern P180_PATTERN = Pattern.compile("(^|[^0-9])180(?![0-9p])");
    private static final Set<String> SBS_TOKENS = new HashSet<>(Arrays.asList(
            "sbs", "lr", "rl", "3dh", "hsbs", "fsbs", "halfsbs", "fullsbs", "sidebyside", "leftright"));
    private static final Set<String> TB_TOKENS = new HashSet<>(Arrays.asList(
            "tb", "ou", "3dv", "htb", "ftb", "hou", "fou", "overunder", "topbottom", "topandbottom"));

    private VideoMode() {}

    static int make(int projection, int stereo) { return projection * 3 + stereo; }
    static int projection(int mode) { return mode / 3; }
    static int stereo(int mode) { return mode % 3; }
    static String projectionName(int mode) { return PROJECTION_NAMES[projection(mode)]; }
    static String stereoName(int mode) { return STEREO_NAMES[stereo(mode)]; }

    /**
     * Guesses the layout from common file naming conventions (e.g. "clip_180_LR.mp4",
     * "movie.3D.HSBS.mkv"), or returns -1 when the name gives no hint.
     */
    static int guess(String name) {
        final String lower = name.toLowerCase(Locale.ROOT);
        int projection = FLAT;
        if (lower.contains("fisheye")) projection = FISHEYE;
        else if (P360_PATTERN.matcher(lower).find()) projection = P360;
        else if (P180_PATTERN.matcher(lower).find()) projection = P180;

        int stereo = MONO;
        boolean explicitMono = false;
        for (String token : lower.split("[^a-z0-9]+")) {
            if (SBS_TOKENS.contains(token)) stereo = SBS;
            else if (TB_TOKENS.contains(token)) stereo = TB;
            else if (token.equals("mono") || token.equals("2d")) explicitMono = true;
        }
        if (projection == FLAT && stereo == MONO && !explicitMono) return -1;
        // 180° and fisheye content is nearly always side-by-side stereo.
        if ((projection == P180 || projection == FISHEYE) && stereo == MONO && !explicitMono) stereo = SBS;
        return make(projection, stereo);
    }
}
