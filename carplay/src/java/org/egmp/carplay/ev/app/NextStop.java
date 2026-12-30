package org.egmp.carplay.ev.app;
// SPDX-License-Identifier: GPL-3.0-or-later
import android.content.Context;
import android.os.SystemClock;
import java.security.SecureRandom;
import java.util.Random;
import hmgapi.hook.*;
/**
 * The next stop of Apple Maps' route, for battery preconditioning (the precond_carplay
 * setting). It reads what the iPhone said (NativeBridge.nextStopRead) every 5 s, logs it when
 * it changes, and tells it to the relay service, whose one preconditioning core decides for
 * both phones. It asks nothing of the car itself, "on" or "watch": the relay knows the setting.
 *
 *   facts 1 cp <sid> <seq> <rt> <guide> <t> <stops> <rems>   the answer is the core's status
 *   bye cp <sid>                                             the phone is gone, or the mod is off
 *
 * hmgapi-mod's PrecondFacts reads the line. It is built here, so that the CarPlay mod still
 * builds on its own, where the setting doesn't exist and none of this runs.
 * Not tried with an iPhone or on a car.
 */
final class NextStop {
    static final int LOG_MS=60000;
    /** not final: the host test doesn't wait that long. provenMs: in use without a fault (StartGuard) */
    static volatile int pollMs=5000,provenMs=60000;
    /** nextStopRead's fields (NativeBridge) */
    static final int INTS=32,UPDATES=1,BAD=2,ODD=3,ASKED=4,PLAIN=5,GEN=7,KNOWN=8,STATE=10,TYPE=11,METRES=12,SECONDS=13,
        STATIONS=14,DC_WATTS=15,ARRIVAL_WH=16,DEPARTURE_WH=17,FINAL_WH=18,ENDS=19,LIST=20;
    /** guide in the facts line */
    static final int ENDED=0,ACTIVE=1,UNSURE=2;
    /** PrecondCore.SETTING_OFF_NOTICE (gpm-ev), word for word: the notice the status line asks for */
    static final String SETTING_OFF_NOTICE=
        "No battery preconditioning for this charger: Battery conditioning is off in the car's EV settings.";

    private static volatile NextStop running;
    private static volatile int arrivalWh=-1;

    private final ModContext mod;
    private final LoadedApp app;
    private final Object service;
    private final StartGuard guard;
    private final Object wake=new Object();
    /** set with the native lock held, as every read is: what is read after it is the next phone's */
    private volatile boolean gone,ended;

    private NextStop(ModContext mod,LoadedApp app,Object service,StartGuard guard){this.mod=mod;this.app=app;this.service=service;this.guard=guard;}

    /** mode: "off", "watch" or "on". Called once NativeBridge is open, without the native lock. Never throws. */
    static synchronized void start(ModContext mod,LoadedApp app,Object service,String mode) {
        if(running!=null)return;
        boolean armed=false;StartGuard guard=null;
        try {
            if(!("watch".equals(mode) || "on".equals(mode))){StartGuard.forget(app);return;}
            guard=StartGuard.enter(mod,app,mode);if(guard==null)return;
            final NextStop next=new NextStop(mod,app,service,guard);
            Thread t=new Thread(new Runnable(){public void run(){next.run();}},"CarPlayEVNextStop");
            t.setDaemon(true);
            int rc;
            synchronized(next.nativeLock()){rc=NativeBridge.nextStopArm(2);}
            if(rc<0){guard.clear();mod.error("CarPlayEV next stop: not read, "+refusal(rc)+" ("+rc+"); the rest of CarPlay EV goes on",null);return;}
            armed=true;guard.inUse();
            running=next;t.start();
            mod.log("CarPlayEV next stop: reading Apple Maps' route, precond_carplay="+mode);
        } catch(Throwable e){
            running=null;
            try {if(armed)synchronized(lock(app)){NativeBridge.nextStopArm(0);}}catch(Throwable ignored){}
            if(guard!=null)guard.clear();
            mod.error("CarPlayEV next stop: not read; the rest of CarPlay EV goes on",e);
        }
    }
    /** The phone disconnected. The native lock is held. */
    static void phoneGone() {
        NextStop r=running;if(r==null)return;
        NativeBridge.nextStopForget();
        arrivalWh=-1;r.gone=true;r.wake();
    }
    /** The provider closes: before NativeBridge.shutdown(), also when start() never ran. The native lock is held. */
    static void stop() {
        NextStop r=running;if(r==null)return;
        running=null;
        int rc=NativeBridge.nextStopArm(0);
        r.guard.clear();
        arrivalWh=-1;r.ended=true;r.wake();   // its thread says goodbye; not waited for, it may need this lock
        if(rc<0)r.mod.error("CarPlayEV next stop: the library keeps our pass-through, "+refusal(rc)+" ("+rc+")",null);
    }
    /** The battery energy Apple Maps expects on arrival at that stop, Wh; -1 unknown. */
    static int arrivalWh() {return arrivalWh;}

