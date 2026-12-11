package com.vuya;

import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/** KDE Breeze icons rasterized into assets/icons by scripts/build-icons.sh. Menu thread only. */
final class Icons {
    private final AssetManager assets;
    private final Map<String, Bitmap> cache = new HashMap<>();

    Icons(AssetManager assets) {
        this.assets = assets;
    }

    /** The icon, or null if it is missing (logged once). */
    Bitmap get(String name) {
        if (cache.containsKey(name)) return cache.get(name);
        Bitmap bitmap = null;
        try (InputStream in = assets.open("icons/" + name + ".png")) {
            bitmap = BitmapFactory.decodeStream(in);
        } catch (Exception e) {
            Log.e("Vuya.Icons", "Missing icon " + name, e);
        }
        cache.put(name, bitmap);
        return bitmap;
    }
}
