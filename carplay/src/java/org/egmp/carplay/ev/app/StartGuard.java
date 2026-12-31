package org.egmp.carplay.ev.app;
// SPDX-License-Identifier: GPL-3.0-or-later
import android.content.Context;
import java.io.*;
import hmgapi.hook.*;
/**
 * Keeps NextStop from taking CarPlay down again and again. Its pointer changes are in the
 * iAP2 service, so a fault in them ends CarPlay, and Android starts the service anew. HMG-API
 * doesn't watch for that. So a mark goes into the app's own files folder before the pointers
 * change, and comes off when they are back, or once they have been in use for a minute. A mark
 * still there at the next start is a bad end; after MAX_ENDS in a row nothing is changed any
 * more, and GuidanceOffer offers nothing either.
 *
 * Most drives end with the power, not with a clean stop, and many see no iPhone. So a mark
 * counts only within the same run of Android (kernel boot and zygote), where the process died
 * alone, or when it was left in the middle of the change itself, in any run. What this can't
 * see: a fault in use that restarts the whole head unit.
 *
 * Another value of the setting or another mod version starts from nothing, and "off" removes
 * the file. If the mark can't be kept, nothing is changed.
 */
public final class StartGuard {
    static final int MAX_ENDS=2;
    static final String FILE="egmp-aa-ev.next-stop";
    /** not final: the host test has its own */
    static volatile File proc=new File("/proc");
    private static final String CHANGING="changing",IN_USE="in_use",HELD="held";

    private final File file;
    /** what the record is about, and this run of Android */
    private final String about,run;
    private int ends;

    private StartGuard(ModContext mod,LoadedApp app,String mode) throws IOException {
        file=file(app);about=mode+" "+mod.version;
        // the zygote is every app's parent. "pid (name) state parent ...", and a name may have spaces
        String stat=text(new File(proc,"self/stat"));
        run=text(new File(proc,"sys/kernel/random/boot_id"))+"/"+stat.substring(stat.lastIndexOf(')')+1).trim().split(" ")[1];
    }
    /** null: nothing is to be changed. The reason is logged. */
    static StartGuard enter(ModContext mod,LoadedApp app,String mode) throws IOException {
        StartGuard g=new StartGuard(mod,app,mode);int ends=g.ends();
        g.write(ends<MAX_ENDS?CHANGING:HELD,ends);
        if(ends<MAX_ENDS){
            if(ends>0)mod.log("CarPlayEV next stop: the iAP2 service ended without a clean stop while this was on; one more in a row and it stays off");
            return g;
        }
        mod.error("CarPlayEV next stop: not read, because the iAP2 service ended "+ends+" times in a row while this was on; the rest of CarPlay EV goes on."
            +" To try again, set precond_carplay to off, restart, and turn it on again",null);
        return null;
    }
    /** the pointers are changed */
    void inUse() throws IOException {write(IN_USE,ends);}
    /** they are back, never changed, or have proved themselves */
    void clear() {file.delete();}
    /** the setting is off */
    static void forget(LoadedApp app) {try {file(app).delete();}catch(IOException nowhere){}}
    /** For GuidanceOffer, before enter(): it will refuse. Writes nothing. */
    public static boolean held(ModContext mod,LoadedApp app,String mode) throws IOException {return new StartGuard(mod,app,mode).ends()>=MAX_ENDS;}

    /** reads the record: bad ends in a row */
    private int ends() throws IOException {
        ends=0;
        if(!file.exists())return 0;
        String[] r=text(file).split("\n",3);                    // state and ends, run, about
        if(r.length<3 || !r[2].equals(about))return 0;
        String[] s=r[0].split(" ");
        try {ends=Integer.parseInt(s[1]);}catch(RuntimeException e){return 0;}
        if(CHANGING.equals(s[0]) || (IN_USE.equals(s[0]) && r[1].equals(run)))ends++;
        return ends;
    }
    /** whole or not at all, and on the disk before the pointers change */
    private void write(String state,int ends) throws IOException {
        File next=new File(file.getPath()+".new");
        FileOutputStream out=new FileOutputStream(next);
        try {out.write((state+" "+ends+"\n"+run+"\n"+about).getBytes("UTF-8"));out.getFD().sync();}
        finally {out.close();}
        if(!next.renameTo(file))throw new IOException("can't write "+file);
    }
    private static File file(LoadedApp app) throws IOException {
        Context c=app.context;File dir=c==null?null:c.getFilesDir();
        if(dir==null)throw new IOException("no files folder");
        return new File(dir,FILE);
    }
    private static String text(File f) throws IOException {
        InputStream in=new FileInputStream(f);
        try {
            ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[512];int n;
            while((n=in.read(b))!=-1 && out.size()<4096)out.write(b,0,n);
            return out.toString("UTF-8").trim();
        } finally {in.close();}
    }
}