    /** rg_tap.c's refusals */
    static String refusal(int rc) {
        switch(rc){
            case -30:return "a part of the iAP2 library is missing";
            case -31:return "its table doesn't have the one route guidance entry";
            case -32:return "another mod already reads the route guidance";
            case -33:return "another mod already changes the route guidance request";
            case -34:return "its request isn't the one expected";
            case -35:return "its memory protection couldn't be changed";
            default:return "refused";
        }
    }
    private static Object lock(LoadedApp app){return Points.get(app.classLoader,"iap2.service.native_lock",null);}
    private Object nativeLock(){return lock(app);}
    private void wake(){synchronized(wake){wake.notifyAll();}}

    private void run() {
        Feed feed=new Feed(RelayState.LOCAL_SOCKET,new SecureRandom(),new Feed.Out(){
            public void log(String line){mod.log("CarPlayEV next stop: "+line);}
            public void notice(String text){if(service instanceof Context)Notices.toast((Context)service,text);}
        });
        int[] v=new int[INTS];String lastFailure=null;
        long used=0;boolean proven=false;
        while(!ended){
            try {
                boolean left,read;
                synchronized(nativeLock()){
                    left=gone;gone=false;
                    read=!ended && NativeBridge.nextStopRead(v)==INTS;
                    if(read)arrivalWh=arrival(v);
                }
                if(left)feed.bye();
                long now=SystemClock.elapsedRealtime();
                if(read && !proven){                        // a message read or a request sent, and a minute since
                    if(used==0){if(v[UPDATES]>0 || v[ASKED]>0 || v[PLAIN]>0)used=now;}
                    else if(now-used>=provenMs){guard.clear();proven=true;}
                }
                if(read)feed.poll(v,now);
                lastFailure=null;
            } catch(Throwable e){
                String what=String.valueOf(e);
                if(!what.equals(lastFailure))mod.error("CarPlayEV next stop: will retry",e);
                lastFailure=what;
            }
            synchronized(wake){
                if(!ended && !gone)try{wake.wait(pollMs);}catch(InterruptedException e){break;}
            }
        }
        feed.bye();
    }

    /** Apple's route guidance state as the relay's guide: 1 on the route, 2 arrived (at the stop), 6 to be started, 0 none */
    static int guide(int[] v) {
        switch(v[STATE]){
            case 0:return ENDED;
            case 1:case 2:case 6:return ACTIVE;
            case -1:return v[KNOWN]==0?ENDED:UNSURE;   // nothing said at all, or facts of a route without its state
            default:return UNSURE;                      // loading, locating, rerouting, or a later iOS's
        }
    }
    static int arrival(int[] v){return guide(v)==ENDED?-1:v[ARRIVAL_WH];}

    /**
     * From what was read to the log and the relay. One thread; no Android in it, so that
     * NextStopHost runs it as it is.
     */
    static final class Feed {
        interface Out {
            void log(String line);
            /** on the head unit's screen */
            void notice(String text);
        }
        private final RelayState.Transport relay;
        private final Random random;
        private final Out out;
        /** a phone session, and its routes from 1. The session's number is never logged. */
        private int sid,route;
        private long seq;
        private int guide=ENDED,ends,updates;
        /** elapsedRealtime of the last update the phone sent on the route, or of its beginning: seen up to a poll late */
        private long updated;
        /** the relay knows of this session; it hasn't been told of the route's end */
        private boolean told,endUntold;
        private boolean noticeOn;
        private String lastFacts="",lastNumbers="",lastRelay="";
        private long loggedAt;
        private boolean logged;

        Feed(RelayState.Transport relay,Random random,Out out){this.relay=relay;this.random=random;this.out=out;newSession();}

