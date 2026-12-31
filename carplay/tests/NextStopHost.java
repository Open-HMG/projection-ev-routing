package org.egmp.carplay.ev.app;
// SPDX-License-Identifier: GPL-3.0-or-later
import android.net.LocalSocket;
import com.tcc.iap2.*;
import hmgapi.hook.*;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.regex.*;
/**
 * NextStop: the facts lines and the log from what the native side reads, then the real
 * AppProvider and NextStop over the made-up unit in tests/unit, their thread and locks
 * included. NextStopHost <profile.json>
 */
public final class NextStopHost {
    static void check(boolean ok,String name){if(!ok)throw new AssertionError(name);}
    static void same(Object got,Object want,String name){if(!want.equals(got))throw new AssertionError(name+": "+got+", not "+want);}

    // ---- what nextStopRead gives ----
    static int[] nothing(){
        int[] v=new int[32];v[0]=2;
        for(int i:new int[]{10,11,12,13,16,17,18})v[i]=-1;
        for(int i=20;i<32;i++)v[i]=-1;
        return v;
    }
    /** state, type, gen, watts, metres, seconds */
    static int[] stop(int state,int type,int gen,int watts,int m,int s){
        int[] v=nothing();v[1]=1;v[7]=gen;v[8]=1<<1;v[10]=state;v[11]=type;v[12]=m;v[13]=s;v[15]=watts;
        if(type>0){v[8]|=1<<22|1<<23;v[9]=1;v[14]=1;v[20]=0;v[21]=800;v[22]=watts>0?watts:350000;}
        return v;
    }

    // ---- the relay ----
    static final String STATUS="ok 1 cp 2 - 1 90000 3000 1 350 - - 0",NOTICE="ok 1 cp 2 setting_off 1 90000 3000 1 350 - - 1";
    static final class Relay implements RelayState.Transport {
        final List<String> lines=new ArrayList<String>();String answer=STATUS;boolean down;
        public String exchange(String line) throws Exception {lines.add(line);if(down)throw new java.io.IOException("refused");return answer;}
        String last(){return lines.get(lines.size()-1);}
    }
    static final class Screen implements NextStop.Feed.Out {
        final List<String> logs=new ArrayList<String>(),notices=new ArrayList<String>();
        public void log(String s){logs.add(s);}
        public void notice(String s){notices.add(s);}
    }
    static final Pattern FACTS=Pattern.compile(
        "facts 1 cp ([1-9][0-9]*) ([0-9]+) ([0-9]+) ([012]) ([0-9]+) (-|[01]:(?:-|[0-9]+):(?:-|[0-9]+):-:[0-9a-f]+) (-|(?:-|[0-9]+):(?:-|[0-9]+))");
    /** sid seq rt guide t stops rems */
    static String[] facts(String line){
        check(line.matches("[0-9a-z:, -]{1,900}"),"characters: "+line);
        Matcher m=FACTS.matcher(line);check(m.matches(),"form: "+line);
        String[] f=new String[8];for(int i=1;i<8;i++)f[i]=m.group(i);
        return f;
    }
    static String said(Relay r){String[] f=facts(r.last());return f[3]+" "+f[4]+" "+f[6]+" "+f[7];}

