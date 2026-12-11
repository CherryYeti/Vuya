package com.vuya;

import java.io.IOException;

/**
 * A file read at arbitrary offsets through Java (SMB, NFS), for FFmpeg's custom IO in native code
 * (smb_io.cpp), which calls these methods by name on the demux or thumbnail thread.
 */
interface RandomSource {
    long size();

    /** Reads up to {@code length} bytes at {@code position}; -1 at the end of the file. */
    int read(long position, byte[] buffer, int length) throws IOException;

    void close();
}
