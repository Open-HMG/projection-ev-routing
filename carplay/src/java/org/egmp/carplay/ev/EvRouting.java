package org.egmp.carplay.ev;
// SPDX-License-Identifier: GPL-3.0-or-later
import java.io.File;
import hmgapi.hook.*;
import hmgapi.mods.wireless.api.CarPlayIdentification;
import org.json.*;
/** EV routing provider for HMG-API beta6 and newer. */
public final class EvRouting extends ModEntry {
    private static final String SESSION_MD5="fc7cb675b46a44bd893a1edc054c5e71";
    private String profile;
    private boolean librariesMatch;
    private String sessionMd5;
    private ModContext runningMod;
    private Class<?> part;
    private CarPlayIdentification identityApi;
    private CarPlayIdentification.VehicleIdentity identityContribution;
    /** the same with the plugs of setPlugs, null when Plugs has none for them: the profile's then */
    private CarPlayIdentification.VehicleIdentity plugsContribution;
    private int batteryCapacityOverrideWh;
    private int[] aaConnectors;
    /** precond_carplay: "off", "watch" or "on" (NextStop, GuidanceOffer) */
    private String nextStop="off";
    private boolean learnedConsumption=true;
    /**
     * The car's plugs as Android Auto numbers them (EvConnectorType), from the combined mod
     * (HmgApiEntry), before zygoteInit. Never called in the CarPlay mod on its own, which
     * tells the iPhone its profile's plugs.
     */
    public void setPlugs(int[] aaConnectors){this.aaConnectors=aaConnectors==null?null:aaConnectors.clone();}
    public void zygoteInit(ModContext mod) throws Throwable {
        sessionMd5=ModContext.md5("/system/lib/libiap2session.so");
        librariesMatch=SESSION_MD5.equals(sessionMd5);
        // Read before dropping root: app processes cannot traverse the mod folder.
        File f=new File("/system/etc/carplay.ev-routing/profile.json");
        java.io.InputStream in=new java.io.FileInputStream(f);
        try {java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream();byte[] b=new byte[4096];int n;
            while((n=in.read(b))!=-1){if(out.size()+n>32768)throw new java.io.IOException("profile too large");out.write(b,0,n);}profile=new String(out.toByteArray(),"UTF-8");
        } finally {in.close();}
        identityApi=identityApi(mod);
        identityContribution=vehicleIdentity(new JSONObject(profile),null);
        plugsContribution=plugsIdentity(mod,new JSONObject(profile));
        batteryCapacityOverrideWh=batteryCapacityOverride(mod);
        mod.log("CarPlayEV battery_capacity_setting="+(batteryCapacityOverrideWh==0?"automatic_bms":batteryCapacityOverrideWh+"_wh_override"));
        // both are the combined mod's settings; the CarPlay mod on its own has neither
        nextStop=nextStopMode(mod.settingString("precond_carplay","off"));
        learnedConsumption=mod.settingBoolean("carplay_learned_consumption",false);
        if(identityApi!=null)registerVehicle(mod);
    }
    static String nextStopMode(String setting){return "on".equals(setting) || "watch".equals(setting)?setting:"off";}
    private void registerVehicle(ModContext mod) {
        if(plugsContribution!=null)try{identityApi.registerVehicle(mod.id,plugsContribution);return;}
        catch(RuntimeException refused){mod.error("CarPlayEV: the car's plugs were refused, the profile's instead",refused);plugsContribution=null;}
        identityApi.registerVehicle(mod.id,identityContribution);
    }
    private static int batteryCapacityOverride(ModContext mod) {
        String value=mod.settingString("battery_capacity_wh_override","auto");
        if(value==null || "auto".equals(value))return 0;
        try {int wh=Integer.parseInt(value);if(wh>0)return wh;}catch(NumberFormatException ignored){}
        mod.error("CarPlayEV: battery_capacity_wh_override="+value+" isn't a capacity, automatic instead",null);
        return 0;
    }
    /** the mods that publish the CarPlay identification API, in the order asked: CarPlay Identity,
     *  then Wireless 2.2 or a 3.0 beta (which have it built in; the two conflict, so at most one is loaded) */
    static final String[] IDENTITY_PROVIDERS={"carplay-identity","wireless-carplay-aa"};
    private static CarPlayIdentification identityApi(ModContext mod) {
        for(String provider:IDENTITY_PROVIDERS){
            Object published;
            try{published=mod.use(provider,CarPlayIdentification.SERVICE);}
            catch(RuntimeException e){published=null;}   // listed but not loaded (an optional requirement)
            if(published instanceof CarPlayIdentification){
                mod.log("CarPlayEV: CarPlay identification from "+provider);
                return (CarPlayIdentification)published;
            }
        }
        mod.log("CarPlayEV: neither carplay-identity nor wireless-carplay-aa published "+CarPlayIdentification.SERVICE
            +"; continuing without the vehicle identity contribution");
        return null;
    }
    /** the identity with setPlugs' plugs, or null for the profile's: none given, none Plugs knows, or anything wrong */
    private CarPlayIdentification.VehicleIdentity plugsIdentity(ModContext mod,JSONObject profile) {
        if(aaConnectors==null)return null;
        try {
            // read as it runs: javac copies the constant of the API it compiles against
            int[] kinds=Plugs.apple(aaConnectors,CarPlayIdentification.class.getField("API_VERSION").getInt(null));
            return kinds==null?null:vehicleIdentity(profile,kinds);
        } catch(Throwable e){mod.error("CarPlayEV: the car's plugs aren't used, the profile's instead",e);return null;}
    }
    /** The AC connector types: J1772, and in API 3 Type 2, GB/T AC and NACS AC (API 2 has no type above 2). */
    static boolean ac(int kind){return kind==2 || kind==4 || kind==6 || kind==8;}
    /** kinds: the identification API's connector types, each with the profile's DC or AC power; null: the profile's own */
    private static CarPlayIdentification.VehicleIdentity vehicleIdentity(JSONObject profile,int[] kinds) throws Exception {
        String name=profile.getJSONObject("vehicle").getString("display_name");
        JSONArray source=profile.getJSONArray("connectors");
        CarPlayIdentification.Connector[] connectors=new CarPlayIdentification.Connector[source.length()];
        int dcW=0,acW=0;
        for(int i=0;i<source.length();i++){
            JSONObject connector=source.getJSONObject(i);String type=connector.getString("type");
            int kind;
            if("ccs1".equals(type) || "ccs2".equals(type))kind=CarPlayIdentification.VehicleIdentity.CONNECTOR_CCS;
            else if("j1772".equals(type) || "type2".equals(type))kind=CarPlayIdentification.VehicleIdentity.CONNECTOR_AC;
            else if("chademo".equals(type))kind=CarPlayIdentification.VehicleIdentity.CONNECTOR_CHADEMO;
            else throw new IllegalArgumentException("unsupported CarPlay connector type "+type);
            int watts=connector.getInt("maximum_power_w");
            connectors[i]=new CarPlayIdentification.Connector(kind,watts);
            if(kind==CarPlayIdentification.VehicleIdentity.CONNECTOR_AC)acW=watts;else dcW=watts;
        }
        if(kinds!=null){
            connectors=new CarPlayIdentification.Connector[kinds.length];
            for(int i=0;i<kinds.length;i++)connectors[i]=new CarPlayIdentification.Connector(kinds[i],ac(kinds[i])?acW:dcW);
        }
        return new CarPlayIdentification.VehicleIdentity(name,CarPlayIdentification.VehicleIdentity.ENGINE_ELECTRIC,connectors);
    }
    public void appLoaded(final ModContext mod,final LoadedApp app) throws Throwable {
        if(!"com.tcc.iap2server".equals(app.packageName))return;
        if(!librariesMatch){mod.error("CarPlayEV: native hash mismatch; EV routing inactive"
            +" libiap2session.so_expected="+SESSION_MD5
            +" libiap2session.so_actual="+(sessionMd5==null?"unavailable":sessionMd5)
            +" libiap2session.so_status="+(SESSION_MD5.equals(sessionMd5)?"match":"MISMATCH"),null);return;}
        String[] points={"iap2.service.on_create","iap2.service.on_destroy","iap2.service.on_bind","iap2.service.native_handle","iap2.service.native_lock"};
        for(String id:points)if(!Points.has(id)){mod.error("CarPlayEV: missing hook map "+id+"; inactive",null);return;}
        if(!"off".equals(nextStop))try{GuidanceOffer.install(mod,app);}catch(Throwable e){mod.error("CarPlayEV: route guidance not offered",e);}
        runningMod=mod;part=mod.appPart(app,"org.egmp.carplay.ev.app.AppProvider");
        observe(mod,app.classLoader,"iap2.service.on_create",new MethodHook(){
            protected void afterHookedMethod(Param p) throws Throwable {
                if(p.hasThrowable() || !mod.enabled())return;
                // All native calls must resolve in the app-part loader.
                Class<?> bridge=mod.appPart(app,"org.egmp.carplay.ev.app.NativeBridge");
                bridge.getMethod("load",String.class).invoke(null,"/system/lib/libcarplayev.so");
                part.getMethod("start",ModContext.class,LoadedApp.class,Object.class,String.class,int.class,boolean.class,String.class)
                    .invoke(null,mod,app,p.thisObject,profile,Integer.valueOf(batteryCapacityOverrideWh),Boolean.valueOf(learnedConsumption),nextStop);
            }
        });
        observe(mod,app.classLoader,"iap2.service.on_destroy",new MethodHook(){
            protected void beforeHookedMethod(Param p) throws Throwable {stop();}
        });
    }
    /**
     * An observe hook on an iAP2 point: through mod.hook where mod.json declares it (the
     * CarPlay mod), else on the point's method directly. The combined mod (egmp-aa-ev)
     * doesn't declare the iAP2 points: HMG-API keeps all of a mod's hooks off on a car whose
     * map lacks one declared point, and the Korean EV6's lacks iap2.service.on_destroy, which
     * would take the Android Auto half's hooks with it. Points.has() above has checked them.
     */
    static void observe(ModContext mod,ClassLoader cl,String point,MethodHook hook) throws Throwable {
        try {mod.hook(cl,point,hook);}
        catch(IllegalStateException undeclared){Bridge.hookMethod(Points.method(cl,point),hook);}
    }
    private void stop() throws Throwable {if(part!=null)part.getMethod("stop").invoke(null);}
    public void onEnabled(ModContext mod,boolean enabled) throws Throwable {
        if(enabled){
            if(identityApi!=null && identityContribution!=null)
                registerVehicle(mod);
        }else{
            if(identityApi!=null)identityApi.removeVehicle(mod.id);
            if(runningMod==mod)stop();
        }
        // Re-enable requires service restart so a new stock listener can register.
    }
}
