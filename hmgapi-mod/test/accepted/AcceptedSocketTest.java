package dev.egmp.aaev;

import android.net.LocalSocket;
import java.io.FileInputStream;
import libcore.io.IoUtils;

public final class AcceptedSocketTest {
    static void check(int sdk, boolean owns, boolean fallback) throws Exception {
        try (FileInputStream input = new FileInputStream("/dev/null")) {
            java.io.FileDescriptor fd = input.getFD();
            int before = IoUtils.calls;
            LocalSocket socket = new LocalSocket(fd, owns);
            RelayService.closeAccepted(socket, sdk);
            if (socket.closes != 1 || fd.valid() != (!owns && !fallback)
                    || IoUtils.calls - before != (fallback ? 1 : 0)) {
                throw new AssertionError("sdk=" + sdk + " owns=" + owns);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        check(19, false, true);
        check(19, true, false);
        check(21, false, false);
        check(21, true, false);
        // An IOException does not tell us whether the kernel released the fd.
        try (FileInputStream input = new FileInputStream("/dev/null")) {
            int before = IoUtils.calls;
            LocalSocket socket = new LocalSocket(input.getFD(), false);
            socket.failClose = true;
            RelayService.closeAccepted(socket, 19);
            if (socket.closes != 1 || IoUtils.calls != before || !input.getFD().valid()) {
                throw new AssertionError("retried a failed close");
            }
        }
        System.out.println("AcceptedSocketTest: 5 passed");
    }
}