        private void newSession(){
            sid=1+random.nextInt(Integer.MAX_VALUE-1);route=0;guide=ENDED;updates=0;updated=0;
            told=endUntold=noticeOn=false;
        }
        /** Every 5 s: v as nextStopRead fills it. */
        void poll(int[] v,long now) {
            log(v,now);
            int was=guide;guide=NextStop.guide(v);
            // the second: ended and begun between two polls. A route's beginning is news itself, also while
            // Apple still loads it: with the last route's time, or none, the relay would take it for old
            if(guide!=ENDED && (was==ENDED || v[ENDS]!=ends)){route++;updated=now;}
            if(guide==ENDED && was!=ENDED)endUntold=true;
            ends=v[ENDS];
            if(v[UPDATES]!=updates){updates=v[UPDATES];if(guide==ACTIVE)updated=now;}
            if(guide!=ENDED || endUntold)tell(facts(v));
        }
        /** The phone is gone. What is read from now on is another session's. */
        void bye() {
            if(told)try{relay.exchange("bye cp "+sid);}catch(Exception e){}   // the relay lets go after 30 s without a word too
            newSession();
        }

        /** the line, for hmgapi-mod's PrecondFacts */
        String facts(int[] v) {
            String stops="-",rems="-";
            if(guide!=ENDED){
                int type=v[TYPE],kw=(v[DC_WATTS]+500)/1000;
                boolean charger=type>=1 && type<=3;
                // the power only of a stop it means to charge at (2, 3); the native side gives none for the rest
                stops=(charger?"1:":"0:")+(charger && kw>0?String.valueOf(kw):"-")+":"+number(charger?v[DEPARTURE_WH]:-1)+":-:"+Integer.toHexString(v[GEN]);
                rems=v[STATE]==2?"0:0":number(v[METRES])+":"+number(v[SECONDS]);
            }
            return "facts 1 cp "+sid+" "+(++seq)+" "+route+" "+guide+" "+updated+" "+stops+" "+rems;
        }
        private static String number(int v){return v<0?"-":String.valueOf(v);}

        private void tell(String line) {
            String answer;
            try {told=true;answer=relay.exchange(line);}
            catch(Exception e){relay("the relay service doesn't answer");return;}
            if(answer==null || !answer.startsWith("ok ")){relay("the relay service refused the route");return;}
            relay("");
            if(guide==ENDED)endUntold=false;
            // ok 1 <aa|cp|-> <state> <wait|-> <guiding> <m> <s> <station> <kW> <departWh> <chargeS> <notice>
            String[] w=answer.trim().split(" ");
            boolean notice=w.length>=13 && "cp".equals(w[2]) && "1".equals(w[12]);
            if(notice && !noticeOn)out.notice(SETTING_OFF_NOTICE);
            noticeOn=notice;
        }
        private void relay(String trouble) {
            if(trouble.equals(lastRelay))return;
            lastRelay=trouble;out.log(trouble.length()==0?"the relay service answers again":trouble+"; no preconditioning for Apple Maps until it does");
        }

        /** A line when the stop changes; for the distance and the counters alone, once a minute. There is no name to log. */
        private void log(int[] v,long now) {
            StringBuilder f=new StringBuilder("state=").append(number(v[STATE])).append(" type=").append(number(v[TYPE]))
                .append(" gen=").append(v[GEN]).append(" dc=").append(v[DC_WATTS]).append(" W stations=").append(v[STATIONS]).append(" [");
            for(int i=0;i<4 && i<v[STATIONS];i++)
                f.append(i==0?"":" ").append(number(v[LIST+3*i])).append('/').append(number(v[LIST+3*i+1])).append('/').append(number(v[LIST+3*i+2]));
            f.append("] odd=").append(Integer.toHexString(v[ODD]));
            String facts=f.toString();
            String numbers="m="+number(v[METRES])+" s="+number(v[SECONDS])+" wh="+number(v[ARRIVAL_WH])+"/"+number(v[DEPARTURE_WH])+"/"+number(v[FINAL_WH])
                +" asked="+v[ASKED]+" plain="+v[PLAIN]+" bad="+v[BAD];
            if(facts.equals(lastFacts) && (numbers.equals(lastNumbers) || (logged && now-loggedAt<LOG_MS)))return;
            lastFacts=facts;lastNumbers=numbers;loggedAt=now;logged=true;
            out.log(facts+" "+numbers);
        }
    }
}
