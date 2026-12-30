package org.egmp.carplay.ev;
// SPDX-License-Identifier: GPL-3.0-or-later
import java.lang.reflect.Field;
import hmgapi.hook.*;
/**
 * Offers route guidance to the iPhone, which sends Apple Maps' route only then: the iAP2
 * service's own check offers it only on cars whose stepofspec is 999 or more (US/Canada: 105).
 * EvRouting installs it in com.tcc.iap2server when precond_carplay isn't "off". Phone
 * Turn-by-Turn sets the same flag to the same value, so either may come first, or be missing.
 *
 * The service checks inside its onCreate and builds what it tells the phone right after;
 * NextStop can change its pointers only once onCreate is done. So a refusal there comes too
 * late: the phone is then offered route guidance that nobody here reads, and the stock apps
 * may get its updates. What the cluster makes of that without Phone Turn-by-Turn is a step of
 * the car test. The flag stays until the service's process starts again, also when the mod is
 * turned off. Only what StartGuard holds back is known in time, and then nothing is offered.
 */
final class GuidanceOffer {
    static final String CHECK="iap2.init_info.check_supports_features",FLAG="iap2.init_info.route_guidance";
    private GuidanceOffer() {}
    static void install(final ModContext mod,final LoadedApp app) throws Throwable {
        for(String id:new String[]{CHECK,FLAG})if(!Points.has(id)){mod.error("CarPlayEV: missing hook map "+id+"; route guidance not offered",null);return;}
        final String mode=EvRouting.nextStopMode(mod.settingString("precond_carplay","off"));
        EvRouting.observe(mod,app.classLoader,CHECK,new MethodHook(){
            protected void afterHookedMethod(Param p) throws Throwable {
                if(p.hasThrowable() || !mod.enabled())return;
                try {
                    // in NextStop's loader (ModContext.appPart), as EvRouting reaches AppProvider
                    if((Boolean)mod.appPart(app,"org.egmp.carplay.ev.app.StartGuard").getMethod("held",ModContext.class,LoadedApp.class,String.class).invoke(null,mod,app,mode))
                        {mod.log("CarPlayEV: route guidance not offered, as the next stop won't be read");return;}
                    if(offer(Points.field(app.classLoader,FLAG)))mod.log("CarPlayEV: route guidance offered to the iPhone");
                }
                catch(Throwable e){mod.error("CarPlayEV: route guidance not offered",e);}
            }
        });
    }
    /** true: it wasn't offered yet */
    static boolean offer(Field flag) throws IllegalAccessException {
        if(flag.getInt(null)!=0)return false;
        flag.setInt(null,1);
        return true;
    }
}