    static void feed(){
        Relay r=new Relay();Screen out=new Screen();
        NextStop.Feed f=new NextStop.Feed(r,new Random(7),out);
        f.poll(nothing(),1000);check(r.lines.isEmpty(),"no route: nothing to say");
        f.bye();check(r.lines.isEmpty(),"no session the relay knows of: no goodbye");

        // a DC charger 90 km off
        int[] v=stop(1,3,0x1f,350000,90000,3000);v[17]=61000;
        f.poll(v,2000);same(said(r),"1 1 1:350:61000:-:1f 90000:3000","DC charger");
        same(facts(r.last())[5],"2000","the update's time");
        f.poll(v,7000);same(facts(r.last())[5],"2000","a heartbeat isn't an update");
        check(Long.parseLong(facts(r.last())[2])>Long.parseLong(facts(r.lines.get(0))[2]),"the lines count up");
        v=v.clone();v[1]=2;v[12]=-1;v[13]=-1;f.poll(v,12000);
        same(said(r),"1 1 1:350:61000:-:1f -:-","distance not known");same(facts(r.last())[5],"12000","an update");

        // the states
        for(int state:new int[]{3,4,5,7,200}){v=stop(state,3,0x1f,350000,80000,2900);v[1]=2+state;f.poll(v,20000);same(said(r),"1 2 1:350:-:-:1f 80000:2900","state "+state);same(facts(r.last())[5],"12000","... isn't an update on the route");}
        f.poll(stop(6,3,0x1f,350000,80000,2900),30000);same(said(r),"1 1 1:350:-:-:1f 80000:2900","to be started");
        f.poll(stop(2,3,0x1f,350000,700,60),31000);same(said(r),"1 1 1:350:-:-:1f 0:0","arrived: at the stop, whatever the distance says");
        v=stop(1,3,0x1f,350000,80000,2900);v[10]=-1;f.poll(v,32000);same(said(r),"1 2 1:350:-:-:1f 80000:2900","facts without a state");

        // the kinds of stop
        f.poll(stop(1,2,3,62500,5000,300),33000);same(said(r),"1 1 1:63:-:-:3 5000:300","type 2, kW rounded");
        f.poll(stop(1,1,3,0,5000,300),34000);same(said(r),"1 1 1:-:-:-:3 5000:300","type 1: a station, no power");
        f.poll(stop(1,3,3,0,5000,300),35000);same(said(r),"1 1 1:-:-:-:3 5000:300","AC or no power");
        v=stop(1,0,4,0,5000,300);v[17]=50000;f.poll(v,36000);same(said(r),"1 1 0:-:-:-:4 5000:300","not a charger");
        f.poll(stop(1,-1,5,0,-1,-1),37000);same(said(r),"1 1 0:-:-:-:5 -:-","not said");

        // the end: said until it is heard, then silence
        r.down=true;f.poll(stop(0,-1,6,0,-1,-1),40000);same(said(r),"1 0 - -","ended");
        r.down=false;r.answer="err bad facts";f.poll(stop(0,-1,6,0,-1,-1),45000);int n=r.lines.size();
        r.answer=STATUS;f.poll(stop(0,-1,6,0,-1,-1),50000);same(Integer.valueOf(r.lines.size()),Integer.valueOf(n+1),"said again");
        f.poll(stop(0,-1,6,0,-1,-1),55000);same(Integer.valueOf(r.lines.size()),Integer.valueOf(n+1),"heard");
        // the next route, and one that ended and began between two polls
        f.poll(stop(1,3,7,150000,60000,2000),60000);same(said(r),"2 1 1:150:-:-:7 60000:2000","second route");
        v=stop(1,3,9,150000,50000,2000);v[19]=1;f.poll(v,65000);same(said(r),"3 1 1:150:-:-:9 50000:2000","third, between two polls");
        v=v.clone();v[1]++;v[7]=10;f.poll(v,70000);same(said(r),"3 1 1:150:-:-:a 50000:2000","another stop: the same route");

        // one that begins while Apple still loads it: its beginning is the news, and no update after that is
        f.poll(stop(0,-1,10,0,-1,-1),71000);v=stop(3,3,11,150000,60000,2000);v[1]=40;f.poll(v,72000);
        same(said(r),"4 2 1:150:-:-:b 60000:2000","loading");same(facts(r.last())[5],"72000","its beginning");
        v=v.clone();v[1]++;f.poll(v,74000);same(facts(r.last())[5],"72000","not yet on the route");
        v=v.clone();v[1]++;v[10]=1;f.poll(v,75000);same(facts(r.last())[5],"75000","on it");

        // the phone goes: another session, its routes from 1
        String sid=facts(r.last())[1];
        f.bye();same(r.last(),"bye cp "+sid,"goodbye");
        f.poll(stop(1,3,12,150000,60000,2000),80000);same(said(r),"1 1 1:150:-:-:c 60000:2000","the next phone");
        String next=facts(r.last())[1];check(!next.equals(sid),"has its own number");
        check(Long.parseLong(facts(r.last())[2])>1,"and the lines go on counting");

        // the core's notice: once each time it comes on, only for this phone's route
        r.answer=NOTICE;f.poll(v,85000);f.poll(v,90000);same(out.notices,Arrays.asList(NextStop.SETTING_OFF_NOTICE),"notice once");
        r.answer=STATUS;f.poll(v,95000);r.answer=NOTICE;f.poll(v,100000);same(Integer.valueOf(out.notices.size()),Integer.valueOf(2),"again");
        r.answer=NOTICE.replace(" cp "," aa ");f.poll(v,105000);
        r.answer="ok";f.poll(v,110000);r.answer="ok 1 cp";f.poll(v,115000);r.answer=null;f.poll(v,120000);
        same(Integer.valueOf(out.notices.size()),Integer.valueOf(2),"Android Auto's isn't ours, and no answer is none");

        // no session number, and nothing but the numbers it's made of, in any log line
        for(String l:out.logs){
            check(!l.contains(sid) && !l.contains(next),"a session number is logged: "+l);
            check(!l.contains("facts") && !l.contains("bye"),"a line to the relay is logged: "+l);
        }
    }
    static void log(){
        Relay r=new Relay();Screen out=new Screen();NextStop.Feed f=new NextStop.Feed(r,new Random(7),out);
        int[] v=stop(1,3,4,350000,90000,1234);v[14]=2;v[23]=2;v[24]=240;v[25]=11000;v[4]=1;v[16]=20000;
        f.poll(v,0);same(out.logs,Arrays.asList("state=1 type=3 gen=4 dc=350000 W stations=2 [0/800/350000 2/240/11000] odd=0 m=90000 s=1234 wh=20000/-/- asked=1 plain=0 bad=0"),"the line");
        for(int t=5000;t<60000;t+=5000){v=v.clone();v[1]++;v[12]-=150;v[13]-=5;f.poll(v,t);}
        same(Integer.valueOf(out.logs.size()),Integer.valueOf(1),"driving: not every 5 s");
        v=v.clone();v[12]-=150;f.poll(v,60000);same(Integer.valueOf(out.logs.size()),Integer.valueOf(2),"once a minute");
        f.poll(v,200000);same(Integer.valueOf(out.logs.size()),Integer.valueOf(2),"standing still: nothing");
        v=v.clone();v[7]=5;v[12]=-1;f.poll(v,205000);v=v.clone();v[7]=6;f.poll(v,210000);same(Integer.valueOf(out.logs.size()),Integer.valueOf(4),"another stop at once");
        r.down=true;f.poll(v,215000);f.poll(v,220000);same(Integer.valueOf(out.logs.size()),Integer.valueOf(5),"no relay: said once");
        r.down=false;f.poll(v,225000);same(Integer.valueOf(out.logs.size()),Integer.valueOf(6),"and when it's back");
    }

