package org.egmp.carplay.ev.app;
// SPDX-License-Identifier: GPL-3.0-or-later
import java.io.*;
import java.lang.reflect.*;
import org.json.*;
/** Read-only HSCAN/HEV adapter. No network, automatic profile updates or fake readings. */
public class VehicleSource {   // not final: the host test stands in for the car (hev, display)
    static final long AUXILIARY_WINDOW_NS=60000000000L;
    static final int AUXILIARY_ROUND_W=25;
    /** after the first average, a new one is sent only this far from the last (Maps re-plans on a change) */
    static final int AUXILIARY_STEP_W=400;
    /** a status started this long after the last auxiliary sample starts its averages over (startSession) */
    static final long AUXILIARY_STALE_NS=600000000000L;
    /**
     * The cold may change during a session (the factor may not): once, by anything, in the first
     * COLD_FREE_NS, since the relay may still hold the last drive's temperature then; after that
     * only by COLD_STEP or more (50 N of road load, from where Google Maps re-routes) and with
     * COLD_HOLD_NS between two changes.
     */
    static final double COLD_STEP_WH_PER_KM=14.7;
    static final long COLD_FREE_NS=120000000000L,COLD_HOLD_NS=900000000000L;
    /** after COLD_FREE_NS the relay is asked about the cold this often */
    static final long COLD_ASK_NS=60000000000L;
    static final int CAPACITY_TOLERANCE_WH=1000;
    /** a BMS capacity no bundled profile matches is taken (estimate) in this range, once read this many polls running */
    static final int ESTIMATE_MIN_WH=30000,ESTIMATE_MAX_WH=120000,ESTIMATE_POLLS=3;
    public static final class Snapshot {
        public final int[] values;
        public final byte[] charging,consumption;
        public final String auxiliarySource;
        public final double auxiliaryW;
        public final String batterySource;
        Snapshot(int[] v,byte[] c,byte[] e,String source,double watts,String battery){values=v;charging=c;consumption=e;auxiliarySource=source;auxiliaryW=watts;batterySource=battery;}
    }
    private final Object service;
    private final int minWh;
    private final JSONObject capacityProfiles;
    /** the profile's consumption contract, and the one in use (useConsumption); the same string until something changes it */
    private final String consumptionBase;
    private String consumption;
    /** the profile's ten values; the factor and the cold (Wh/km) the ones in use have */
    private final double[] bundledConsumption;
    private double consumptionFactor=1,coldWhPerKm;
    /** carplay_learned_consumption; off: the profile's values as they are */
    private final boolean learnedConsumption;
    private long sessionAt,coldAt,consumptionAskedAt;
    /** whose relay answers are taken (newSession): one that comes after the next session began is dropped */
    private long session;
    /** this session has its factor, has a cold from a temperature, and has had its one free change of it (or needs none) */
    private boolean factorSet,coldSet,coldMoved;
    /** what the factor came from, for the log: later values may say more stretches, the factor stays */
    private String factorFrom;
    /** this session's capacity and curve are read (or the relay has none): they stay */
    private boolean batterySettled;
    private String consumptionEvent,consumptionRefused,learnedRefused;
    private int maxWh;
    /** the Android Auto half's learned capacity in use (useLearned), 0: the bundled profiles */
    private int learnedWh;
    /** the owner's capacity setting; 0: automatic, also when this car has no profile for the setting */
    private int overrideWh;
    private int unmatchedWh,unmatchedPolls;
    private final double[] wPerHReference;
    private final double efficiency;
    private String charging,batterySource="unresolved";
    private String batterySelectionEvent;
    /** the owner's capacity setting left out (resolveOverride): kept apart, so no later selection overwrites it before it's logged */
    private String settingNotUsedEvent;
    public final String displayName;
    public final int dcW,acW;
    private Object adapter,binder;
    private final AuxiliaryAverage auxiliaryAverage;
    static final class AuxiliaryAverage {
        private final int initial;
        private int published;
        private long started=-1,sum,sampled;
        private int count;
        private boolean averaged;
        AuxiliaryAverage(int initial){this.initial=initial;published=initial;}
        /** start over if the last sample is old (the last drive's, say) or there is none; a phone that asks again mid-drive keeps the average */
        void restartIfStale(long now){
            if(sampled!=0 && now>=sampled && now-sampled<=AUXILIARY_STALE_NS)return;
            published=initial;started=-1;sum=0;count=0;averaged=false;sampled=0;
        }
        int update(Integer sample,long now){
            if(started<0)started=now;
            else if(now<started){started=now;sum=0;count=0;}
            if(now-started>=AUXILIARY_WINDOW_NS){
                if(count>0){
                    int average=(int)(Math.round(((double)sum/count)/AUXILIARY_ROUND_W)*AUXILIARY_ROUND_W);
                    if(!averaged || Math.abs(average-published)>=AUXILIARY_STEP_W)published=average;
                    averaged=true;
                }
                started=now;sum=0;count=0;
            }
            if(sample!=null){int value=sample.intValue();if(value<0 || value>30000)throw new IllegalArgumentException("auxiliary sample");sum+=value;count++;sampled=now;}
            return published;
        }
        boolean hasAverage(){return averaged;}
    }
    public VehicleSource(Object service,String source) throws Exception {this(service,source,0);}
    public VehicleSource(Object service,String source,int batteryCapacityOverrideWh) throws Exception {this(service,source,batteryCapacityOverrideWh,true);}
    public VehicleSource(Object service,String source,int batteryCapacityOverrideWh,boolean learnedConsumption) throws Exception {
        this.service=service;this.learnedConsumption=learnedConsumption;JSONObject p=new JSONObject(source);
        if(p.getInt("schema_version")!=1)throw new IllegalArgumentException("profile schema");
        displayName=p.getJSONObject("vehicle").getString("display_name");
        if(displayName.length()==0 || displayName.length()>80 || displayName.indexOf(0)>=0)throw new IllegalArgumentException("display name");
        JSONArray connectors=p.getJSONArray("connectors");int dc=0,ac=0;
        if(connectors.length()!=2)throw new IllegalArgumentException("connectors");
        for(int i=0;i<2;i++){JSONObject c=connectors.getJSONObject(i);int w=c.getInt("maximum_power_w");String type=c.getString("type");
            if(w<1 || w>1000000)throw new IllegalArgumentException("connector power");
            if(type.equals("ccs1") && dc==0)dc=w;else if(type.equals("j1772") && ac==0)ac=w;else throw new IllegalArgumentException("connector type");}
        dcW=dc;acW=ac;
        JSONObject battery=p.getJSONObject("battery");minWh=battery.getInt("minimum_energy_wh");
        if(minWh!=0 || p.getInt("reference_capacity_wh")!=77400)throw new IllegalArgumentException("unsupported reference capacity");
        capacityProfiles=p.getJSONObject("capacity_profiles");if(capacityProfiles.length()==0)throw new IllegalArgumentException("capacity profiles");
        JSONObject ch=p.getJSONObject("charging_contract"),co=p.getJSONObject("consumption_contract");
        if(ch.getInt("model_id")!=12582922 || co.getInt("model_id")!=12582921)throw new IllegalArgumentException("contract roles");
        JSONObject cp=ch.getJSONObject("vehicle_parameters"),vp=co.getJSONObject("vehicle_parameters");
        if(cp.getJSONArray("vehicle_energy_axis_wh").length()!=11 || cp.getJSONArray("vehicle_charge_axis_w").length()!=11 || cp.getJSONArray("energy_w_per_h").length()!=21 || vp.getJSONArray("vehicle_consumption_values_wh_per_m").length()!=10)throw new IllegalArgumentException("contract shape");
        // altitude from the Android Auto half's model (mass, drivetrain loss), not the copied values
        vp.put("vehicle_altitude_gain_consumption_wh_per_m",ModelContracts.altitudeGainWhPerM(ModelContracts.MASS_KG,ModelContracts.DRIVE_LOSS));
        vp.put("vehicle_altitude_loss_consumption_wh_per_m",ModelContracts.altitudeLossWhPerM(ModelContracts.MASS_KG,ModelContracts.DRIVE_LOSS));
        consumptionBase=co.toString();bounded(consumptionBase);consumption=consumptionBase;
        JSONArray values=vp.getJSONArray("vehicle_consumption_values_wh_per_m");bundledConsumption=new double[values.length()];
        for(int i=0;i<values.length();i++)bundledConsumption[i]=values.getDouble(i);
        JSONArray wph=cp.getJSONArray("energy_w_per_h");wPerHReference=new double[wph.length()];
        for(int i=0;i<wph.length();i++)wPerHReference[i]=wph.getDouble(i);
        efficiency=cp.getDouble("efficiency_factor");
        overrideWh=batteryCapacityOverrideWh;
        double aux=co.getJSONObject("vehicle_parameters").getDouble("vehicle_auxiliary_power_w");
        if(Double.isNaN(aux) || Double.isInfinite(aux) || aux<0 || aux>30000)throw new IllegalArgumentException("auxiliary default");
        auxiliaryAverage=new AuxiliaryAverage((int)Math.round(aux));
        if(batteryCapacityOverrideWh!=0)resolveOverride(batteryCapacityOverrideWh);
    }
    static int selectCapacity(JSONObject profiles,int reported) throws Exception {
        JSONArray names=profiles.names();if(names==null || names.length()==0)throw new IOException("no capacity profiles");
        int best=0,bestDifference=Integer.MAX_VALUE;boolean tied=false;
        for(int i=0;i<names.length();i++){
            int candidate=Integer.parseInt(names.getString(i));int difference=Math.abs(candidate-reported);
            if(difference<bestDifference){best=candidate;bestDifference=difference;tied=false;}
            else if(difference==bestDifference)tied=true;
        }
        if(tied || bestDifference>CAPACITY_TOLERANCE_WH)throw new IOException("unexpected BMS energy capacity: reported="+reported+" Wh, nearest profile="+best+" Wh, difference="+bestDifference+" Wh, tolerance="+CAPACITY_TOLERANCE_WH+" Wh, supported="+names+(tied?", ambiguous tie":""));
        return best;
    }
    static String selectCharging(JSONObject profiles,int capacity) throws Exception {
        JSONObject selected=profiles.optJSONObject(String.valueOf(capacity));
        if(selected==null)throw new IOException("unsupported BMS_EVENERGYCAPA capacity_wh="+capacity+" supported="+profiles.names());
        if(selected.getInt("maximum_energy_wh")!=capacity)throw new IOException("capacity profile mismatch");
        JSONObject contract=selected.getJSONObject("charging_contract"),values=contract.getJSONObject("vehicle_parameters");
        if(contract.getInt("model_id")!=12582922 || values.getJSONArray("vehicle_energy_axis_wh").getInt(10)!=capacity)throw new IOException("invalid capacity profile "+capacity);
        String encoded=contract.toString();bounded(encoded);return encoded;
    }
    /** the bundled profile nearest to this capacity; of two as near, the smaller */
    static int nearestCapacity(JSONObject profiles,int reported) throws Exception {
        JSONArray names=profiles.names();if(names==null || names.length()==0)throw new IOException("no capacity profiles");
        int best=0;
        for(int i=0;i<names.length();i++){int c=Integer.parseInt(names.getString(i)),d=Math.abs(c-reported)-Math.abs(best-reported);if(best==0 || d<0 || d==0 && c<best)best=c;}
        return best;
    }
    /**
     * The charging contract for a capacity no bundled profile has: the nearest one's powers at the
     * same share of the battery, over this capacity's energies (as the bundled variants were made
     * from the 77.4 kWh reference).
     */
    String estimatedCharging(int nearest,int capacity) throws Exception {
        JSONObject v=new JSONObject(selectCharging(capacityProfiles,nearest)).getJSONObject("vehicle_parameters");
        JSONArray e=v.getJSONArray("vehicle_energy_axis_wh"),w=v.getJSONArray("vehicle_charge_axis_w");StringBuilder curve=new StringBuilder();
        for(int i=0;i<e.length();i++)curve.append(i==0?"":" ").append(Math.round((double)e.getInt(i)*capacity/nearest)).append(':').append(w.getInt(i));
        String generated=ModelContracts.charging(capacity,curve.toString(),wPerHReference,REFERENCE_WH,efficiency);bounded(generated);return generated;
    }
    /**
     * No bundled profile within CAPACITY_TOLERANCE_WH of what the BMS reports. Without one Apple
     * Maps got nothing at all, so the nearest is scaled to the reported capacity, which is the one
     * sent. Only a plausible capacity, read ESTIMATE_POLLS polls running (a value from just after
     * start would stay for the drive); until then, and for the rest, this throws as before.
     */
    private void estimateBattery(int reported,IOException unmatched) throws Exception {
        if(reported<ESTIMATE_MIN_WH || reported>ESTIMATE_MAX_WH)throw unmatched;
        if(reported==unmatchedWh)unmatchedPolls++;else {unmatchedWh=reported;unmatchedPolls=1;}
        if(unmatchedPolls<ESTIMATE_POLLS)throw unmatched;
        int nearest=nearestCapacity(capacityProfiles,reported);
        charging=estimatedCharging(nearest,reported);maxWh=reported;
        batterySource="bms_evenergycapa_reported_"+reported+"_estimated_from_"+nearest;
        batterySelectionEvent="battery profile estimated: source=BMS reported="+reported+" Wh, which no bundled profile matches (nearest="+nearest+" Wh, scaled to it), supported="+capacityProfiles.names();
    }
    private void resolveBattery(int reported) throws Exception {
        try {selectCapacity(capacityProfiles,reported);}catch(IOException unmatched){estimateBattery(reported,unmatched);return;}
        int selected=selectCapacity(capacityProfiles,reported),difference=Math.abs(selected-reported);
        charging=selectCharging(capacityProfiles,selected);maxWh=selected;
        batterySource="bms_evenergycapa_reported_"+reported+"_profile_"+selected+"_difference_"+difference;
        batterySelectionEvent="battery profile selected: source=BMS reported="+reported+" Wh, profile="+selected+" Wh, difference="+difference+" Wh";
    }
    /** the owner's capacity; one this car has no profile for (another model's) is left out, and logged: automatic */
    private void resolveOverride(int selected) throws Exception {
        if(capacityProfiles.optJSONObject(String.valueOf(selected))==null){
            overrideWh=0;
            settingNotUsedEvent="battery capacity setting not used: no "+selected+" Wh profile for this car (supported="+capacityProfiles.names()+"), automatic instead";
            return;
        }
        charging=selectCharging(capacityProfiles,selected);
        maxWh=selected;batterySource="settings_override_profile_"+selected;
        batterySelectionEvent="battery profile selected: source=settings override, profile="+selected+" Wh";
    }
    /**
     * The Android Auto half's learned capacity and DC curve (RelayState), read when a
     * CarPlay session starts and kept for it, so Maps doesn't re-plan for them mid-route
     * (a relay that doesn't answer yet is asked again until it does: refresh).
     * Used unless the owner chose a capacity (battery_capacity_wh_override): the charging
     * contract is generated from them (ModelContracts.charging) instead of a bundled
     * variant, and the current energy is the BMS available energy. Nothing usable read:
     * what was in use stays (the bundled profiles at first). Returns whether it's in use.
     */
    public synchronized boolean useLearned(RelayState.Learned learned){
        if(overrideWh!=0){batterySettled=true;return learnedWh>0;}
        if(learned==null)return learnedWh>0;
        int cap=ModelContracts.capacity(learned.capacity);
        if(cap==0 || learned.dcCurve==null){batterySettled|=learned.answered;return learnedWh>0;}
        String generated;
        try {generated=ModelContracts.charging(cap,learned.dcCurve,wPerHReference,REFERENCE_WH,efficiency);bounded(generated);}
        catch(Exception bad){   // asked again at the next poll (the two may have been read around a change); logged once
            String why="learned values not used: "+bad.getMessage();
            if(!why.equals(learnedRefused))batterySelectionEvent=why;
            learnedRefused=why;return learnedWh>0;
        }
        batterySettled=true;learnedRefused=null;
        boolean changed=cap!=learnedWh || !generated.equals(charging);
        charging=generated;maxWh=cap;learnedWh=cap;batterySource="learned_capacity_"+cap;
        if(changed)batterySelectionEvent="battery from the Android Auto half's model: learned capacity="+cap+" Wh, DC curve "+learned.dcCurve;
        return true;
    }
    static final int REFERENCE_WH=77400;
    /** The iPhone asks for the status: before the worker for it starts, so an earlier one still waiting for the relay changes nothing any more. */
    synchronized void newSession(long id){session=id;}
    /**
     * The iPhone asks for the status (each time it does, not only once per connection): the learned
     * values (useLearned, useConsumption), and no old auxiliary samples. A relay that says nothing
     * usable about the consumption now: the profile's own until it does (refresh), not the last
     * session's, whose factor may be below 1. An earlier session's (id) answer: dropped.
     */
    public synchronized boolean startSession(long id,RelayState.Learned learned){
        if(id!=session)return learnedWh>0;
        long now=now();auxiliaryAverage.restartIfStale(now);
        sessionAt=now;consumptionAskedAt=now;factorSet=false;coldSet=false;coldMoved=false;batterySettled=false;
        if(learned!=null)useConsumption(learned.consumption);
        if(!factorSet)profileConsumption();
        return useLearned(learned);
    }
    boolean wantsConsumption(){return learnedConsumption;}
    /**
     * Before each later poll: asks the relay for what it couldn't say when the session started
     * (the unit may still have been booting), until it has, and for the cold. An answer that comes
     * once the next session began (id isn't it any more) is dropped.
     */
    public void refresh(long id,RelayState.Transport relay){
        boolean battery,cold;long now=now();
        synchronized(this){
            if(id!=session)return;
            battery=!batterySettled;
            cold=learnedConsumption && (!factorSet || now-sessionAt<=COLD_FREE_NS || now-consumptionAskedAt>=COLD_ASK_NS);
            if(cold)consumptionAskedAt=now;
        }
        // outside the lock: a relay that hangs must not hold it
        RelayState.Learned learned=battery?RelayState.read(relay,cold):null;
        String value=battery?learned.consumption:cold?RelayState.get(relay,"consumption"):null;
        synchronized(this){if(id!=session)return;if(battery)useLearned(learned);useConsumption(value);}
    }
    /**
     * What the Android Auto half says about this car's consumption (ModelContracts.parseConsumption):
     * the ten values times the factor for what it learned, plus the cold. The factor is the
     * session's; the cold moves by the rules at COLD_STEP_WH_PER_KM. A value without a temperature
     * (Google's app has read none since it started) leaves the cold as it is, but one that has been
     * in use since the session started may then be the last drive's: the next temperature is taken
     * as the session's first, however late. A value that can't be right changes nothing, and is
     * logged once.
     */
    synchronized void useConsumption(String value){
        if(!learnedConsumption || value==null)return;
        try {
            double[] v=ModelContracts.parseConsumption(value);long now=now();
            double factor=factorSet?consumptionFactor:ModelContracts.consumptionFactor(v[0],(int)v[1],bundledConsumption),cold=coldWhPerKm;
            String from=factorSet?factorFrom:v[1]>0?(int)v[1]+" highway stretches, "+v[0]+" Wh/km at 100 to 140 km/h":"nothing learned yet";
            boolean temperature=!Double.isNaN(v[3]),free=false;
            // the cold may be the last drive's, and what replaces it is today's: that is the free change
            if(!temperature && coldSet && !coldMoved){coldSet=false;coldMoved=true;}
            if(temperature){
                double change=Math.abs(v[2]-cold);
                free=coldSet && !coldMoved && change>0 && now-sessionAt<=COLD_FREE_NS;
                if(!coldSet || free || change>=COLD_STEP_WH_PER_KM && now-coldAt>=COLD_HOLD_NS)cold=v[2];
            }
            boolean moved=cold!=coldWhPerKm;
            if(factor!=consumptionFactor || moved){
                consumption=consumption(factor,cold);
                consumptionEvent="consumption: the profile's x "+Math.round(factor*1000)/1000.0+" ("+from+"), cold +"+cold+" Wh/km"+(Double.isNaN(v[3])?"":" at "+Math.round(v[3])+" C");
            }
            if(moved || temperature && !coldSet)coldAt=now;
            coldMoved|=free;coldSet|=temperature;factorSet=true;factorFrom=from;consumptionFactor=factor;coldWhPerKm=cold;consumptionRefused=null;
        } catch(Exception bad){
            String why="learned consumption not used: "+bad.getMessage();
            if(!why.equals(consumptionRefused))consumptionEvent=why;
            consumptionRefused=why;
        }
    }
    private void profileConsumption(){
        if(consumptionFactor==1 && coldWhPerKm==0)return;
        consumption=consumptionBase;consumptionFactor=1;coldWhPerKm=0;
        if(consumptionEvent==null)consumptionEvent="consumption: the profile's, until the relay service says what this car has learned";
    }
    /** the contract with this factor and cold; with neither, the profile's own string */
    private String consumption(double factor,double cold) throws Exception {
        if(factor==1 && cold==0)return consumptionBase;
        JSONObject co=new JSONObject(consumptionBase);JSONArray values=new JSONArray();
        for(double v:ModelContracts.consumptionValues(bundledConsumption,factor,cold))values.put(v);
        co.getJSONObject("vehicle_parameters").put("vehicle_consumption_values_wh_per_m",values);
        String s=co.toString();bounded(s);return s;
    }
    synchronized double consumptionFactor(){return consumptionFactor;}
    synchronized double coldWhPerKm(){return coldWhPerKm;}
    synchronized String chargingContract(){return charging;}
    synchronized String consumptionContract(){return consumption;}
    String batterySelection(){return maxWh==0?"automatic_bms":batterySource;}
    /** the next line to log about the battery and the consumption, once each (a setting left out first), or null */
    synchronized String takeBatterySelectionEvent(){
        String event=settingNotUsedEvent;
        if(event!=null){settingNotUsedEvent=null;return event;}
        event=batterySelectionEvent;
        if(event!=null){batterySelectionEvent=null;return event;}
        event=consumptionEvent;consumptionEvent=null;return event;
    }
    /** since boot, the unit's sleep included, so the last drive's samples are old after one; the host test sets it */
    long now(){return android.os.SystemClock.elapsedRealtimeNanos();}
    public static String readFile(String path) throws Exception {
        InputStream in=new FileInputStream(path);
        try {ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[4096];int n;
            while((n=in.read(b))!=-1){if(out.size()+n>32768)throw new IOException("file too large");out.write(b,0,n);}
            return new String(out.toByteArray(),"UTF-8");
        } finally {in.close();}
    }
    private static byte[] bounded(String value) throws Exception {
        byte[] b=value.getBytes("UTF-8");if(b.length==0 || b.length>=8192 || value.indexOf(0)>=0)throw new IllegalArgumentException("contract length/NUL");return b;
    }
    int hev(int transaction,Integer flag) throws Exception {
        Class<?> pc=Class.forName("android.os.Parcel"),ib=Class.forName("android.os.IBinder");
        if(binder==null)binder=Class.forName("android.os.ServiceManager").getMethod("getService",String.class).invoke(null,"com.hkmc.micom.hev");
        if(binder==null)throw new IOException("HEV unavailable");
        Object data=pc.getMethod("obtain").invoke(null),reply=pc.getMethod("obtain").invoke(null);
        try {
            pc.getMethod("writeInterfaceToken",String.class).invoke(data,"com.hkmc.hev.IHEVService");
            if(flag!=null)pc.getMethod("writeInt",int.class).invoke(data,flag);
            if(!Boolean.TRUE.equals(ib.getMethod("transact",int.class,pc,pc,int.class).invoke(binder,transaction,data,reply,0)))throw new IOException("HEV refused");
            pc.getMethod("readException").invoke(reply);return ((Integer)pc.getMethod("readInt").invoke(reply)).intValue();
        } finally {pc.getMethod("recycle").invoke(data);pc.getMethod("recycle").invoke(reply);}
    }
    static int auxiliary(int c,int e,int b,int h){
        if(c<0 || c>=65535 || e<0 || e>=255 || b<0 || b>=255 || h<0 || h>=255)throw new IllegalArgumentException("auxiliary raw");
        int w=c*20+e*10+b*20+h*100;if(w>30000)throw new IllegalArgumentException("auxiliary watts");return w;
    }
    /** Match Hyundai's EV app: DISPLAY_SOC is shown as a floored whole percent. */
    static int displayedSoc(double percent){
        if(Double.isNaN(percent) || Double.isInfinite(percent) || percent<0 || percent>100)throw new IllegalArgumentException("SOC bounds");
        return (int)Math.floor(percent);
    }
    /** the display's battery % and range (HSCAN) */
    Object[] display() throws Exception {
        if(adapter==null){
            ClassLoader parent=(ClassLoader)service.getClass().getMethod("getClassLoader").invoke(service);
            ClassLoader hcan=(ClassLoader)Class.forName("dalvik.system.PathClassLoader").getConstructor(String.class,ClassLoader.class).newInstance("/system/framework/com.hkmc.ext.hcan.jar",parent);
            Class<?> cls=hcan.loadClass("com.hkmc.telematics.hscan.tm_interface.TM_HSCANAdapter");
            adapter=cls.getMethod("getDefaultAdapter",Class.forName("android.content.Context")).invoke(null,service);
        }
        return new Object[]{adapter.getClass().getMethod("remainBatteryPercentage").invoke(adapter),
            adapter.getClass().getMethod("ableDriveDistance",byte.class).invoke(adapter,Byte.valueOf((byte)0))};
    }
    public synchronized Snapshot poll() throws Exception {
        Double soc=null;Integer range=null,auxiliarySample=null,availableWh=null;long sampledNs=0;
        try {
            Object[] shown=display();Object s=shown[0],r=shown[1];
            if(!(s instanceof Number) || !(r instanceof Integer))throw new IOException("HSCAN types");
            double pct=((Number)s).doubleValue();int km=((Integer)r).intValue();
            if(km<0 || km>=2000)throw new IOException("HSCAN bounds");
            soc=Double.valueOf(displayedSoc(pct));range=Integer.valueOf(km);sampledNs=now();
        } catch(Exception failure){adapter=null;}
        Exception capacityFailure=null;
        try {
            if(hev(27,null)!=2)throw new IOException("CAN generation");
            if(maxWh==0){int raw=hev(3,0x35);long wh=(long)raw*2L;if(wh<10000 || wh>200000)throw new IOException("unexpected BMS energy capacity: raw="+raw+", reported="+wh+" Wh");resolveBattery((int)wh);}
            // each on its own: one invalid auxiliary value (a unit not sent) costs that sample, not the energy
            try {auxiliarySample=Integer.valueOf(auxiliary(hev(3,0x4f),hev(3,0x24),hev(3,0x33),hev(3,0x43)));}
            catch(IllegalArgumentException invalid){auxiliarySample=null;}
            catch(Exception unreadable){auxiliarySample=null;binder=null;}
            // the BMS available energy (learned capacity in use): unreadable, SOC x capacity as before
            if(learnedWh>0){try {int wh=ModelContracts.availableWh(hev(3,0x31),maxWh);availableWh=wh<0?null:Integer.valueOf(wh);}catch(Exception noEnergy){availableWh=null;}}
        } catch(Exception failure){binder=null;capacityFailure=failure;}
        if(maxWh==0)throw new IOException(capacityFailure==null?"BMS energy capacity unavailable":capacityFailure.getMessage());
        long now=now();if(!fresh(sampledNs,now)){soc=null;range=null;}
        int publishedAuxiliary=auxiliaryAverage.update(auxiliarySample,now);
        return encode(minWh,maxWh,charging,consumption,soc,range,Integer.valueOf(publishedAuxiliary),auxiliaryAverage.hasAverage(),batterySource,availableWh);
    }
    static boolean fresh(long sampled,long now){long age=now-sampled;return sampled!=0 && age>=0 && age<=15000000000L;}
    static Snapshot encode(int min,int max,String ch,String co,Double percent,Integer range,Integer aux,boolean liveAux) throws Exception {
        return encode(min,max,ch,co,percent,range,aux,liveAux,"test");
    }
    static Snapshot encode(int min,int max,String ch,String co,Double percent,Integer range,Integer aux,boolean liveAux,String batterySource) throws Exception {
        return encode(min,max,ch,co,percent,range,aux,liveAux,batterySource,null);
    }
    /** energyWh: the BMS available energy (learned capacity in use), else null: SOC x capacity */
    static Snapshot encode(int min,int max,String ch,String co,Double percent,Integer range,Integer aux,boolean liveAux,String batterySource,Integer energyWh) throws Exception {
        int[] values={min,max,0,0,0,0,0,0,0};
        if(percent!=null && range!=null){
            double p=percent.doubleValue();int r=range.intValue();
            if(Double.isNaN(p) || Double.isInfinite(p) || p<0 || p>100 || r<0 || r>=2000)throw new IllegalArgumentException("sample");
            int soc=(int)Math.round(p*1000.0);values[2]=energyWh!=null?Math.max(min,Math.min(max,energyWh.intValue())):(int)(((long)max*soc+50000L)/100000L);values[3]=soc;values[4]=r;values[5]=soc<=20000?1:0;values[7]=1;
            if(soc>0){long full=Math.round((double)r*100000.0/soc);if(full>=r && full<2000){values[6]=(int)full;values[8]=1;}}
        }
        JSONObject consumption=new JSONObject(co);
        if(aux!=null){if(aux.intValue()<0 || aux.intValue()>30000)throw new IllegalArgumentException("auxiliary watts");consumption.getJSONObject("vehicle_parameters").put("vehicle_auxiliary_power_w",aux.doubleValue());}
        return new Snapshot(values,bounded(ch),bounded(consumption.toString()),aux==null?"profile_default":liveAux?"one_minute_average":"profile_default",consumption.getJSONObject("vehicle_parameters").getDouble("vehicle_auxiliary_power_w"),batterySource);
    }
}
