package com.sh3d.mcp.command.util;

import com.eteks.sweethome3d.swing.JPEGImagesToVideo;

import javax.media.Buffer;
import javax.media.Format;
import javax.media.MediaLocator;
import javax.media.Time;
import javax.media.format.VideoFormat;
import javax.media.protocol.ContentDescriptor;
import javax.media.protocol.PullBufferDataSource;
import javax.media.protocol.PullBufferStream;
import java.awt.Dimension;
import java.io.IOException;
import java.nio.file.Path;

/**
 * Package-private QuickTime (.mov) movie writer backed by Sweet Home 3D's {@link JPEGImagesToVideo} and JMF.
 * Isolated from {@link VideoWriter} so JPEG frame-sequence exports work even when JMF is absent from the classpath.
 */
final class QuickTimeMovieWriter {

    private QuickTimeMovieWriter() {
    }

    static void write(VideoWriter.JpegFrames jpegs, byte[] firstFrame, int width, int height, int fps, Path output)
            throws IOException {
        VideoFormat format = new VideoFormat(VideoFormat.JPEG,
                new Dimension(width, height), Format.NOT_SPECIFIED, Format.byteArray, fps);
        JpegDataSource source = new JpegDataSource(jpegs, firstFrame, format);
        try {
            new JPEGImagesToVideo().createVideoFile(width, height, fps, source, output.toFile());
        } finally {
            source.closeAndAwaitIdle();
        }
        if (source.failure != null) {
            throw source.failure instanceof IOException
                    ? (IOException) source.failure
                    : new IOException("Frame rendering failed: " + source.failure, source.failure);
        }
    }

    /** JMF source feeding {@link VideoWriter.JpegFrames} to SH3D's QuickTime writer (as VideoPanel.ImageDataSource). */
    private static final class JpegDataSource extends PullBufferDataSource {
        private final Object readLock = new Object();
        private boolean closed;
        private boolean stopped;
        private boolean inRead;
        private Thread readThread;
        private final PullBufferStream stream;
        /** First frame failure. JMF swallows exceptions from read() and then waits forever, so end the stream. */
        volatile Throwable failure;
        private volatile byte[] pending;

        JpegDataSource(VideoWriter.JpegFrames jpegs, byte[] first, VideoFormat format) {
            this.pending = first;
            this.stream = new PullBufferStream() {
                public boolean willReadBlock() { return false; }
                public Format getFormat() { return format; }
                public ContentDescriptor getContentDescriptor() { return new ContentDescriptor(ContentDescriptor.RAW); }
                public long getContentLength() { return 0; }
                public boolean endOfStream() {
                    synchronized (readLock) {
                        if (closed) {
                            return true;
                        }
                    }
                    return pending == null && (failure != null || !jpegs.hasNext());
                }
                public Object[] getControls() { return new Object[0]; }
                public Object getControl(String type) { return null; }

                public void read(Buffer buffer) {
                    buffer.setOffset(0);
                    synchronized (readLock) {
                        if (closed || stopped) {
                            buffer.setEOM(true);
                            buffer.setLength(0);
                            return;
                        }
                        inRead = true;
                        readThread = Thread.currentThread();
                    }
                    byte[] data = null;
                    boolean closedDuringRead;
                    try {
                        data = pending;
                        pending = null;
                        if (data == null && failure == null && jpegs.hasNext()) {
                            try {
                                data = jpegs.next();
                            } catch (Throwable e) {
                                // Anything escaping here is swallowed by JMF, which then waits forever
                                failure = e;
                            }
                        }
                    } finally {
                        synchronized (readLock) {
                            closedDuringRead = closed || stopped;
                            inRead = false;
                            readThread = null;
                            readLock.notifyAll();
                        }
                    }
                    if (data == null || closedDuringRead) {
                        buffer.setEOM(true);
                        buffer.setLength(0);
                        return;
                    }
                    buffer.setData(data);
                    buffer.setLength(data.length);
                    buffer.setFormat(format);
                    buffer.setFlags(buffer.getFlags() | Buffer.FLAG_KEY_FRAME);
                }
            };
        }

        void closeAndAwaitIdle() {
            boolean interrupted = false;
            synchronized (readLock) {
                closed = true;
                stopped = true;
                if (inRead && readThread != null && readThread != Thread.currentThread()) {
                    readThread.interrupt();
                }
                while (inRead) {
                    try {
                        readLock.wait();
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        public PullBufferStream[] getStreams() { return new PullBufferStream[] {stream}; }
        public String getContentType() { return ContentDescriptor.RAW; }
        public void setLocator(MediaLocator source) { }
        public MediaLocator getLocator() { return null; }
        public void connect() {
            synchronized (readLock) {
                if (!closed) {
                    stopped = false;
                }
            }
        }
        public void disconnect() {
            synchronized (readLock) {
                stopped = true;
            }
        }
        public void start() {
            synchronized (readLock) {
                if (!closed) {
                    stopped = false;
                }
            }
        }
        public void stop() {
            synchronized (readLock) {
                stopped = true;
            }
        }
        public Time getDuration() { return DURATION_UNKNOWN; }
        public Object[] getControls() { return new Object[0]; }
        public Object getControl(String type) { return null; }
    }
}
