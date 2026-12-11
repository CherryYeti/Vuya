package com.vuya;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

import jcifs.CIFSContext;
import jcifs.CIFSException;
import jcifs.config.PropertyConfiguration;
import jcifs.context.BaseContext;
import jcifs.smb.NtlmPasswordAuthenticator;
import jcifs.smb.SmbFile;

/** SMB servers from servers.json, browsed with jcifs-ng. */
final class Smb {
    static final String CONFIG_NAME = "servers.json";

    private static final String EMPTY_CONFIG = "{\n  \"smb\": []\n}\n";
    // Earlier versions wrote this placeholder server into new configs; it is skipped.
    private static final String OLD_EXAMPLE_NAME = "Example NAS", OLD_EXAMPLE_HOST = "192.168.1.10";

    private Smb() {}

    /**
     * One server's settings, as kept in servers.json: an SMB server, or an NFS server (Nfs.java),
     * whose export path is kept in {@code share} and which has no user, password or domain.
     */
    static final class Server {
        String name = "", host = "", share = "", user = "", password = "", domain = "";
        boolean nfs;
        /** In servers.json; false for one found on the network and not saved yet. */
        boolean saved;

        static Server fromJson(JSONObject json, boolean nfs) throws Exception {
            final Server server = new Server();
            server.nfs = nfs;
            server.host = json.getString("host");
            server.name = json.optString("name", server.host);
            server.share = trimSlashes(json.optString(nfs ? "export" : "share", ""));
            server.user = json.optString("user", "");
            server.password = json.optString("password", "");
            server.domain = json.optString("domain", "");
            server.saved = true;
            return server;
        }

        JSONObject toJson() throws Exception {
            final JSONObject json = new JSONObject().put("name", name.isEmpty() ? host : name).put("host", host);
            if (nfs) return json.put("export", "/" + trimSlashes(share));
            return json.put("share", trimSlashes(share)).put("user", user).put("password", password).put("domain", domain);
        }

        Server copy() {
            final Server copy = new Server();
            copy.name = name;
            copy.host = host;
            copy.share = share;
            copy.user = user;
            copy.password = password;
            copy.domain = domain;
            copy.nfs = nfs;
            copy.saved = saved;
            return copy;
        }
    }

    /** Every server in servers.json. Writes an empty config on first run. */
    static List<Server> savedServers(File configFile) throws Exception {
        if (!configFile.exists()) writeFile(configFile, EMPTY_CONFIG);
        final List<Server> list = new ArrayList<>();
        final JSONObject config = new JSONObject(readFile(configFile));
        for (boolean nfs : new boolean[] {false, true}) {
            final JSONArray servers = config.optJSONArray(nfs ? "nfs" : "smb");
            for (int i = 0; servers != null && i < servers.length(); i++) {
                final JSONObject server = servers.getJSONObject(i);
                if (OLD_EXAMPLE_NAME.equals(server.optString("name")) && OLD_EXAMPLE_HOST.equals(server.optString("host"))) continue;
                list.add(Server.fromJson(server, nfs));
            }
        }
        return list;
    }

    /** Root entries for every configured server. */
    static List<Entry> servers(File configFile) throws Exception {
        final List<Entry> entries = new ArrayList<>();
        for (Server server : savedServers(configFile)) entries.add(entry(server));
        return entries;
    }

    /** Sidebar entry for a server (saved, or found on the network and tried as a guest). */
    static Entry entry(Server server) throws CIFSException {
        if (server.nfs) return Nfs.entry(server);
        final CIFSContext context = context(server.domain, server.user, server.password);
        final String url = "smb://" + server.host + "/" + (server.share.isEmpty() ? "" : server.share + "/");
        final String where = server.host + (server.share.isEmpty() ? "" : "/" + server.share);
        final Entry entry = Entry.server(server.name.isEmpty() ? server.host : server.name,
                () -> list(new SmbFile(url, context)))
                .withLabel(server.saved ? "SMB · " + where : "SMB · " + where + " · found on the network");
        entry.serverSettings = server;
        return entry;
    }

    /**
     * Saves {@code server} to servers.json, replacing {@code previous} (a saved server being edited)
     * or the saved server with the same host and share; {@code server} null only removes {@code previous}.
     */
    static void save(File configFile, Server previous, Server server) throws Exception {
        if (!configFile.exists()) writeFile(configFile, EMPTY_CONFIG);
        final JSONObject config = new JSONObject(readFile(configFile));
        final boolean nfs = server != null ? server.nfs : previous.nfs;
        final String key = nfs ? "nfs" : "smb";
        final JSONArray old = config.optJSONArray(key);
        final JSONArray updated = new JSONArray();
        boolean replaced = false;
        for (int i = 0; old != null && i < old.length(); i++) {
            final JSONObject json = old.getJSONObject(i);
            final Server existing = Server.fromJson(json, nfs);
            final boolean match = previous != null && previous.saved
                    ? existing.host.equalsIgnoreCase(previous.host) && existing.share.equalsIgnoreCase(previous.share)
                            && existing.name.equals(previous.name)
                    : server != null && existing.host.equalsIgnoreCase(server.host) && existing.share.equalsIgnoreCase(server.share);
            if (!match) {
                updated.put(json);
            } else if (server != null && !replaced) {
                updated.put(server.toJson());
                replaced = true;
            }
        }
        if (server != null && !replaced) updated.put(server.toJson());
        config.put(key, updated);
        writeFile(configFile, config.toString(2) + "\n");
    }

