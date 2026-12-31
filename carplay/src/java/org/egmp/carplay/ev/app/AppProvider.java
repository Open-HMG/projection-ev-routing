package org.egmp.carplay.ev.app;
// SPDX-License-Identifier: GPL-3.0-or-later
import android.os.IBinder;
import android.os.RemoteException;
import android.content.Intent;
import com.tcc.iap2.*;
import hmgapi.hook.*;
/** Loaded through ModContext.appPart: OEM listener classes resolve in Iap2ServerApp. */
public final class AppProvider {
    private static AppProvider instance;
    private final ModContext mod;
    private final LoadedApp app;
    private final Object service;
    private final VehicleSource source;
    private final Subscription subscription=new Subscription();
    private IIap2Service binder;
    private Thread worker;
    private long workerToken;
    private boolean closed;
    private String lastFailure;
    private final IIap2Listener listener=new IIap2Listener.Stub(){
        public void connected(int component,String serial){subscription.connected(component);}
        public void disconnected(int component){if(subscription.disconnected(component)){release();phoneGone();}}
        public void notify(int what,int a,int b,Iap2NotiMsg msg){
            if(what==15)begin();
            else if(what==16){subscription.stop();release();}
        }
    };
    private AppProvider(ModContext mod,LoadedApp app,Object service,String profile,int batteryCapacityOverrideWh,boolean learnedConsumption) throws Exception {
        this.mod=mod;this.app=app;this.service=service;source=new VehicleSource(service,profile,batteryCapacityOverrideWh,learnedConsumption);
    }
    /** learnedConsumption: the carplay_learned_consumption setting; nextStop: precond_carplay, "off", "watch" or "on" */
    public static synchronized void start(ModContext mod,LoadedApp app,Object service,String profile,int batteryCapacityOverrideWh,boolean learnedConsumption,String nextStop) throws Throwable {
        if(instance!=null)return;
        AppProvider next=new AppProvider(mod,app,service,profile,batteryCapacityOverrideWh,learnedConsumption);
        next.logBattery();   // what the capacity setting did, before anything can fail
        try {
        int opened=NativeBridge.open();if(opened!=0)throw new IllegalStateException("native open="+opened);
        NextStop.start(mod,app,service,nextStop);
        Object raw=Points.call(app.classLoader,"iap2.service.on_bind",service,new Intent());
        next.binder=IIap2Service.Stub.asInterface((IBinder)raw);
        Iap2ListenerInfo info=new Iap2ListenerInfo();info.onSetListenerName("CarPlayEV");info.onSetSupportType(0x100);
        instance=next;
        if(!next.binder.Iap2SvcInit(next.listener,info))throw new IllegalStateException("listener refused");
        } catch(Throwable failure){instance=null;next.close();throw failure;}
        mod.log("CarPlayEV listener registered");
    }
    public static synchronized void stop(){if(instance!=null){instance.close();instance=null;}}
    private synchronized void begin(){
        final long token=subscription.start();if(token==0)return;
        if(worker!=null && worker.isAlive() && workerToken==token)return;
        if(worker!=null)worker.interrupt();workerToken=token;
        // an interrupt doesn't end a read from the relay: from here on the old worker's answers count for nothing
        source.newSession(token);
        worker=new Thread(new Runnable(){public void run(){
            try {
                // the Android Auto half's learned capacity, DC curve and consumption, fixed until the phone asks again
                // (but for the cold), and no old auxiliary samples (the events are logged with the first status)
                source.startSession(token,RelayState.read(RelayState.LOCAL_SOCKET,source.wantsConsumption()));
                while(subscription.current(token) && mod.enabled()){
                    try {
                        VehicleSource.Snapshot snapshot=source.poll();
                        logBattery();
                        Object lock=Points.get(app.classLoader,"iap2.service.native_lock",null);
                        int rc;
                        synchronized(lock){
                            if(!subscription.current(token) || !mod.enabled())return;
                            long handle=((Number)Points.get(app.classLoader,"iap2.service.native_handle",null)).longValue();
                            rc=NativeBridge.send(handle,snapshot.values,snapshot.charging,snapshot.consumption);
                            mod.log(statusLine(rc,snapshot));
                        }
                        lastFailure=null;
                        // for the EV log, with the lock let go: the relay may be slow
                        RelayState.tell(RelayState.LOCAL_SOCKET,RelayState.statusLine(rc,snapshot.values,snapshot.auxiliaryW,source.consumptionFactor(),source.coldWhPerKm(),NextStop.arrivalWh()));
                    } catch(Throwable error){
                        String message=message(error);
                        if(!message.equals(lastFailure)){
                            mod.error("CarPlayEV EV status unavailable; will retry: "+message,null);
                            lastFailure=message;
                        }
                    }
                    Thread.sleep(10000);
                    source.refresh(token,RelayState.LOCAL_SOCKET);
                }
            } catch(InterruptedException ended){Thread.currentThread().interrupt();}
        }},"CarPlayEV");worker.setDaemon(true);worker.start();
    }
    private void logBattery(){for(String e;(e=source.takeBatterySelectionEvent())!=null;)mod.log("CarPlayEV "+e);}
    private static String message(Throwable error){
        Throwable cause=error;
        while(cause.getCause()!=null && cause.getCause()!=cause)cause=cause.getCause();
        return cause.getMessage()==null?cause.getClass().getSimpleName():cause.getMessage();
    }
    private static String statusLine(int rc,VehicleSource.Snapshot snapshot){
        String live=snapshot.values[7]==1
            ?"soc="+(snapshot.values[3]/1000)+"% range="+snapshot.values[4]+" km energy="+snapshot.values[2]+" Wh"
            :"soc/range unavailable";
        String full=snapshot.values[8]==1?" full_range="+snapshot.values[6]+" km":"";
        return "CarPlayEV status sent: result="+rc+" "+live+full+" auxiliary="+snapshot.auxiliaryW+" W ("+snapshot.auxiliarySource+") low_battery="+(snapshot.values[5]==1);
    }
    private void release(){
        try {
            Object lock=Points.get(app.classLoader,"iap2.service.native_lock",null);
            synchronized(lock){NativeBridge.reset();}
        } catch(Throwable error){mod.error("CarPlayEV release",error);}
    }
    /** The phone is gone, not just done with the vehicle status (release()): its route facts go too. */
    private void phoneGone(){
        try {
            Object lock=Points.get(app.classLoader,"iap2.service.native_lock",null);
            synchronized(lock){NextStop.phoneGone();}
        } catch(Throwable error){mod.error("CarPlayEV next stop",error);}
    }
    private synchronized void close(){
        if(closed)return;closed=true;subscription.close();if(worker!=null)worker.interrupt();release();
        try{Object lock=Points.get(app.classLoader,"iap2.service.native_lock",null);synchronized(lock){try{NextStop.stop();}finally{NativeBridge.shutdown();}}}catch(Throwable error){mod.error("native shutdown",error);}
        if(binder!=null)try{binder.Iap2SvcStopMain(listener);}catch(Throwable error){mod.error("listener unregister",error);}
    }
}
