package com.vuya;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** Recently played videos, most recent first, kept across sessions. Menu thread only. */
final class History {
    private static final String TAG = "Vuya.History";
    private static final int MAX_ENTRIES = 50;

    private final SharedPreferences preferences;
    private final File smbConfig;

    History(Context context, File smbConfig) {
        preferences = context.getSharedPreferences("history", Context.MODE_PRIVATE);
        this.smbConfig = smbConfig;
    }

    /** Moves (or adds) a video to the top. Videos without a locator cannot be found again and are skipped. */
    void add(Entry entry) {
        if (entry.locator == null) return;
        try {
            final JSONArray old = records();
            final JSONArray updated = new JSONArray();
            final JSONObject record = new JSONObject()
                    .put("locator", entry.locator)
                    .put("title", entry.title)
                    .put("size", entry.size)
                    .put("modified", entry.date)
                    .put("duration", entry.duration)
                    .put("watched", System.currentTimeMillis());
            updated.put(record);
            for (int i = 0; i < old.length() && updated.length() < MAX_ENTRIES; i++) {
                if (!old.getJSONObject(i).getString("locator").equals(entry.locator)) updated.put(old.getJSONObject(i));
            }
            preferences.edit().putString("videos", updated.toString()).apply();
        } catch (Exception e) {
            Log.e(TAG, "Saving history failed", e);
        }
    }

    /** History as playable entries; each entry's date is when it was last watched. */
    List<Entry> entries() throws Exception {
        final List<Entry> entries = new ArrayList<>();
        final JSONArray records = records();
        for (int i = 0; i < records.length(); i++) {
            final JSONObject record = records.getJSONObject(i);
            final String locator = record.getString("locator");
            final String title = record.getString("title");
            final long size = record.optLong("size", -1);
            final Entry entry;
            if (locator.startsWith(Dlna.LOCATOR_PREFIX)) {
                entry = Dlna.video(title, locator.substring(Dlna.LOCATOR_PREFIX.length()), null, new ArrayList<>());
            } else if (locator.startsWith(Smb.LOCATOR_PREFIX)) {
                entry = Smb.fromHistory(smbConfig, locator.substring(Smb.LOCATOR_PREFIX.length()), title, size,
                        record.optLong("modified", -1));
            } else if (locator.startsWith(Nfs.LOCATOR_PREFIX)) {
                entry = Nfs.fromHistory(locator.substring(Nfs.LOCATOR_PREFIX.length()), title, size,
                        record.optLong("modified", -1));
            } else if (locator.startsWith(LocalFiles.LOCATOR_PREFIX)) {
                entry = LocalFiles.video(new File(locator.substring(LocalFiles.LOCATOR_PREFIX.length())), title);
            } else {
                continue;
            }
            entries.add(entry.withMetadata(size, record.optLong("watched", -1), record.optDouble("duration", -1), null));
        }
        return entries;
    }

    private JSONArray records() throws Exception {
        return new JSONArray(preferences.getString("videos", "[]"));
    }
}
