package com.vuya;

import android.util.Log;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Minimal UPnP/DLNA ContentDirectory client: SSDP discovery and Browse. */
final class Dlna {
    private static final String TAG = "Vuya.Dlna";
    private static final String CONTENT_DIRECTORY = "urn:schemas-upnp-org:service:ContentDirectory:1";
    private static final int HTTP_TIMEOUT_MS = 8000;
    private static final int PAGE_SIZE = 200;

    static final class Server {
        final String name;
        final URL controlUrl;
        final String serviceType;

        Server(String name, URL controlUrl, String serviceType) {
            this.name = name;
            this.controlUrl = controlUrl;
            this.serviceType = serviceType;
        }
    }

    private Dlna() {}

    /** Sends an SSDP M-SEARCH and returns the media servers that answer within {@code timeoutMs}. */
    static List<Server> discover(int timeoutMs) {
        final Set<String> locations = new LinkedHashSet<>();
        final String search = "M-SEARCH * HTTP/1.1\r\n"
                + "HOST: 239.255.255.250:1900\r\n"
                + "MAN: \"ssdp:discover\"\r\n"
                + "MX: 2\r\n"
                + "ST: " + CONTENT_DIRECTORY + "\r\n\r\n";
        try (DatagramSocket socket = new DatagramSocket()) {
            final byte[] request = search.getBytes(StandardCharsets.US_ASCII);
            final InetAddress group = InetAddress.getByName("239.255.255.250");
            for (int i = 0; i < 2; i++) socket.send(new DatagramPacket(request, request.length, group, 1900));

            final long deadline = System.currentTimeMillis() + timeoutMs;
            final byte[] buffer = new byte[4096];
            while (true) {
                final long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) break;
                socket.setSoTimeout((int) remaining);
                final DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException e) {
                    break;
                }
                final String response = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.US_ASCII);
                for (String line : response.split("\r\n")) {
                    if (line.toLowerCase(Locale.ROOT).startsWith("location:")) {
                        locations.add(line.substring("location:".length()).trim());
                    }
                }
            }
        } catch (IOException e) {
            Log.e(TAG, "SSDP search failed", e);
        }

        final List<Server> servers = new ArrayList<>();
        for (String location : locations) {
            try {
                final Server server = describe(new URL(location));
                if (server != null) servers.add(server);
            } catch (Exception e) {
                Log.w(TAG, "Bad device description at " + location, e);
            }
        }
        return servers;
    }

    private static Server describe(URL location) throws Exception {
        final String xml = httpGet(location);
        final XmlPullParser parser = Xml.newPullParser();
        parser.setInput(new StringReader(xml));
        String friendlyName = null, urlBase = null, serviceType = null, controlUrl = null;
        String foundType = null, foundControl = null;
        String tag = null;
        for (int event = parser.getEventType(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
            if (event == XmlPullParser.START_TAG) {
                tag = parser.getName();
                if (tag.equals("service")) serviceType = controlUrl = null;
            } else if (event == XmlPullParser.TEXT && tag != null) {
                final String text = parser.getText().trim();
                if (text.isEmpty()) continue;
                switch (tag) {
                    case "friendlyName": if (friendlyName == null) friendlyName = text; break;
                    case "URLBase": urlBase = text; break;
                    case "serviceType": serviceType = text; break;
                    case "controlURL": controlUrl = text; break;
                    default: break;
                }
            } else if (event == XmlPullParser.END_TAG) {
                if (parser.getName().equals("service") && foundControl == null && serviceType != null
                        && serviceType.contains(":ContentDirectory:") && controlUrl != null) {
                    foundType = serviceType;
                    foundControl = controlUrl;
                }
                tag = null;
            }
        }
        if (foundControl == null) return null;
        final URL base = urlBase != null ? new URL(urlBase) : location;
        return new Server(friendlyName != null ? friendlyName : location.getHost(), new URL(base, foundControl), foundType);
    }

    /** Lists the direct children of a ContentDirectory container ("0" is the root). */
    static List<Entry> browse(Server server, String objectId) throws Exception {
        final List<Entry> entries = new ArrayList<>();
        int start = 0;
        while (true) {
            final String body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                    + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                    + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>"
                    + "<u:Browse xmlns:u=\"" + server.serviceType + "\">"
                    + "<ObjectID>" + escape(objectId) + "</ObjectID>"
                    + "<BrowseFlag>BrowseDirectChildren</BrowseFlag>"
                    + "<Filter>*</Filter>"
                    + "<StartingIndex>" + start + "</StartingIndex>"
                    + "<RequestedCount>" + PAGE_SIZE + "</RequestedCount>"
                    + "<SortCriteria></SortCriteria>"
                    + "</u:Browse></s:Body></s:Envelope>";
            final String response = soap(server, "Browse", body);

            String result = null;
            int returned = 0, total = 0;
            final XmlPullParser parser = Xml.newPullParser();
            parser.setInput(new StringReader(response));
            String tag = null;
            for (int event = parser.getEventType(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
                if (event == XmlPullParser.START_TAG) {
                    tag = localName(parser.getName());
                } else if (event == XmlPullParser.TEXT && tag != null) {
                    switch (tag) {
                        case "Result": result = parser.getText(); break;
                        case "NumberReturned": returned = Integer.parseInt(parser.getText().trim()); break;
                        case "TotalMatches": total = Integer.parseInt(parser.getText().trim()); break;
                        default: break;
                    }
                } else if (event == XmlPullParser.END_TAG) {
                    tag = null;
                }
            }
            if (result != null) parseDidl(server, result, entries);
            start += returned;
            if (returned == 0 || start >= total) break;
        }
        return entries;
    }

    private static void parseDidl(Server server, String didl, List<Entry> out) throws Exception {
        final XmlPullParser parser = Xml.newPullParser();
        parser.setInput(new StringReader(didl));
        String id = null, title = null, upnpClass = null, url = null, art = null;
        String duration = null, size = null, resolution = null, date = null;
        String tag = null;
        String resProtocol = null, resDuration = null, resSize = null, resResolution = null;
        List<String> subtitles = new ArrayList<>();
        for (int event = parser.getEventType(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
            if (event == XmlPullParser.START_TAG) {
                tag = localName(parser.getName());
                if (tag.equals("container") || tag.equals("item")) {
                    id = parser.getAttributeValue(null, "id");
                    title = upnpClass = url = art = duration = size = resolution = date = null;
                    subtitles = new ArrayList<>();
                } else if (tag.equals("res")) {
                    resProtocol = parser.getAttributeValue(null, "protocolInfo");
                    resDuration = parser.getAttributeValue(null, "duration");
                    resSize = parser.getAttributeValue(null, "size");
                    resResolution = parser.getAttributeValue(null, "resolution");
                }
            } else if (event == XmlPullParser.TEXT && tag != null) {
                final String text = parser.getText().trim();
                if (text.isEmpty()) continue;
                switch (tag) {
                    case "title": title = text; break;
                    case "class": upnpClass = text; break;
                    case "albumArtURI": if (art == null) art = text; break;
                    case "date": date = text; break;
                    // Samsung's caption extension (Serviio, Universal Media Server, …).
                    case "CaptionInfoEx": case "CaptionInfo": subtitles.add(text); break;
                    case "res":
                        if (resProtocol == null || !resProtocol.startsWith("http-get")) break;
                        if (isSubtitleProtocol(resProtocol)) {
                            subtitles.add(text);
                        } else if (url == null && (resProtocol.contains(":video/") || isVideoClass(upnpClass))) {
                            // First HTTP video resource is the stream.
                            url = text;
                            duration = resDuration;
                            size = resSize;
                            resolution = resResolution;
                        } else if (art == null && resProtocol.contains(":image/")) {
                            art = text;  // thumbnail resource (e.g. JPEG_TN)
                        }
                        break;
                    default: break;
                }
            } else if (event == XmlPullParser.END_TAG) {
                final String name = localName(parser.getName());
                if (name.equals("container") && id != null) {
                    final String objectId = id;
                    out.add(Entry.folder(title != null ? title : objectId, () -> browse(server, objectId))
                            .withMetadata(-1, parseDate(date), -1, null));
                } else if (name.equals("item") && url != null) {
                    out.add(video(title != null ? title : url, url, art, subtitles)
                            .withMetadata(parseSize(size), parseDate(date), parseDuration(duration), resolution));
                }
                tag = null;
            }
        }
    }

    static final String LOCATOR_PREFIX = "dlna:";

    /**
     * A playable DLNA video; `artUrl` (may be null) is preferred over decoding a frame for the
     * thumbnail. `subtitleUrls` are subtitle files the server offers with it.
     */
    static Entry video(String title, String streamUrl, String artUrl, List<String> subtitleUrls) {
        final Entry entry = Entry.video(title, () -> new Entry.Playable(streamUrl, null, subtitles(subtitleUrls)))
                .withThumbnail(streamUrl, durationOut -> {
                    if (artUrl != null) {
                        try {
                            return Thumbnails.fetchImage(artUrl);
                        } catch (Exception e) {
                            Log.w(TAG, "Album art failed: " + artUrl, e);
                        }
                    }
                    return Thumbnails.nativeExtract(streamUrl, null, Thumbnails.SIZE, durationOut);
                });
        entry.locator = LOCATOR_PREFIX + streamUrl;
        return entry;
    }

    private static boolean isSubtitleProtocol(String protocolInfo) {
        final String lower = protocolInfo.toLowerCase(Locale.ROOT);
        return lower.contains(":text/srt") || lower.contains(":application/x-subrip") || lower.contains(":text/vtt")
                || lower.contains(":text/x-ssa") || lower.contains(":text/x-ass") || lower.contains(":smi/caption")
                || lower.contains(":text/smi");
    }

    /** Downloads subtitle files; ones that fail are skipped. */
    private static List<Entry.Subtitle> subtitles(List<String> urls) {
        final List<Entry.Subtitle> subtitles = new ArrayList<>();
        for (String url : new LinkedHashSet<>(urls)) {
            try {
                final URL parsed = new URL(url);
                String name = parsed.getPath().substring(parsed.getPath().lastIndexOf('/') + 1);
                // FFmpeg recognizes the format by content too; the name only needs a plausible extension.
                if (!SubtitleFiles.isSubtitle(name)) name = "subtitles.srt";
                final HttpURLConnection connection = (HttpURLConnection) parsed.openConnection();
                try {
                    connection.setConnectTimeout(HTTP_TIMEOUT_MS);
                    connection.setReadTimeout(HTTP_TIMEOUT_MS);
                    if (connection.getContentLengthLong() > SubtitleFiles.MAX_BYTES) continue;
                    try (InputStream in = connection.getInputStream()) {
                        subtitles.add(new Entry.Subtitle(name, SubtitleFiles.toUtf8(readBytes(in))));
                    }
                } finally {
                    connection.disconnect();
                }
            } catch (IOException e) {
                Log.w(TAG, "Subtitle download failed: " + url, e);
            }
        }
        return subtitles;
    }

    /** DIDL res@size in bytes, or -1. */
    private static long parseSize(String size) {
        try {
            return size != null ? Long.parseLong(size.trim()) : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** DIDL res@duration "H+:MM:SS[.F+]" in seconds, or -1. */
    private static double parseDuration(String duration) {
        if (duration == null) return -1;
        try {
            final String[] parts = duration.trim().split(":");
            double seconds = 0;
            for (String part : parts) seconds = seconds * 60 + Double.parseDouble(part);
            return seconds;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** dc:date ("2024-03-12" or ISO 8601 with time) in epoch millis, or -1. */
    private static long parseDate(String date) {
        if (date == null || date.length() < 10) return -1;
        try {
            final SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
            return format.parse(date.substring(0, 10)).getTime();
        } catch (ParseException e) {
            return -1;
        }
    }

    private static boolean isVideoClass(String upnpClass) {
        return upnpClass != null && upnpClass.startsWith("object.item.videoItem");
    }

    private static String localName(String name) {
        final int colon = name.indexOf(':');
        return colon >= 0 ? name.substring(colon + 1) : name;
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String soap(Server server, String action, String body) throws IOException {
        final HttpURLConnection connection = (HttpURLConnection) server.controlUrl.openConnection();
        try {
            connection.setConnectTimeout(HTTP_TIMEOUT_MS);
            connection.setReadTimeout(HTTP_TIMEOUT_MS);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
            connection.setRequestProperty("SOAPACTION", "\"" + server.serviceType + "#" + action + "\"");
            final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(bytes);
            }
            if (connection.getResponseCode() != 200) {
                throw new IOException("DLNA " + action + " failed: HTTP " + connection.getResponseCode());
            }
            try (InputStream in = connection.getInputStream()) {
                return readAll(in);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static String httpGet(URL url) throws IOException {
        final HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        try {
            connection.setConnectTimeout(HTTP_TIMEOUT_MS);
            connection.setReadTimeout(HTTP_TIMEOUT_MS);
            try (InputStream in = connection.getInputStream()) {
                return readAll(in);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        return new String(readBytes(in), StandardCharsets.UTF_8);
    }

    static byte[] readBytes(InputStream in) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] buffer = new byte[16384];
        int n;
        while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
        return out.toByteArray();
    }
}
