package com.vuya;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Where each video was stopped, kept across sessions, so it can be resumed. Positions near the
 * start or end are not kept: those videos count as not started or finished.
 */
final class Positions {
    private static final double MIN_SECONDS = 10;
    private static final double END_MARGIN_SECONDS = 30;

    private final SharedPreferences preferences;

    Positions(Context context) {
        preferences = context.getSharedPreferences("positions", Context.MODE_PRIVATE);
    }

    /** Saved position in seconds, or -1. */
    double get(String videoKey) {
        return videoKey == null ? -1 : preferences.getFloat(videoKey, -1);
    }

    /** How much of the video was watched (0..1), or -1 if there is no saved position. */
    float progress(String videoKey) {
        if (videoKey == null) return -1;
        final float position = preferences.getFloat(videoKey, -1);
        final float duration = preferences.getFloat(videoKey + "#duration", -1);
        return position > 0 && duration > 0 ? Math.min(1, position / duration) : -1;
    }

    void save(String videoKey, double position, double duration) {
        if (videoKey == null) return;
        final boolean finished = duration > 0 && position > duration - END_MARGIN_SECONDS;
        if (position < MIN_SECONDS || finished) {
            preferences.edit().remove(videoKey).remove(videoKey + "#duration").apply();
        } else {
            preferences.edit().putFloat(videoKey, (float) position).putFloat(videoKey + "#duration", (float) duration).apply();
        }
    }
}
