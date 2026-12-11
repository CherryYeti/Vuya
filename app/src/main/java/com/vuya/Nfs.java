package com.vuya;

import android.util.Log;

import com.emc.ecs.nfsclient.nfs.NfsReadResponse;
import com.emc.ecs.nfsclient.nfs.io.Nfs3File;
import com.emc.ecs.nfsclient.nfs.io.NfsFileInputStream;
import com.emc.ecs.nfsclient.nfs.nfs3.Nfs3;
import com.emc.ecs.nfsclient.rpc.CredentialUnix;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * NFS (version 3) exports, browsed and read with the EMC nfs-client library. Servers are saved
 * with the SMB ones (Smb.Server with {@code nfs} set; the export path is in {@code share}).
 * Requests come from an unprivileged port (Android apps cannot use ports below 1024), so the
 * export has to allow that ("insecure" on Linux).
 */
final class Nfs {
    private static final String TAG = "Vuya.Nfs";
    static final String LOCATOR_PREFIX = "nfs:";
    private static final int RETRIES = 3;

    // One client per export, shared by browsing, thumbnails and playback.
    private static final Map<String, Nfs3> clients = new HashMap<>();

    private Nfs() {}

    static Entry entry(Smb.Server server) {
        final String export = "/" + server.share;
        final Entry entry = Entry.server(server.name.isEmpty() ? server.host : server.name,
                () -> list(server.host, export, root(server.host, export)))
                .withLabel("NFS · " + server.host + ":" + export);
        entry.serverSettings = server;
        return entry;
    }

    private static synchronized Nfs3 client(String host, String export) throws IOException {
        final String key = host + ":" + export;
        Nfs3 client = clients.get(key);
        if (client == null) {
            // Root (uid 0) credentials, which servers usually map to "nobody": world-readable files work.
            client = new Nfs3(host, export, new CredentialUnix(), RETRIES);
            clients.put(key, client);
        }
        return client;
    }

    /** Forgets a client after a failure, so the next attempt mounts the export again. */
    private static synchronized void drop(String host, String export) {
        clients.remove(host + ":" + export);
    }

    private static Nfs3File root(String host, String export) throws IOException {
        return new Nfs3File(client(host, export), "/");
    }

    /** Folders and videos in a directory, unsorted (the browser sorts). Hidden files are left out. */
    private static List<Entry> list(String host, String export, Nfs3File directory) throws IOException {
        final List<Entry> entries = new ArrayList<>();
        final List<Nfs3File> files;
        try {
            files = directory.listFiles();
        } catch (IOException e) {
            drop(host, export);
            throw e;
        }
        for (Nfs3File file : files) {
            final String name = file.getName();
            if (name.startsWith(".")) continue;
            if (file.isDirectory()) {
                entries.add(Entry.folder(name, () -> list(host, export, file))
                        .withMetadata(-1, file.lastModified(), -1, null));
            } else if (Entry.isVideoFile(name)) {
                entries.add(video(host, export, file, name));
            }
        }
        return entries;
    }

    private static Entry video(String host, String export, Nfs3File file, String title) throws IOException {
        return video(host, export, file.getPath(), title, file.lengthEx(), file.lastModified());
    }

    /**
     * A video at {@code path} in an export. Nothing touches the network until it is played or its
     * thumbnail is made, so history entries are cheap.
     */
    private static Entry video(String host, String export, String path, String title, long size, long modified) {
        final String name = path.substring(path.lastIndexOf('/') + 1);
        final Entry entry = Entry.video(title, () -> {
            final Nfs3File file = new Nfs3File(client(host, export), path);
            return new Entry.Playable(name, new NfsSource(file), subtitles(file));
        })
                .withMetadata(size, modified, -1, null)
                .withThumbnail("nfs://" + host + export + path + "@" + size + "@" + modified, duration -> {
                    final NfsSource source = new NfsSource(new Nfs3File(client(host, export), path));
                    try {
                        return Thumbnails.nativeExtract(name, source, Thumbnails.SIZE, duration);
                    } finally {
                        source.close();
                    }
                });
        // "nfs:<host>:<export>|<path in the export>"
        entry.locator = LOCATOR_PREFIX + host + ":" + export + "|" + path;
        return entry;
    }

    /** A video from history, by its locator (without the prefix). */
    static Entry fromHistory(String locator, String title, long size, long modified) throws IOException {
        final int colon = locator.indexOf(':'), bar = locator.indexOf('|');
        if (colon < 0 || bar < colon) throw new IOException("Bad NFS locator " + locator);
        return video(locator.substring(0, colon), locator.substring(colon + 1, bar), locator.substring(bar + 1), title,
                size, modified);
    }

    /** Subtitle files next to a video ("Movie.srt", "Movie.en.srt", …); missing ones are no error. */
    private static List<Entry.Subtitle> subtitles(Nfs3File video) {
        final List<Entry.Subtitle> subtitles = new ArrayList<>();
        try {
            final String videoName = video.getName();
            for (Nfs3File file : video.getParentFile().listFiles()) {
                if (!SubtitleFiles.belongsTo(file.getName(), videoName) || file.lengthEx() > SubtitleFiles.MAX_BYTES) continue;
                try (InputStream in = new NfsFileInputStream(file)) {
                    subtitles.add(new Entry.Subtitle(file.getName(), SubtitleFiles.toUtf8(Dlna.readBytes(in))));
                }
            }
        } catch (IOException e) {
            Log.w(TAG, "Looking for subtitles of " + video.getName() + " failed", e);
        }
        Collections.sort(subtitles, (a, b) -> String.CASE_INSENSITIVE_ORDER.compare(a.name, b.name));
        return subtitles;
    }

    /** Random-access reader for the native player and thumbnailer. */
    static final class NfsSource implements RandomSource {
        private final Nfs3File file;
        private final long size;

        NfsSource(Nfs3File file) throws IOException {
            this.file = file;
            size = file.lengthEx();
        }

        @Override
        public long size() {
            return size;
        }

        @Override
        public int read(long position, byte[] buffer, int length) throws IOException {
            final NfsReadResponse response = file.read(position, length, buffer, 0);
            final int read = response.getBytesRead();
            return read == 0 && response.isEof() ? -1 : read;
        }

        @Override
        public void close() {}
    }
}
