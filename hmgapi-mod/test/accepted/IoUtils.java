package libcore.io;

public final class IoUtils {
    public static int calls;

    public static void close(java.io.FileDescriptor fd) throws java.io.IOException {
        calls++;
        new java.io.FileInputStream(fd).close();
    }
}
