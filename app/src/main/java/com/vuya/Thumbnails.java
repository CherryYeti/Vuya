package com.vuya;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Process;
import android.util.Log;
import android.util.LruCache;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Entry thumbnails (and, as a by-product, video durations) with a memory cache and a persistent
 * disk cache. Two stages: a disk stage that serves anything cached before, immediately, and an
 * extraction stage (network + FFmpeg) that runs at background priority, newest request first,
 * and holds off while the grid is scrolling. Videos whose thumbnail cannot be made are
 * remembered so they are not retried on every visit.
 * {@link #get} must be called from one thread (the menu thread).
 */
final class Thumbnails {
    private static final String TAG = "Vuya.Thumbs";
    static final int SIZE = 360;  // longest edge in pixels; a grid tile is about 280 wide
    private static final int EXTRACT_WORKERS = 1;  // one at a time keeps the CPU free for playback and VR
    // Disk cache limit; the least recently used files go first (pruned to 80% to leave headroom).
    private static final long MAX_DISK_BYTES = 200L << 20;
    private static final int WRITES_PER_PRUNE = 100;

    /**
     * Decodes a frame from a video with FFmpeg (thumbnail.cpp); null on failure. Stores the
     * duration in seconds in {@code duration[0]} when known, even if no frame could be decoded.
     */
    static native Bitmap nativeExtract(String url, RandomSource smb, int maxSize, double[] duration);

    private final File dir;
    private final Runnable onLoaded;
    private final LruCache<String, Bitmap> memory = new LruCache<String, Bitmap>(48 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getByteCount();
        }
    };
    private final Map<String, Double> durations = new ConcurrentHashMap<>();
    private final ExecutorService diskWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService extractWorkers = Executors.newFixedThreadPool(EXTRACT_WORKERS);
    private final Object lock = new Object();
    private final Deque<Entry> extractQueue = new ArrayDeque<>();  // guarded by lock
    private final Set<String> requested = new HashSet<>();         // guarded by lock; in progress or failed
    private boolean paused;                                        // guarded by lock
    private int writesSincePrune;                                  // guarded by lock

    /** {@code onLoaded} runs on a worker thread whenever a new thumbnail or duration becomes available. */
    Thumbnails(File storageDir, Runnable onLoaded) {
        this.dir = new File(storageDir, "thumbnails");
        this.onLoaded = onLoaded;
        dir.mkdirs();
        diskWorker.execute(this::pruneDisk);
    }

    /** Keeps the disk cache under its limit by deleting the least recently used files. */
    private void pruneDisk() {
        final File[] files = dir.listFiles();
        if (files == null) return;
        long total = 0;
        for (File file : files) total += file.length();
        if (total <= MAX_DISK_BYTES) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        for (File file : files) {
            if (total <= MAX_DISK_BYTES * 4 / 5) break;
            total -= file.length();
            if (!file.delete()) Log.w(TAG, "Could not delete " + file);
        }
    }

    void shutdown() {
        diskWorker.shutdownNow();
        extractWorkers.shutdownNow();
    }

    /**
     * Returns the cached thumbnail, or null after scheduling it to load. Also fills in
     * {@link Entry#duration} once it is known.
     */
    Bitmap get(Entry entry) {
        if (entry.thumbnailKey == null) return null;
        final Double duration = durations.get(entry.thumbnailKey);
        if (duration != null && entry.duration <= 0) entry.duration = duration;
        final Bitmap cached = memory.get(entry.thumbnailKey);
        if (cached != null) return cached;
        synchronized (lock) {
            if (!requested.add(entry.thumbnailKey)) return null;
        }
        diskWorker.execute(() -> loadFromDisk(entry));
        return null;
    }

    /** While paused, extraction workers finish their current item but start no new ones. */
    void setPaused(boolean paused) {
        synchronized (lock) {
            this.paused = paused;
            if (!paused) lock.notifyAll();
        }
    }

    private File file(Entry entry, String extension) {
        return new File(dir, hash(entry.thumbnailKey) + extension);
    }

    private void loadFromDisk(Entry entry) {
        // JPEG decoding too stays out of the way of the menu and VR threads.
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
        final double duration = readDuration(file(entry, ".duration"));
        if (duration > 0) setDuration(entry, duration);
        final File image = file(entry, ".jpg");
        if (image.exists()) {
            image.setLastModified(System.currentTimeMillis());  // recently used: pruned last
            final BitmapFactory.Options options = new BitmapFactory.Options();
            options.inPreferredConfig = Bitmap.Config.RGB_565;  // half the memory; thumbnails are opaque
            final Bitmap bitmap = BitmapFactory.decodeFile(image.getPath(), options);
            if (bitmap != null) {
                deliver(entry, bitmap);
                return;
            }
        }
        if (file(entry, ".none").exists()) {
            if (duration > 0) onLoaded.run();
            return;  // made before and failed; stays in `requested`
        }
        synchronized (lock) {
            extractQueue.addFirst(entry);
        }
        extractWorkers.execute(this::extractNext);
    }

    private void extractNext() {
        // Keep decoding from competing with the menu and VR threads.
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
        final Entry entry;
        synchronized (lock) {
            try {
                while (paused) lock.wait();
            } catch (InterruptedException e) {
                return;
            }
            entry = extractQueue.pollFirst();
        }
        if (entry == null) return;

        final double[] duration = {-1};
        Bitmap bitmap = null;
        boolean failed = false;
        try {
            bitmap = entry.thumbnail.load(duration);
            failed = bitmap == null;  // the file opened but no frame could be decoded
        } catch (Exception e) {
            // Network trouble: allow a retry next session.
            Log.w(TAG, "No thumbnail for " + entry.title + ": " + e);
        }
        if (duration[0] > 0) {
            writeText(file(entry, ".duration"), Double.toString(duration[0]));
            setDuration(entry, duration[0]);
        }
        if (bitmap == null) {
            if (failed) writeText(file(entry, ".none"), "");
            if (duration[0] > 0) onLoaded.run();
            return;  // stays in `requested` so it is not retried every frame
        }
        try (FileOutputStream out = new FileOutputStream(file(entry, ".jpg"))) {
            bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out);
        } catch (Exception e) {
            Log.w(TAG, "Caching thumbnail failed", e);
        }
        synchronized (lock) {
            if (++writesSincePrune >= WRITES_PER_PRUNE) {
                writesSincePrune = 0;
                diskWorker.execute(this::pruneDisk);
            }
        }
        final Bitmap compact = bitmap.copy(Bitmap.Config.RGB_565, false);
        bitmap.recycle();
        deliver(entry, compact);
    }

    private void setDuration(Entry entry, double seconds) {
        durations.put(entry.thumbnailKey, seconds);
        if (entry.duration <= 0) entry.duration = seconds;
    }

    private void deliver(Entry entry, Bitmap bitmap) {
        bitmap.prepareToDraw();
        memory.put(entry.thumbnailKey, bitmap);
        synchronized (lock) {
            requested.remove(entry.thumbnailKey);
        }
        onLoaded.run();
    }

    /** Downloads and downsamples an image (e.g. a DLNA albumArtURI). */
    static Bitmap fetchImage(String url) throws Exception {
        final HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(8000);
            final byte[] data;
            try (InputStream in = connection.getInputStream()) {
                data = Dlna.readBytes(in);
            }
            final BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
            final BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = 1;
            while (Math.max(bounds.outWidth, bounds.outHeight) / (options.inSampleSize * 2) >= SIZE) {
                options.inSampleSize *= 2;
            }
            return BitmapFactory.decodeByteArray(data, 0, data.length, options);
        } finally {
            connection.disconnect();
        }
    }

    private static double readDuration(File file) {
        if (!file.exists()) return -1;
        try (InputStream in = new FileInputStream(file)) {
            return Double.parseDouble(new String(Dlna.readBytes(in), "UTF-8").trim());
        } catch (Exception e) {
            return -1;
        }
    }

    private static void writeText(File file, String text) {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes("UTF-8"));
        } catch (Exception e) {
            Log.w(TAG, "Writing " + file + " failed", e);
        }
    }

    private static String hash(String key) {
        try {
            final StringBuilder hex = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-1").digest(key.getBytes("UTF-8"))) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(key.hashCode());
        }
    }
}
