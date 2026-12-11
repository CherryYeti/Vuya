package com.vuya;

import android.graphics.Bitmap;

import java.text.DateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** One item in the browser: a server or folder to open, or a video to play. */
final class Entry {
    enum Kind { SERVER, FOLDER, VIDEO }

    interface Loader {
        List<Entry> load() throws Exception;
    }

    interface Opener {
        Playable open() throws Exception;
    }

    interface ThumbnailLoader {
        /** May store the video duration in seconds in {@code duration[0]}. */
        Bitmap load(double[] duration) throws Exception;
    }

    /** A subtitle file to show with a video, as UTF-8. */
    static final class Subtitle {
        final String name;  // file name; its extension tells FFmpeg the format
        final byte[] data;

        Subtitle(String name, byte[] data) {
            this.name = name;
            this.data = data;
        }
    }

    /**
     * What the native player needs: either an FFmpeg URL, or a file read through Java (SMB, NFS), plus
     * subtitle files found next to it.
     */
    static final class Playable {
        final String url;
        final RandomSource smb;  // SMB or NFS file read through Java; null for a URL
        final List<Subtitle> subtitles;

        Playable(String url, RandomSource smb, List<Subtitle> subtitles) {
            this.url = url;
            this.smb = smb;
            this.subtitles = subtitles;
        }
    }

    private static final Set<String> VIDEO_EXTENSIONS = new HashSet<>(Arrays.asList(
            "mp4", "m4v", "mkv", "webm", "mov", "avi", "wmv", "flv", "ts", "m2ts", "mts", "mpg", "mpeg",
            "vob", "3gp", "ogv", "divx", "xvid", "asf", "rmvb"));

    /** Whether a file name has a video extension (for sources that list plain files). */
    static boolean isVideoFile(String name) {
        final int dot = name.lastIndexOf('.');
        return dot >= 0 && VIDEO_EXTENSIONS.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    final Kind kind;
    final String title;
    final Loader loader;
    final Opener opener;
    /** Sidebar icon for a place (null: the default for its kind). */
    String icon;
    /** Shown instead of the metadata line (servers). */
    String label;
    long size = -1;          // bytes
    long date = -1;          // epoch millis
    String resolution;
    /** Seconds; may be filled in later by the thumbnail loader. */
    volatile double duration = -1;
    /** Where a video can be found again later (history): "dlna:<url>" or "smb:<smb url>". */
    String locator;
    /** Connection settings behind an SMB or NFS server entry; null for anything else. */
    Smb.Server serverSettings;
    /** Stable cache key for the thumbnail; null when there is none. */
    String thumbnailKey;
    ThumbnailLoader thumbnail;

    private Entry(Kind kind, String title, Loader loader, Opener opener) {
        this.kind = kind;
        this.title = title;
        this.loader = loader;
        this.opener = opener;
    }

    static Entry server(String title, Loader loader) { return new Entry(Kind.SERVER, title, loader, null); }
    static Entry folder(String title, Loader loader) { return new Entry(Kind.FOLDER, title, loader, null); }
    static Entry video(String title, Opener opener) { return new Entry(Kind.VIDEO, title, null, opener); }

    Entry withLabel(String label) {
        this.label = label;
        return this;
    }

    Entry withMetadata(long size, long date, double duration, String resolution) {
        this.size = size;
        this.date = date;
        this.duration = duration;
        this.resolution = resolution;
        return this;
    }

    /** Secondary line, e.g. "1:42:10 · 2.1 GB · 12 Mar 2024". */
    String detail() {
        if (label != null) return label;
        final StringBuilder detail = new StringBuilder();
        if (duration > 0) append(detail, formatDuration(duration));
        if (size >= 0) append(detail, formatSize(size));
        if (date > 0) append(detail, DateFormat.getDateInstance(DateFormat.MEDIUM).format(new Date(date)));
        else if (resolution != null) append(detail, resolution);
        return detail.toString();
    }

    static String formatDuration(double seconds) {
        final long s = (long) Math.max(0, seconds);
        return s >= 3600
                ? String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
                : String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    static String formatSize(long bytes) {
        if (bytes >= 1L << 30) return String.format(Locale.ROOT, "%.1f GB", bytes / (double) (1L << 30));
        if (bytes >= 1L << 20) return String.format(Locale.ROOT, "%.0f MB", bytes / (double) (1L << 20));
        return String.format(Locale.ROOT, "%d KB", Math.max(1, bytes >> 10));
    }

    private static void append(StringBuilder builder, String part) {
        if (builder.length() > 0) builder.append(" · ");
        builder.append(part);
    }

    Entry withThumbnail(String key, ThumbnailLoader loader) {
        this.thumbnailKey = key;
        this.thumbnail = loader;
        return this;
    }
}
