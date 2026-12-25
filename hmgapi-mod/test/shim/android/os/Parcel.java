// Host-test shim for android.os.Parcel (4-byte aligned little-endian buffer).
package android.os;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

public final class Parcel {
    private ByteBuffer buf = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN);
    private int size;

    private Parcel() {}

    public static Parcel obtain() {
        return new Parcel();
    }

    public void recycle() {
        size = 0;
        buf.clear();
    }

    public int dataSize() {
        return size;
    }

    public int dataPosition() {
        return buf.position();
    }

    public void setDataPosition(int pos) {
        buf.position(pos);
    }

    private void ensure(int bytes) {
        if (buf.position() + bytes > buf.capacity()) {
            int cap = Math.max(buf.capacity() * 2, buf.position() + bytes);
            ByteBuffer next = ByteBuffer.allocate(cap).order(ByteOrder.LITTLE_ENDIAN);
            int pos = buf.position();
            buf.position(0);
            buf.limit(size);
            next.put(buf);
            next.position(pos);
            buf = next;
        }
    }

    private void touchSize() {
        if (buf.position() > size) {
            size = buf.position();
        }
    }

    public void writeInt(int val) {
        ensure(4);
        buf.putInt(val);
        touchSize();
    }

    public int readInt() {
        return buf.getInt();
    }

    public void writeByteArray(byte[] b) {
        if (b == null) {
            writeInt(-1);
            return;
        }
        int pad = (4 - (b.length & 3)) & 3;
        ensure(4 + b.length + pad);
        buf.putInt(b.length);
        buf.put(b);
        for (int i = 0; i < pad; i++) {
            buf.put((byte) 0);
        }
        touchSize();
    }

    public byte[] createByteArray() {
        int n = readInt();
        if (n < 0) {
            return null;
        }
        byte[] out = new byte[n];
        buf.get(out);
        int pad = (4 - (n & 3)) & 3;
        buf.position(buf.position() + pad);
        return out;
    }

    public void writeString(String val) {
        if (val == null) {
            writeByteArray(null);
        } else {
            writeByteArray(val.getBytes(StandardCharsets.UTF_8));
        }
    }

    public String readString() {
        byte[] b = createByteArray();
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }

    public void writeInterfaceToken(String interfaceName) {
        writeString(interfaceName);
    }

    public void enforceInterface(String interfaceName) {
        String got = readString();
        if (interfaceName == null ? got != null : !interfaceName.equals(got)) {
            throw new SecurityException("Binder invocation to an incorrect interface: " + got);
        }
    }

    public void writeNoException() {
        writeInt(0);
    }

    public void readException() {
        int code = readInt();
        if (code != 0) {
            throw new RuntimeException("Parcel exception code " + code);
        }
    }
}
