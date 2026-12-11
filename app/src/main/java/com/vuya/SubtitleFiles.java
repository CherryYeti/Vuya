package com.vuya;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Subtitle files found next to a video ("Movie.srt", "Movie.en.srt", …). */
final class SubtitleFiles {
    /** Text formats FFmpeg reads. VobSub (.idx/.sub) pairs are not supported. */
    private static final Set<String> EXTENSIONS = new HashSet<>(Arrays.asList("srt", "ass", "ssa", "vtt", "smi", "sami"));
    /** Larger files are not subtitles (or not worth holding in memory). */
    static final long MAX_BYTES = 4 << 20;

    private SubtitleFiles() {}

    /** Whether {@code fileName} is a subtitle for the video {@code videoName}: same base name, then an optional ".lang". */
    static boolean belongsTo(String fileName, String videoName) {
        final int dot = fileName.lastIndexOf('.');
        if (dot < 0 || !EXTENSIONS.contains(fileName.substring(dot + 1).toLowerCase(Locale.ROOT))) return false;
        final int videoDot = videoName.lastIndexOf('.');
        final String base = (videoDot < 0 ? videoName : videoName.substring(0, videoDot)).toLowerCase(Locale.ROOT);
        final String name = fileName.substring(0, dot).toLowerCase(Locale.ROOT);
        return name.equals(base) || name.startsWith(base + ".");
    }

    static boolean isSubtitle(String fileName) {
        final int dot = fileName.lastIndexOf('.');
        return dot >= 0 && EXTENSIONS.contains(fileName.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /**
     * The file as UTF-8. Subtitle files come in many encodings: a byte order mark is honored, valid
     * UTF-8 is kept, and anything else is read as Windows-1252 (the most common legacy encoding).
     */
    static byte[] toUtf8(byte[] data) {
        if (data.length >= 3 && (data[0] & 0xff) == 0xef && (data[1] & 0xff) == 0xbb && (data[2] & 0xff) == 0xbf) {
            return Arrays.copyOfRange(data, 3, data.length);
        }
        if (data.length >= 2 && (data[0] & 0xff) == 0xff && (data[1] & 0xff) == 0xfe) {
            return new String(data, 2, data.length - 2, StandardCharsets.UTF_16LE).getBytes(StandardCharsets.UTF_8);
        }
        if (data.length >= 2 && (data[0] & 0xff) == 0xfe && (data[1] & 0xff) == 0xff) {
            return new String(data, 2, data.length - 2, StandardCharsets.UTF_16BE).getBytes(StandardCharsets.UTF_8);
        }
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data));
            return data;
        } catch (CharacterCodingException e) {
            return new String(data, Charset.forName("windows-1252")).getBytes(StandardCharsets.UTF_8);
        }
    }
}
