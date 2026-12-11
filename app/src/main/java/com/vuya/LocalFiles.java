package com.vuya;

import android.content.Context;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Videos on the phone's own storage and on SD cards, read straight from the file system. */
final class LocalFiles {
    private static final String TAG = "Vuya.Local";
    static final String LOCATOR_PREFIX = "file:";

    private LocalFiles() {}

    /** One sidebar place per mounted storage volume: the phone's shared storage, then SD cards. */
    static List<Entry> volumes(Context context) {
        final List<Entry> places = new ArrayList<>();
        places.add(place("This phone", Environment.getExternalStorageDirectory(), "smartphone"));
        // Each removable volume has an app directory "<volume>/Android/data/<package>/files".
        final File[] appDirs = context.getExternalFilesDirs(null);
        final StorageManager storage = (StorageManager) context.getSystemService(Context.STORAGE_SERVICE);
        for (int i = 1; i < appDirs.length; i++) {
            if (appDirs[i] == null) continue;  // not mounted
            final String path = appDirs[i].getAbsolutePath();
            final int android = path.indexOf("/Android/data/");
            if (android < 0) continue;
            final File root = new File(path.substring(0, android));
            final StorageVolume volume = storage != null ? storage.getStorageVolume(root) : null;
            final String name = volume != null ? volume.getDescription(context) : "SD card";
            places.add(place(name, root, "media-flash-sd-mmc"));
        }
        return places;
    }

    private static Entry place(String name, File root, String icon) {
        final Entry entry = Entry.server(name, () -> list(root)).withLabel(root.getAbsolutePath());
        entry.icon = icon;
        return entry;
    }

    /** Folders and videos in a directory, unsorted (the browser sorts). Hidden files are left out. */
    private static List<Entry> list(File directory) throws IOException {
        final File[] files = directory.listFiles();
        if (files == null) {
            throw new IOException("Cannot read " + directory + ". If storage access was denied, allow it in the "
                    + "phone's Settings: Apps > Vuya > Permissions > Storage");
        }
        final List<Entry> entries = new ArrayList<>();
        for (File file : files) {
            final String name = file.getName();
            if (name.startsWith(".")) continue;
            if (file.isDirectory()) {
                entries.add(Entry.folder(name, () -> list(file)).withMetadata(-1, file.lastModified(), -1, null));
            } else if (Entry.isVideoFile(name)) {
                entries.add(video(file, name));
            }
        }
        return entries;
    }

    /** A playable local video; also used to reopen one from history. */
    static Entry video(File file, String title) {
        final String path = file.getAbsolutePath();
        final long size = file.length(), modified = file.lastModified();
        final Entry entry = Entry.video(title, () -> new Entry.Playable(path, null, subtitles(file)))
                .withMetadata(size, modified, -1, null)
                .withThumbnail(path + "@" + size + "@" + modified,
                        duration -> Thumbnails.nativeExtract(path, null, Thumbnails.SIZE, duration));
        entry.locator = LOCATOR_PREFIX + path;
        return entry;
    }

    /** Subtitle files next to a video ("Movie.srt", "Movie.en.srt", …). */
    private static List<Entry.Subtitle> subtitles(File video) {
        final List<Entry.Subtitle> subtitles = new ArrayList<>();
        final File[] files = video.getParentFile() != null ? video.getParentFile().listFiles() : null;
        for (File file : files != null ? files : new File[0]) {
            if (!SubtitleFiles.belongsTo(file.getName(), video.getName()) || file.length() > SubtitleFiles.MAX_BYTES) continue;
            try (InputStream in = new FileInputStream(file)) {
                subtitles.add(new Entry.Subtitle(file.getName(), SubtitleFiles.toUtf8(Dlna.readBytes(in))));
            } catch (IOException e) {
                Log.w(TAG, "Reading " + file + " failed", e);
            }
        }
        Collections.sort(subtitles, (a, b) -> String.CASE_INSENSITIVE_ORDER.compare(a.name, b.name));
        return subtitles;
    }
}
