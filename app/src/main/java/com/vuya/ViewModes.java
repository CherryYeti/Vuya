package com.vuya;

import android.content.Context;
import android.content.SharedPreferences;

/** Layouts the user chose for individual videos, kept across sessions. */
final class ViewModes {
    private final SharedPreferences preferences;

    ViewModes(Context context) {
        preferences = context.getSharedPreferences("view_modes", Context.MODE_PRIVATE);
    }

    /** The saved layout for a video, or -1. */
    int get(String videoKey) {
        return videoKey == null ? -1 : preferences.getInt(videoKey, -1);
    }

    /** Saves a choice; choosing the automatic layout again forgets the override. */
    void set(String videoKey, int mode, int autoMode) {
        if (videoKey == null) return;
        if (mode == autoMode) preferences.edit().remove(videoKey).apply();
        else preferences.edit().putInt(videoKey, mode).apply();
    }
}