    // ---- the real AppProvider and NextStop ----
    static final List<String> SENT=Collections.synchronizedList(new ArrayList<String>());
    static volatile CountDownLatch hold;
    static String sent(int i) throws Exception {
        for(int t=0;t<400 && SENT.size()<=i;t++)Thread.sleep(10);
        check(SENT.size()>i,"line "+i+" to the relay: "+SENT);
        return SENT.get(i);
    }
    static String profile;
    /** the app's files folder, and what stands for /proc */
    static File files,proc;
    static LoadedApp app(File files) throws Exception {
        java.lang.reflect.Constructor<?> c=LoadedApp.class.getDeclaredConstructors()[0];c.setAccessible(true);
        return (LoadedApp)c.newInstance("com.tcc.iap2server","com.tcc.iap2server",NextStopHost.class.getClassLoader(),files==null?null:new android.content.Context(files));
    }
    static void write(File f,String s) throws IOException {f.getParentFile().mkdirs();Files.write(f.toPath(),s.getBytes("UTF-8"));}
    static void run(String boot,int zygote) throws IOException {
        write(new File(proc,"sys/kernel/random/boot_id"),boot+"\n");write(new File(proc,"self/stat"),"812 (tcc) iap2) S "+zygote+" "+zygote+" 0 0 -1\n");
    }
    static File mark(){return new File(files,StartGuard.FILE);}
    static ModContext start(String mode) throws Throwable {
        return start(mode,"1");
    }
    static ModContext start(String mode,String version) throws Throwable {
        NativeBridge.CALLS.clear();NativeBridge.reads=0;NativeBridge.now=nothing();SENT.clear();
        ModContext mod=new ModContext();mod.version=version;
        AppProvider.start(mod,app(files),new Object(),profile,0,true,mode);
        check(IIap2Service.Stub.listener!=null,mode+": the status listener is registered");
        return mod;
    }
    static void calls(String name,String... want){same(new ArrayList<String>(NativeBridge.CALLS),Arrays.asList(want),name);}
    static void unit() throws Throwable {
        LocalSocket.relay=new LocalSocket.Relay(){public String answer(String line) throws java.io.IOException {
            SENT.add(line);CountDownLatch h=hold;
            if(h!=null)try{h.await();}catch(InterruptedException e){}
            return STATUS;
        }};
        // off, or a setting that isn't there: the native side hears nothing of it
        for(String mode:new String[]{"off","",null}){
            ModContext mod=start(mode);IIap2Listener l=IIap2Service.Stub.listener;
            l.connected(1,null);l.disconnected(1);AppProvider.stop();
            calls("off","open","reset","reset","shutdown");
            check(NativeBridge.reads==0 && SENT.isEmpty() && mod.errors.isEmpty() && NextStop.arrivalWh()==-1,"off: nothing read, nothing sent");
        }
        // refused, or not in the library at all: one line, and the vehicle status goes on
        for(int refusal:new int[]{-33,NativeBridge.ERROR}){
            NativeBridge.answer=refusal;ModContext mod=start("on");
            calls("refused","open","arm 2");same(Integer.valueOf(mod.errors.size()),Integer.valueOf(1),"refused: said once");
            check(refusal>0 || mod.errors.get(0).contains("(-33)"),"with its code: "+mod.errors);
            AppProvider.stop();NativeBridge.answer=0;
            calls("refused, closed","open","arm 2","reset","shutdown");
            check(NativeBridge.reads==0 && SENT.isEmpty(),"refused: nothing read");
            check(!mark().exists(),"refused: nothing was changed, no mark");
        }
        for(String mode:new String[]{"watch","on"}){
            NextStop.pollMs=20;
            ModContext mod=start(mode);IIap2Listener l=IIap2Service.Stub.listener;l.connected(1,null);
            int[] v=stop(1,3,4,350000,90000,3000);v[16]=20000;NativeBridge.now=v;
            String first=sent(0);same(facts(first)[6],"1:350:-:-:4",mode+": the facts go out");
            same(Integer.valueOf(NextStop.arrivalWh()),Integer.valueOf(20000),"battery on arrival");
            NextStop.pollMs=600000;Thread.sleep(200);   // from here only a wake-up makes it look again
            // the phone only ends the vehicle status, or another phone goes: the route's facts stay
            int n=SENT.size();
            l.notify(16,0,0,null);l.disconnected(2);
            calls("status ended","open","arm 2","reset");
            // it goes
            l.disconnected(1);calls("phone gone","open","arm 2","reset","reset","forget");
            same(sent(n),"bye cp "+facts(first)[1],"goodbye at once");
            same(Integer.valueOf(NextStop.arrivalWh()),Integer.valueOf(-1),"no phone, no arrival");
            // the next one
            NextStop.pollMs=20;l.connected(1,null);l.disconnected(1);NativeBridge.now=v;
            String next=sent(n+1);check(!facts(next)[1].equals(facts(first)[1]),"the next phone's own session");
            // closing doesn't wait for a relay that doesn't answer
            CountDownLatch h=hold=new CountDownLatch(1);
            Thread.sleep(200);n=SENT.size();
            long t0=System.nanoTime();AppProvider.stop();check(System.nanoTime()-t0<1000000000L,"closing waits for nobody");
            List<String> c=new ArrayList<String>(NativeBridge.CALLS);
            same(c.subList(c.size()-3,c.size()),Arrays.asList("reset","arm 0","shutdown"),"the pointers go back before the bridge closes");
            check(NativeBridge.armed==0,"disarmed");
            check(!mark().exists(),"a clean stop: no mark");
            same(Integer.valueOf(SENT.size()),Integer.valueOf(n),"the relay still holds the last line");
            hold=null;h.countDown();same(sent(n),"bye cp "+facts(next)[1],"goodbye after that");
            for(String s:c)check(!s.contains("WITHOUT LOCK"),s);
            check(mod.errors.isEmpty(),"no error: "+mod.errors);
        }
    }