    private static CIFSContext context(String domain, String user, String password) throws CIFSException {
        final Properties properties = new Properties();
        properties.setProperty("jcifs.smb.client.minVersion", "SMB1");
        properties.setProperty("jcifs.smb.client.maxVersion", "SMB311");
        properties.setProperty("jcifs.smb.client.responseTimeout", "15000");
        final CIFSContext base = new BaseContext(new PropertyConfiguration(properties));
        if (user.isEmpty()) return base.withGuestCrendentials();
        return base.withCredentials(new NtlmPasswordAuthenticator(domain, user, password));
    }

    /** Folders and videos in a directory, unsorted (the browser sorts). */
    private static List<Entry> list(SmbFile directory) throws IOException {
        final List<Entry> entries = new ArrayList<>();
        for (SmbFile file : directory.listFiles()) {
            final String name = file.getName();
            if (name.endsWith("/")) {
                // Skip administrative / IPC shares.
                if (name.endsWith("$/")) continue;
                entries.add(Entry.folder(trimSlashes(name), () -> list(file))
                        .withMetadata(-1, file.lastModified(), -1, null));
            } else if (Entry.isVideoFile(name)) {
                entries.add(video(file, name, file.length(), file.lastModified()));
            }
        }
        return entries;
    }

    static final String LOCATOR_PREFIX = "smb:";

    private static Entry video(SmbFile file, String title, long size, long modified) {
        final String name = file.getName();
        final Entry entry = Entry.video(title, () -> new Entry.Playable(name, new SmbSource(file), subtitles(file)))
                .withMetadata(size, modified, -1, null)
                .withThumbnail(file.getCanonicalPath() + "@" + size + "@" + modified, duration -> {
                    final SmbSource source = new SmbSource(file);
                    try {
                        return Thumbnails.nativeExtract(name, source, Thumbnails.SIZE, duration);
                    } finally {
                        source.close();
                    }
                });
        entry.locator = LOCATOR_PREFIX + file.getCanonicalPath();
        return entry;
    }

    /**
     * A video from history, reached again with the credentials of the configured server that has
     * its host (guest access otherwise). Nothing touches the network until it is played.
     */
    static Entry fromHistory(File configFile, String smbUrl, String title, long size, long modified) throws Exception {
        final String host = new java.net.URI(smbUrl.replace(" ", "%20")).getHost();
        CIFSContext context = null;
        if (configFile.exists()) {
            final JSONArray servers = new JSONObject(readFile(configFile)).optJSONArray("smb");
            for (int i = 0; servers != null && i < servers.length() && context == null; i++) {
                final JSONObject server = servers.getJSONObject(i);
                if (server.getString("host").equalsIgnoreCase(host)) {
                    context = context(server.optString("domain", ""), server.optString("user", ""),
                            server.optString("password", ""));
                }
            }
        }
        if (context == null) context = context("", "", "");
        return video(new SmbFile(smbUrl, context), title, size, modified);
    }

    /** Subtitle files next to a video ("Movie.srt", "Movie.en.srt", …); missing ones are no error. */
    private static List<Entry.Subtitle> subtitles(SmbFile video) {
        final List<Entry.Subtitle> subtitles = new ArrayList<>();
        try {
            final SmbFile folder = new SmbFile(video.getParent(), video.getContext());
            final String videoName = video.getName();
            for (SmbFile file : folder.listFiles((SmbFile f) -> SubtitleFiles.belongsTo(f.getName(), videoName))) {
                if (file.length() > SubtitleFiles.MAX_BYTES) continue;
                try (InputStream in = file.getInputStream()) {
                    subtitles.add(new Entry.Subtitle(file.getName(), SubtitleFiles.toUtf8(Dlna.readBytes(in))));
                }
            }
        } catch (IOException e) {
            android.util.Log.w("Vuya.Smb", "Looking for subtitles of " + video.getName() + " failed", e);
        }
        Collections.sort(subtitles, (a, b) -> String.CASE_INSENSITIVE_ORDER.compare(a.name, b.name));
        return subtitles;
    }

    private static void writeFile(File file, String text) throws IOException {
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String readFile(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final byte[] buffer = new byte[4096];
            int n;
            while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
            return out.toString("UTF-8");
        }
    }


    private static String trimSlashes(String s) {
        return s.replaceAll("^/+|/+$", "");
    }
}
