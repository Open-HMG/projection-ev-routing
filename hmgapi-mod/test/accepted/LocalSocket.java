package android.net;

import java.io.FileDescriptor;
import java.io.IOException;

// Only on the classpath of AcceptedSocketTest.
public final class LocalSocket {
    private FileDescriptor fd;
    private final boolean owns;
    public int closes;
    public boolean failClose;

    public LocalSocket(FileDescriptor fd, boolean owns) {
        this.fd = fd;
        this.owns = owns;
    }

    public FileDescriptor getFileDescriptor() { return fd; }

    public void close() throws IOException {
        closes++;
        if (failClose) throw new IOException("ambiguous close");
        if (owns) new java.io.FileInputStream(fd).close();
        fd = null;
    }
}