    // ---- StartGuard ----
    static Field field(Class<?> c,String name) throws Exception {Field f=c.getDeclaredField(name);f.setAccessible(true);return f;}
    /** the process is gone: no stop(), nothing cleaned up */
    static void die() throws Exception {
        Object next=field(NextStop.class,"running").get(null);
        field(NextStop.class,"running").set(null,null);field(AppProvider.class,"instance").set(null,null);NativeBridge.armed=0;
        if(next!=null){Object wake=field(NextStop.class,"wake").get(next);field(NextStop.class,"ended").set(next,true);synchronized(wake){wake.notifyAll();}}
    }
    static boolean armed(){return NativeBridge.CALLS.contains("arm 2");}
    static boolean offered(String mode,String version) throws Exception {
        ModContext mod=new ModContext();mod.mode=mode;mod.version=version;Points.offered=0;
        after(offer(mod,app(files)));check(mod.errors.isEmpty(),"offer: "+mod.errors);return Points.offered==1;
    }
    /** a start that has to change the pointers, and then the process dies */
    static ModContext crash(String mode,String version,String name) throws Throwable {
        check(offered(mode,version),name+": offered");ModContext mod=start(mode,version);
        check(armed() && mark().exists() && mod.errors.isEmpty(),name+": armed, with its mark; "+mod.errors);die();return mod;
    }
    static void held(String mode,String version,String name) throws Throwable {
        check(!offered(mode,version),name+": not offered");ModContext mod=start(mode,version);
        calls(name,"open");check(mod.errors.size()==1 && mod.errors.get(0).contains("2 times in a row"),name+": says why, once: "+mod.errors);
        check(mod.logs.contains("CarPlayEV listener registered"),name+": the vehicle status goes on");
        AppProvider.stop();
    }
    static void guard() throws Throwable {
        NextStop.pollMs=10;NextStop.provenMs=600000;
        // two bad ends in one run of Android: held, there and after any restart
        run("a",90);crash("on","1","first");check(crash("on","1","second").logs.toString().contains("one more in a row"),"warned");
        held("on","1","third");held("on","1","still");run("b",91);held("on","1","next boot");
        // another setting, another version, or off and on again
        crash("watch","1","watch instead");crash("watch","1","watch, second");held("watch","1","watch, third");
        crash("watch","2","an update");crash("watch","2","an update, second");held("watch","2","an update, third");
        start("off");calls("off","open");AppProvider.stop();check(!mark().exists(),"off removes the record");
        crash("watch","2","on again");start("off");AppProvider.stop();
        // the power goes, or Android starts anew, without an iPhone: no bad end, however often
        for(int i=0;i<4;i++){run("c"+i,90);crash("on","1","power");}
        for(int i=0;i<4;i++){run("d",100+i);crash("on","1","zygote");}
        // but a bad end isn't forgotten over it: one before the power goes, one after
        run("e",90);start("off");AppProvider.stop();crash("on","1","e1");start("on");die();
        run("f",90);crash("on","1","f1");held("on","1","e1 and f1");
        start("off");AppProvider.stop();
        crash("on","1","g1");start("on");check(armed(),"g2");AppProvider.stop();check(!mark().exists(),"clean stop");crash("on","1","g3");start("off");AppProvider.stop();
        // it dies while it changes them: counts in any run
        for(int i=0;i<2;i++){run("h"+i,90);StartGuard.enter(new ModContext(),app(files),"on");}
        run("h2",90);held("on","1","in the middle of the change");start("off");AppProvider.stop();
        // in use for a while: proven. Not by time alone, nor by the first message alone
        crash("on","1","i1");start("on");NextStop.provenMs=0;Thread.sleep(150);check(mark().exists(),"no iPhone: proves nothing");
        NextStop.provenMs=600000;int[] v=nothing();v[4]=1;NativeBridge.now=v;Thread.sleep(150);check(mark().exists(),"a request sent just now");
        NextStop.provenMs=100;for(int i=0;i<400 && mark().exists();i++)Thread.sleep(10);check(!mark().exists(),"proven");
        die();crash("on","1","after that it counts from nothing");start("off");AppProvider.stop();
        NextStop.provenMs=600000;
        // no mark, no change: no folder, one that can't be written, no /proc
        File good=files;
        for(File bad:new File[]{null,new File(good,"none/such")}){
            files=bad;ModContext mod=start("on");calls("no folder","open");check(mod.errors.size()==1 && mod.logs.contains("CarPlayEV listener registered"),"no folder: "+mod.errors);AppProvider.stop();
        }
        files=good;StartGuard.proc=new File(good,"none");ModContext mod=start("on");calls("no /proc","open");check(mod.errors.size()==1,"no /proc: "+mod.errors);AppProvider.stop();StartGuard.proc=proc;
        // a record that isn't one
        for(String s:new String[]{"","held","held x\na/90\non 1","held 2\na/90"}){write(mark(),s);crash("on","1","record '"+s+"'");start("off");AppProvider.stop();}
    }

