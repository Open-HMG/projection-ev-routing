package android.net;
import java.io.*;
/** One request, one answer, from Relay. */
public class LocalSocket {
    public interface Relay {String answer(String line) throws IOException;}
    public static volatile Relay relay;
    private final ByteArrayOutputStream out=new ByteArrayOutputStream();
    public void connect(LocalSocketAddress a) throws IOException {if(!"egmp-aa-ev.relay".equals(a.name))throw new IOException(a.name);}
    public void setSoTimeout(int ms){}
    public OutputStream getOutputStream(){return out;}
    public InputStream getInputStream() throws IOException {return new ByteArrayInputStream((relay.answer(out.toString("UTF-8").trim())+"\n").getBytes("UTF-8"));}
    public void close(){}
}
