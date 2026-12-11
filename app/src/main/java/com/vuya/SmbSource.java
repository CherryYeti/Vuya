package com.vuya;

import java.io.IOException;

import jcifs.smb.SmbFile;
import jcifs.smb.SmbRandomAccessFile;

/** Random-access reader for an SMB file, used by the native FFmpeg demuxer through JNI. */
final class SmbSource implements RandomSource {
    private final SmbFile smbFile;
    private final long size;
    private SmbRandomAccessFile file;

    SmbSource(SmbFile smbFile) throws IOException {
        this.smbFile = smbFile;
        size = smbFile.length();
        file = new SmbRandomAccessFile(smbFile, "r");
    }

    // Called from native code (player.cpp) on the demux thread.
    @Override
    public long size() {
        return size;
    }

    @Override
    public int read(long position, byte[] buffer, int length) throws IOException {
        try {
            file.seek(position);
            return file.read(buffer, 0, length);
        } catch (IOException e) {
            // A dropped connection leaves the handle unusable: open the file again once. If that
            // fails too, the player retries later.
            close();
            file = new SmbRandomAccessFile(smbFile, "r");
            file.seek(position);
            return file.read(buffer, 0, length);
        }
    }

    @Override
    public void close() {
        try {
            file.close();
        } catch (IOException ignored) {
        }
    }
}