    // ---- GuidanceOffer ----
    static MethodHook offer(ModContext mod,LoadedApp app) throws Exception {
        java.lang.reflect.Method m=Class.forName("org.egmp.carplay.ev.GuidanceOffer").getDeclaredMethod("install",ModContext.class,LoadedApp.class);
        m.setAccessible(true);Bridge.hooked=null;mod.hooked=null;m.invoke(null,mod,app);
        return mod.declared?mod.hooked:Bridge.hooked;
    }
    static void after(MethodHook h) throws Exception {
        java.lang.reflect.Constructor<?> c=MethodHook.Param.class.getDeclaredConstructors()[0];c.setAccessible(true);
        Object[] args=new Object[c.getParameterTypes().length];
        java.lang.reflect.Method m=MethodHook.class.getDeclaredMethod("afterHookedMethod",MethodHook.Param.class);m.setAccessible(true);
        m.invoke(h,c.newInstance(args));
    }
    static void guidance() throws Exception {
        LoadedApp app=app(files);
        for(boolean declared:new boolean[]{false,true}){
            ModContext mod=new ModContext();mod.declared=declared;Points.offered=0;
            MethodHook h=offer(mod,app);check(h!=null && Points.offered==0,"hooked");
            mod.on=false;after(h);check(Points.offered==0,"mod off");
            mod.on=true;after(h);check(Points.offered==1 && mod.logs.size()==1,"offered");
            after(h);check(Points.offered==1 && mod.logs.size()==1,"already offered");
            Points.offered=5;after(h);check(Points.offered==5,"another value stays");
        }
        for(String id:new String[]{"iap2.init_info.check_supports_features","iap2.init_info.route_guidance"}){
            Points.MISSING.add(id);ModContext mod=new ModContext();check(offer(mod,app)==null && mod.errors.size()==1,"no "+id);Points.MISSING.clear();
        }
    }
    public static void main(String[] args) throws Throwable {
        profile=new String(Files.readAllBytes(Paths.get(args[0])),"UTF-8");
        File dir=Files.createTempDirectory("next-stop").toFile();files=new File(dir,"files");files.mkdirs();StartGuard.proc=proc=new File(dir,"proc");run("0",90);
        feed();log();guidance();unit();guard();
        System.out.println("PASS next stop: facts lines, log, notice, off and refused, AppProvider with NextStop's thread, and the guard against a crash at every start");
    }
}
