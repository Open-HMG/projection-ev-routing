package org.egmp.carplay.ev.app;
import java.util.*;
/** What the native side was asked, in order, and that the native lock was held where it has to be. */
public final class NativeBridge {
    static final List<String> CALLS=Collections.synchronizedList(new ArrayList<String>());
    static volatile int armed;
    /** arm's answer; ERROR: it isn't there */
    static volatile int answer;
    static final int ERROR=1;
    static volatile int[] now=new int[32];
    static volatile int reads;
    private static void call(String what,boolean lock){CALLS.add(lock && !Thread.holdsLock(hmgapi.hook.Points.LOCK)?what+" WITHOUT LOCK":what);}
    public static void load(String path){}
    public static int open(){call("open",false);return 0;}
    public static void reset(){call("reset",true);}
    public static void shutdown(){call("shutdown",true);}
    public static int send(long h,int[] s,byte[] c,byte[] e){return 0;}
    public static int stop(long h){return 0;}
    public static int nextStopArm(int mode){
        call("arm "+mode,true);
        if(answer==ERROR)throw new UnsatisfiedLinkError("nextStopArm");
        if(mode!=0 && answer!=0)return answer;
        armed=mode;return 0;
    }
    public static void nextStopForget(){call("forget",true);now=NextStopHost.nothing();}
    public static int nextStopRead(int[] out){
        if(!Thread.holdsLock(hmgapi.hook.Points.LOCK))CALLS.add("read WITHOUT LOCK");
        reads++;if(armed==0)return 0;
        System.arraycopy(now,0,out,0,32);return 32;
    }
}
