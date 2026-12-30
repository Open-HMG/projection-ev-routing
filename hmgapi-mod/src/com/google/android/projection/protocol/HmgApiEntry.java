package com.google.android.projection.protocol;

import java.lang.reflect.Method;

import hmgapi.hook.LoadedApp;
import hmgapi.hook.MethodHook;
import hmgapi.hook.ModContext;
import hmgapi.hook.ModEntry;
import hmgapi.hook.Points;

/**
 * egmp-aa-ev as an HMG-API mod: what the NEMESIS build did by editing GPM's
 * smali (tools/patch_gpm_smali.py), done with HMG-API's hook points, its
 * Android Auto settings and an in-memory library patch. GPM's files stay stock.
 *
 *   NEMESIS build (smali edit)                    HMG-API mod
 *   init(): fuel {10}, connectors {4, 1}          mod.json projection aa_fuel_types,
 *                                                 aa_ev_connectors (HMG-API's own)
 *   init(): nativeRegisterSensor(23)              gpm.sensor_source.init (change):
 *                                                 23 added to the offered sensors,
 *                                                 only with the library patch in place
 *   init(): EvModelSender.start(this)             gpm.sensor_source.init (after)
 *   shutdown(): EvModelSender.stop()              gpm.receiver.destroy,
 *                                                 gpm.receiver_service.disconnected
 *   sendRawMessage -> nativeReportDiagnosticsData the same native method, by name
 *   GpmNaviTBTManager.<init> -> Precond           gpm.sensor_source.init
 *   onNextTurn NAVDUMP -> Precond.onNavDump       gpm.navigation_status.next_turn,
 *                                                 event 33 (the Wireless mod's
 *                                                 library patch makes these)
 *   onStatus -> Precond.onNavStatus               gpm.navigation_status.status
 *   destroy -> Precond.stop                       the two session-end points
 *   StartReceiver/GalReceiverService -> EvDriveLog GPM's process starting (here)
 *   library file delta (patch_library.py)         hooks.native recipe
 *   persist.gpm.ev.off                            the mod's switch and settings
 *   (new) battery level, range, odometer          gpm.sensor_source.init: sensors 6 and 5
 *                                                 offered, LiveData sends them
 *
 * Settings (settings.json): energy_model, preconditioning, model_learning, ev_log, ev_log_usb_only, live_data, and the
 * preconditioning thresholds precond_min_kw, precond_window_min,
 * precond_arrival_m, precond_max_starts (PrecondCore.Config). The thresholds
 * apply at once (HMG-API hands every running app a saved change); turning the
 * model or preconditioning off stops them at once; the rest applies when GPM
 * restarts.
 */
public final class HmgApiEntry extends ModEntry {
    static final String GPM = "com.google.android.projection.sink";
    /** the Wireless mod's library hands Maps' route messages over as this event */
    static final int EV_NAV_DUMP = 33;

    static volatile ModContext sMod;

    static boolean on(String key) {
        ModContext m = sMod;
        return m == null || (m.enabled() && m.settingBoolean(key, true));
    }

    static boolean evLogOn() {
        return on("ev_log");
    }

    /** EV logs on, and only to a USB drive: nothing is written to the head unit (ev_log_usb_only, off by default) */
    static boolean evLogUsbOnly() {
        ModContext m = sMod;
        return m != null && m.enabled() && m.settingBoolean("ev_log", true) && m.settingBoolean("ev_log_usb_only", false);
    }

    /** the logger runs for the log, and for RoadLearn and ChargeLearn, which learn from its rows */
    static boolean evRowsOn() {
        return evLogOn() || on("model_learning");
    }

    /** Start the row logger with where its rows go by the settings; nothing when neither the log nor learning is on. */
    static void startEvRows() {
        try {
            if (!evRowsOn()) {
                return;
            }
            EvDriveLog.setOutput(evLogOutput());
            EvDriveLog.start();
        } catch (Throwable t) {
            // never disturb GPM
        }
    }

    static int evLogOutput() {
        return evLogOutput(evLogOn(), evLogUsbOnly());
    }

    /** log off: the rows only feed the learning; USB only: to the drive through the offload service; else files */
    static int evLogOutput(boolean log, boolean usbOnly) {
        return !log ? EvDriveLog.OUT_NONE : usbOnly ? EvDriveLog.OUT_USB : EvDriveLog.OUT_FILE;
    }

    /** this Android Auto session's EvCar.notAnEvWeFit() == null (set when GPM's sensors start) */
    static volatile boolean sEvFits;
    private static String sNotEvLogged;

    /**
     * Whether this car is an EV the energy model fits (EvCar.notAnEvWeFit), logged when
     * the answer changes. Off: no sensor 23 and no live battery %, so Maps gets nothing
     * that could be wrong for the car; preconditioning and the logs aren't affected.
     */
    static boolean evFits(ModContext mod) {
        String why;
        try {
            why = EvCar.notAnEvWeFit();
        } catch (Throwable t) {
            why = "check failed: " + t;
        }
        String key = why == null ? "" : why;
        if (!key.equals(sNotEvLogged)) {
            sNotEvLogged = key;
            if (why == null) {
                mod.log("EV check: battery state of charge and pack size fit the energy model");
            } else {
                mod.error("energy model and live battery data off on this car: " + why, null);
            }
        }
        return why == null;
    }

    /** E-GMP model codes (ro.build.product's first field): the cars the model was made for */
    static final java.util.List<String> EGMP = java.util.Arrays.asList("NEEV", "NEEV23", "NEEV23SE", "CVEV", "CEEV");

    static boolean egmp(String product) {
        if (product == null || product.isEmpty()) {
            return true;   // unknown: as before
        }
        int dot = product.indexOf('.');
        return EGMP.contains(dot < 0 ? product : product.substring(0, dot));
    }

    /**
     * Model codes whose road load was fitted from their own logs (EvModelTemplate.CAR_PREFIX
     * also holds estimates, such as the Ioniq 6's): only these learn it slowly (RoadLearn.PRIOR).
     */
    static final java.util.List<String> ROAD_FITTED = java.util.Arrays.asList("NEEV", "CVEV");

    static boolean roadFitted(String product) {
        if (product == null || product.isEmpty()) {
            return true;   // unknown: as before
        }
        for (String p : ROAD_FITTED) {
            if (product.startsWith(p)) {
                return true;
            }
        }
        return false;
    }

    static boolean modelOn() {
        return on("energy_model");
    }

    /**
     * Both builds have the "preconditioning" setting (on by default). The full build gets
     * Maps' route data from the Wireless mod's library patch; the standalone build carries
     * that patch in its own library recipes (hmgapi-mod/route/, variants.py) on the builds
     * it has one for. Without route data Precond never starts anything.
     */
    static final String FULL = "egmp-aa-ev", STANDALONE = "egmp-aa-ev-standalone";
    static final java.io.File STATE = new java.io.File("/data/hmgapi/public/state.json");

    static final String WIRELESS = "wireless-carplay-aa", TBT = "projection-tbt";
    /** the Wireless mod's releases that carry the turn-by-turn library patch (3.0 moved it to projection-tbt) */
    static final String WIRELESS_WITH_TBT = "<3.0.0-beta.1";

    /**
     * The standalone build stays off while a Wireless mod before 3.0 is on. Its library
     * recipes carry that Wireless mod's turn-by-turn patch, and HMG-API refuses the second
     * of two mods' recipes on the same bytes: whichever asked first would win, and the
     * Wireless mod could lose its own cluster directions. With it the full build is the
     * one to use (this also keeps the two builds from both running: HMG-API 1.1.0 checks
     * "conflicts" only for mods that change files). Wireless 3.0 has no library patch, so
     * the standalone build runs beside it (the full build requires Wireless before 3.0).
     * HMG-API's public state (its mods, enabled or not, and their versions) says.
     */
    static boolean standDown(String id, java.io.File state) {
        if (!STANDALONE.equals(id)) return false;
        java.util.Map<?, ?> w = modIn(state, WIRELESS);
        return w != null && Boolean.TRUE.equals(w.get("enabled")) && withTbt(w.get("version"));
    }

    /** a Wireless version with the turn-by-turn library patch; no version, or not one: taken as before 3.0 */
    static boolean withTbt(Object version) {
        if (!(version instanceof String)) return true;
        try {
            return hmgapi.engine.Version.satisfies((String) version, WIRELESS_WITH_TBT);
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * Phone Turn-by-Turn (projection-tbt, the Wireless mod's turn-by-turn from 3.0) puts the
     * same route data patch on the same bytes, on wired cars too. With it on, either build
     * (the full one beside Wireless 3.0, which has no library patch) asks for its library
     * patch only after every mod's appLoaded, so projection-tbt's
     * goes on first (HMG-API applies the requests in order). Ours (energy model and route
     * data in one recipe) then overlaps it, and HMG-API takes our next recipe that fits:
     * the energy model's alone. Maps' route data comes from projection-tbt, and neither mod
     * loses its patch to load order. Where projection-tbt puts nothing on (no recipe for the
     * build, or GPM's own turn-by-turn), ours goes on whole as before.
     */
    static boolean yieldRoute(String id, java.io.File state) {
        if (!STANDALONE.equals(id) && !FULL.equals(id)) return false;
        java.util.Map<?, ?> t = modIn(state, TBT);
        return t != null && Boolean.TRUE.equals(t.get("enabled"));
    }

    /** a mod's entry in HMG-API's public state, or null (no state, or no such mod) */
    static java.util.Map<?, ?> modIn(java.io.File state, String id) {
        try {
            byte[] b = new byte[(int) state.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(state);
            try {
                int n = 0, r;
                while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            } finally {
                in.close();
            }
            Object mods = hmgapi.engine.Json.object(new String(b, "UTF-8")).get("mods");
            Object m = mods instanceof java.util.Map ? ((java.util.Map<?, ?>) mods).get(id) : null;
            return m instanceof java.util.Map ? (java.util.Map<?, ?>) m : null;
        } catch (Exception e) {
            return null;   // no state: run
        }
    }

    /**
     * Preconditioning only on the E-GMP cars it was made and checked for: on the 400 V EVs the
     * route data can reach this mod too (the relocatable route recipes), but nobody has checked
     * what their battery conditioning does with these requests.
     */
    static boolean precondOn() {
        ModContext m = sMod;
        return (m == null || (m.enabled() && m.settingBoolean("preconditioning", false)))
                && egmp(EvDriveLog.prop("ro.build.product"));
    }

    /**
     * Whether Maps' route data is read (Precond): for preconditioning, and for ChargeLearn,
     * which learns the car's DC charging only at a charger whose power Maps gave. So learning
     * goes on with preconditioning off, and on the EVs preconditioning isn't for (precondOn);
     * nothing is started then (PrecondCore.Switch, and Precond.HmgVehicle refuses to send it).
     */
    static boolean routeDataOn() {
        return precondOn() || on("model_learning");
    }

    static boolean batteryCurveOn() {
        return on("battery_curve");
    }

    /** settings arrival_charger_pct / arrival_dest_pct: Maps' minimum arrival % at charging stops and target % at the destination (0: Maps' own) */
    static void tripSettings(ModContext mod) {
        EvModelSender.setTripSettings(mod.settingInt("arrival_charger_pct", 0), mod.settingInt("arrival_dest_pct", 0));
    }

    static boolean tripSettingsSet(ModContext mod) {
        return mod.settingInt("arrival_charger_pct", 0) > 0 || mod.settingInt("arrival_dest_pct", 0) > 0;
    }

    /** AA's EvConnectorType for Tesla's NACS / SAE J3400 (open-android-auto; Maps' own enum agrees) */
    static final int NACS = 14;

    /** AA's EvConnectorType: J1772 (Type 1), Mennekes (Type 2), CHAdeMO, CCS1, CCS2 */
    static final int J1772 = 1, TYPE2 = 2, CHADEMO = 3, CCS1 = 4, CCS2 = 5;

    /**
     * The plugs Maps is told the car takes, for the ev_connectors setting: "auto" by the region
     * in ro.build.product (its second field), or the owner's pick. "auto" on a region not
     * listed here: mod.json's pair (CCS1 and J1772), as before.
     */
    static int[] connectors(String setting, String product, int[] fromModJson) {
        if ("ccs1".equals(setting)) return new int[] { CCS1, J1772 };
        if ("ccs2".equals(setting)) return new int[] { CCS2, TYPE2 };
        if ("chademo".equals(setting)) return new int[] { CHADEMO, J1772 };
        String region = "";
        if (product != null) {
            String[] f = product.split("\\.");
            if (f.length > 1) region = f[1];
        }
        switch (region) {
            case "JPN": return new int[] { CHADEMO, J1772 };
            case "IND": case "BRA": case "SGP": case "IDN": case "MES": case "AUS": case "EUR":
                return new int[] { CCS2, TYPE2 };
            default: return fromModJson;   // USA, CAN, KOR (CCS1 and J1772), and any other
        }
    }

    static int[] withConnector(int[] in, int c) {
        for (int x : in) if (x == c) return in;
        int[] out = java.util.Arrays.copyOf(in, in.length + 1);
        out[in.length] = c;
        return out;
    }

    /**
     * The same plugs for the CarPlay half (its setPlugs), as AA's EvConnectorType: Apple Maps
     * is told what Google Maps is. "auto" outside the listed regions: mod.json's pair.
     */
    static int[] carPlayPlugs(String setting, String product, boolean nacs) {
        int[] c = connectors(setting, product, new int[] { CCS1, J1772 });
        return nacs ? withConnector(c, NACS) : c;
    }

    static boolean liveDataOn() {
        return on("live_data");
    }

    // ---- the CarPlay half (carplay/, org.egmp.carplay.ev.EvRouting) -----------------

    /** the CarPlay half's entry, in the full build with "carplay_ev" on; null otherwise */
    static volatile ModEntry sCarPlay;
    static final String CARPLAY_ENTRY = "org.egmp.carplay.ev.EvRouting";
    /** the CarPlay half's vehicle profile, which mod.json parts put on the unit for the models it has one for */
    static final java.io.File PROFILE = new java.io.File("/system/etc/carplay.ev-routing/profile.json");

    /**
     * Whether this build runs the CarPlay half: the full build only (the CarPlay half needs a
     * CarPlay identification API, from CarPlay Identity or the Wireless mod (2.2, 3.0 betas), which only a
     * mod that optionally requires them can use), with the "carplay_ev" setting on.
     */
    static boolean carPlayHalf(String id, boolean setting) {
        return FULL.equals(id) && setting;
    }

    /** the Wireless versions the full build's optional requirement names (mod.json) */
    static final String WIRELESS_RANGE = ">=2.1.0 <4.0.0-0";
    /** CarPlay Identity: the CarPlay identification API as a mod of its own (the full build's other optional requirement) */
    static final String IDENTITY = "carplay-identity", IDENTITY_RANGE = ">=1.0.0-beta.1 <2.0.0-0";

    /**
     * Whether a mod with the CarPlay identification API the CarPlay half needs is here: CarPlay
     * Identity, or the Wireless mod (2.2 and the 3.0 betas have it built in), on and in the
     * optional requirement's range. (The Wireless mod's own "Shared CarPlay identity" setting
     * can't be seen from here; off, the iPhone isn't told and only Wireless's log could say.) Without one (an Android phone only) the
     * CarPlay half stays off and the Android Auto half runs alone. No state, or no version in
     * it: taken as here (the CarPlay half's own checks still apply).
     */
    static boolean identityHere(java.io.File state) {
        if (!state.isFile()) return true;
        return providerHere(modIn(state, IDENTITY), IDENTITY_RANGE) || providerHere(modIn(state, WIRELESS), WIRELESS_RANGE);
    }

    static boolean providerHere(java.util.Map<?, ?> m, String range) {
        if (m == null || !Boolean.TRUE.equals(m.get("enabled"))) return false;
        Object v = m.get("version");
        if (!(v instanceof String)) return true;
        try {
            return hmgapi.engine.Version.satisfies((String) v, range);
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * The mod's library recipes, while its folder is readable (the zygote runs as root);
     * then the CarPlay half's own zygote work (its vehicle profile, CarPlay Identity's or the
     * Wireless mod's identification API). Either half failing never stops the other.
     */
    @Override
    public void zygoteInit(ModContext mod) {
        NativeCheck.load(new java.io.File(mod.dir, "recipes"), mod.id);
        if (!carPlayHalf(mod.id, mod.settingBoolean("carplay_ev", true))) {
            return;
        }
        if (!PROFILE.isFile()) {
            // mod.json parts put a profile on the Ioniq 5, Ioniq 6 and EV6 only: no CarPlay half elsewhere
            mod.log("CarPlay EV routing: no CarPlay profile for this model; Android Auto EV routing runs");
            return;
        }
        if (!identityHere(STATE)) {
            mod.log("CarPlay EV routing is off: it needs the CarPlay Identity mod (" + IDENTITY + ") for its shared CarPlay"
                    + " identity (or the Wireless CarPlay + Android Auto mod 2.2 or a 3.0 beta, which have it built in). Android Auto EV routing"
                    + " runs without it");
            return;
        }
        try {
            ModEntry e = (ModEntry) Class.forName(CARPLAY_ENTRY).newInstance();
            handPlugs(e, mod);
            e.zygoteInit(mod);
            sCarPlay = e;
        } catch (Throwable t) {
            // no profile for this model (mod.json parts), a Wireless mod before 2.2.0-rc.4
            // (no CarPlay identification API), ...: Android Auto is unaffected
            mod.error("CarPlay EV routing off on this unit: " + t, null);
        }
    }

    /** the car's plugs to the CarPlay half, before its zygote work; without them it takes its profile's */
    private static void handPlugs(ModEntry carPlay, ModContext mod) {
        try {
            carPlay.getClass().getMethod("setPlugs", int[].class).invoke(carPlay, (Object) carPlayPlugs(
                    mod.settingString("ev_connectors", "auto"), EvDriveLog.prop("ro.build.product"),
                    mod.settingBoolean("ev_connector_nacs", false)));
        } catch (Throwable t) {
            mod.error("CarPlay EV routing: the plugs setting isn't used", t);
        }
    }

    @Override
    public void appLoaded(final ModContext mod, final LoadedApp app) {
        ModEntry cp = sCarPlay;
        if (cp != null && !GPM.equals(app.packageName)) {
            try {
                cp.appLoaded(mod, app);   // it picks its own app (com.tcc.iap2server)
            } catch (Throwable t) {
                mod.error("CarPlay EV routing", t);
            }
            return;
        }
        if (!GPM.equals(app.packageName) || !GPM.equals(app.processName)) {
            return;
        }
        if (standDown(mod.id, STATE)) {
            mod.error("the Wireless CarPlay + Android Auto mod (before 3.0) is on: this standalone build stays off (it would"
                    + " take the Wireless mod's library patch). Use " + FULL + " with the Wireless mod", null);
            return;
        }
        sMod = mod;
        CanDb.source(new CanDb.Source() {
            @Override
            public int read() {
                try {
                    return HmgCar.canDbGeneration();
                } catch (Exception e) {
                    return CanDb.UNKNOWN;
                }
            }
        });
        Precond.configure(precondConfig(mod));
        if (!Points.complete("gpm")) {
            mod.error("GPM isn't fully mapped on this car: EV routing stays off", null);
            return;
        }
        if (mod.settingBoolean("energy_model", true)) {
            if (yieldRoute(mod.id, STATE)) {
                mod.log("Phone Turn-by-Turn (" + TBT + ") is on: Maps' route data comes from its library patch;"
                        + " this build's goes on after it (the energy model's part)");
                new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        mod.nativePatch(app, "libautoreceiver_infobank.so");
                    }
                });
            } else {
                mod.nativePatch(app, "libautoreceiver_infobank.so");
            }
        }
        LearnedBackup.setLearning(on("model_learning"));   // before the learners forget
        RoadLearn.setEnabled(on("model_learning"));
        ChargeLearn.setEnabled(on("model_learning"));
        String product = EvDriveLog.prop("ro.build.product");
        if (egmp(product)) {
            // the Ioniq 6's road load is an estimate until its logs fit it: learn it faster
            RoadLearn.setPrior(roadFitted(product) ? RoadLearn.PRIOR : RoadLearn.PRIOR_OTHER);
            ChargeLearn.setPrior(ChargeLearn.PRIOR);
        } else {
            // another EV (mod.json "system"): E-GMP values to start from, learned faster
            RoadLearn.setPrior(RoadLearn.PRIOR_OTHER);
            ChargeLearn.setPrior(ChargeLearn.PRIOR_OTHER);
            mod.log("not an E-GMP car (" + product + ", " + CanDb.describe() + "): the energy model starts from E-GMP values and learns"
                    + " this car as it drives (road load from " + RoadLearn.samples() + " highway stretches so far"
                    + (on("model_learning") ? "" : ", learning off") + "; capacity from charges above 60%; DC charge"
                    + " times from " + ChargeLearn.sessions() + " stops so far, E-GMP's until then: too fast for a 400 V car)");
        }
        startEvRows();
        // what it learns, copied to the relay service for the mod's other processes (CarPlay)
        SharedState.start();
        if (routeDataOn()) {
            Precond.watch();
        }
        final ClassLoader cl = app.classLoader;

        mod.hook(cl, "gpm.sensor_source.init", new MethodHook() {
            /**
             * Sensor 23 is offered here rather than through mod.json's projection
             * settings: only when the library patch that lets the library accept
             * and answer it is really in place on this car's library build.
             */
            @Override
            protected void beforeHookedMethod(Param p) {
                try {
                    // the car's plugs (HMG-API set mod.json's just before this hook), whether or
                    // not the energy model runs: Maps filters charging stations by them
                    if (p.args.length > 5 && p.args[5] instanceof int[]) {
                        p.args[5] = connectors(mod.settingString("ev_connectors", "auto"),
                                EvDriveLog.prop("ro.build.product"), (int[]) p.args[5]);
                    }
                    sEvFits = evFits(mod);
                    if (sEvFits && modelOn() && p.args[2] instanceof int[] && NativeCheck.patched()) {
                        p.args[2] = withSensor((int[]) p.args[2], SENSOR_EV_MODEL);
                        // sensor 26 (the battery % curve and the arrival % settings), where this
                        // build's recipe lets the library take it
                        boolean can26 = NativeCheck.maxSensorType() >= SocCurve.SENSOR;
                        boolean curve = batteryCurveOn() && can26;
                        boolean trip = can26 && tripSettingsSet(mod);
                        if (curve || trip) {
                            p.args[2] = withSensor((int[]) p.args[2], SocCurve.SENSOR);
                        }
                        EvModelSender.setBatteryCurve(curve);
                        EvModelSender.setSensor26(curve || trip);
                        tripSettings(mod);
                        // test settings: the winter add-on, and block 4 flattened (docs/AA-INTEGRATION.md)
                        EvModelSender.setWinter(mod.settingBoolean("winter_model", false));
                        EvModelSender.setBlock4Flat(mod.settingBoolean("block4_flat_test", false));
                        // NACS (14) for adapter owners: mod.json lists CCS1 and J1772; HMG-API set
                        // those just before this hook. Only where the recipe lets the library take 14
                        if (mod.settingBoolean("ev_connector_nacs", false) && NativeCheck.nacs()
                                && p.args.length > 5 && p.args[5] instanceof int[]) {
                            p.args[5] = withConnector((int[]) p.args[5], NACS);
                        }
                    }
                    if (sEvFits && liveDataOn() && p.args[2] instanceof int[]) {
                        // types the stock library takes (1..21): no patch needed
                        p.args[2] = withSensor(withSensor((int[]) p.args[2], LiveData.SENSOR_FUEL), LiveData.SENSOR_ODOMETER);
                    }
                } catch (Throwable t) {
                    mod.error("sensor 23", t);
                }
            }

            @Override
            protected void afterHookedMethod(Param p) {
                try {
                    if (!Boolean.TRUE.equals(p.getResult())) {
                        return;   // GPM's own init failed: no session to add to
                    }
                    if (routeDataOn()) {
                        Precond.onSessionStart(app.context);
                    }
                    if (sEvFits && modelOn()) {
                        startSender(mod, p.thisObject);
                    }
                    if (sEvFits && liveDataOn()) {
                        startLiveData(p.thisObject);
                    }
                } catch (Throwable t) {
                    mod.error("session start", t);
                }
            }
        });

        // A clean end calls destroy; a phone that's just gone (Wi-Fi off, ping
        // timeout) only onDisconnected. Both end the session's senders; the
        // native sensor object is freed earlier, in SensorSource.shutdown(),
        // which hookSensorShutdown covers.
        MethodHook ended = new MethodHook() {
            @Override
            protected void beforeHookedMethod(Param p) {
                try {
                    EvModelSender.stop();
                    LiveData.stop();
                    Precond.stop();
                } catch (Throwable t) {
                    mod.error("session end", t);
                }
            }
        };
        mod.hook(cl, "gpm.receiver.destroy", ended);
        mod.hook(cl, "gpm.receiver_service.disconnected", ended);
        hookSensorShutdown(mod, cl);

        mod.hook(cl, "gpm.navigation_status.next_turn", nextTurnHook());
        mod.hook(cl, "gpm.navigation_status.status", navStatusHook());
        mod.log("EV routing hooks in " + app.processName + " (energy model "
                + (mod.settingBoolean("energy_model", true) ? "on" : "off") + ", preconditioning "
                + (precondOn() ? "on" : "off") + ", EV log "
                + (!mod.settingBoolean("ev_log", true) ? "off" : evLogUsbOnly() ? "on (USB drive only)" : "on") + ", learning "
                + (mod.settingBoolean("model_learning", true) ? "on" : "off") + ", live data "
                + (mod.settingBoolean("live_data", true) ? "on" : "off") + ")");
    }

    /** gpm.navigation_status.next_turn: Maps' route data (event EV_NAV_DUMP) to Precond, while it's read (routeDataOn) */
    static MethodHook nextTurnHook() {
        return new MethodHook() {
            @Override
            protected void beforeHookedMethod(Param p) {
                // (road, side, event, image, angle, number)
                if (p.args[2] instanceof Integer && ((Integer) p.args[2]).intValue() == EV_NAV_DUMP
                        && p.args[0] instanceof String && routeDataOn()) {
                    Precond.onNavDump((String) p.args[0]);
                }
            }
        };
    }

    /** gpm.navigation_status.status: whether Maps guides, to Precond, while the route is read (routeDataOn) */
    static MethodHook navStatusHook() {
        return new MethodHook() {
            @Override
            protected void beforeHookedMethod(Param p) {
                if (p.args[0] instanceof Integer && routeDataOn()) {
                    Precond.onNavStatus(((Integer) p.args[0]).intValue());
                }
            }
        };
    }

    /**
     * GalReceiver.stop() runs doStop(), which calls SensorSource.shutdown() and with it
     * nativeShutdown(), before destroy() runs (stock GPM, at least US 260507 and Canada
     * 260206). Without this hook the sender and live data could send on the freed native
     * object in between, and a native crash there ends GPM and Android Auto with it.
     * Stopping takes the senders' locks, so a send under way finishes first.
     *
     * The class is a JNI class that keeps its method names, so shutdown() is found by name
     * and shape in the class HMG-API maps (gpm.sensor_source), in both builds: the standalone
     * one also runs on HMG-API 1.x, which has no point for it. (2.0 maps the method,
     * androidauto.SensorSource.shutdown, on all but one of its cars' maps, the Korean EV6's.)
     *
     * HMG-API 2.0 hooks shutdown() itself before it loads the mods (ProjectionHooks: no raw
     * send after it), and a hooked method reads as native. A second hook on it is an ordinary
     * one: Bridge.hookMethod keeps one list per method and adds ours after its own, and both
     * run before the original. So being native is no reason to leave it out.
     */
    static void hookSensorShutdown(final ModContext mod, ClassLoader cl) {
        MethodHook stop = new MethodHook() {
            @Override
            protected void beforeHookedMethod(Param p) {
                try {
                    EvModelSender.stop();
                    LiveData.stop();
                } catch (Throwable t) {
                    mod.error("sensor shutdown", t);
                }
            }
        };
        try {
            Method m = sensorShutdown(Points.cls(cl, "gpm.sensor_source"));
            if (m == null) {
                mod.error("no SensorSource.shutdown(): the senders stop at the session's end only", null);
                return;
            }
            hmgapi.hook.Bridge.hookMethod(m, stop);
        } catch (Throwable t) {
            mod.error("SensorSource.shutdown hook failed: the senders stop at the session's end only", t);
        }
    }

    /** public void shutdown() declared on the sensor source class (HMG-API may have hooked it already), or null */
    static Method sensorShutdown(Class<?> source) {
        try {
            Method m = source.getDeclaredMethod("shutdown");
            int f = m.getModifiers();
            boolean ok = m.getReturnType() == void.class && java.lang.reflect.Modifier.isPublic(f)
                    && !java.lang.reflect.Modifier.isStatic(f) && !java.lang.reflect.Modifier.isAbstract(f);
            return ok ? m : null;
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    /**
     * The energy model goes out through GPM's SensorSource.nativeReportDiagnosticsData,
     * which the library recipe turns into a raw send. Only once the recipe's
     * bytes are really in place: unpatched, that call would send our bytes as a
     * diagnostics report.
     */
    static void startSender(ModContext mod, final Object sensorSource) throws Exception {
        if (!NativeCheck.patched()) {
            mod.error("energy model off: the Android Auto library patch isn't in place ("
                    + NativeCheck.why() + ")", null);
            return;
        }
        final Method send = reportDiagnostics(sensorSource);
        EvModelSender.start(new EvModelSender.Sink() {
            @Override
            public int send(byte[] msg) throws Exception {
                Object r = send.invoke(sensorSource, (Object) msg);
                return r instanceof Integer ? ((Integer) r).intValue() : 0;
            }
        });
    }

    /**
     * The battery level, range and odometer to the phone through GPM's own senders: the
     * fuel report by its native call (so an unknown range is left out rather than sent
     * as 0), the odometer by its Java wrapper (km).
     */
    static void startLiveData(final Object sensorSource) throws Exception {
        final Method fuel = declared(sensorSource, "nativeReportFuelData",
                boolean.class, int.class, boolean.class, int.class, boolean.class, boolean.class);
        final Method odo = declared(sensorSource, "reportOdometerData", double.class);
        LiveData.start(new LiveData.Out() {
            @Override
            public void fuel(int percent, int rangeMeters, boolean low) throws Exception {
                fuel.invoke(sensorSource, true, percent, rangeMeters >= 0, Math.max(rangeMeters, 0), true, low);
            }

            @Override
            public void odometer(double km) throws Exception {
                odo.invoke(sensorSource, km);
            }
        });
    }

    /** a method of the sensor source's class (or a superclass), by name */
    static Method declared(Object o, String name, Class<?>... params) throws NoSuchMethodException {
        for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException e) {
                // superclass
            }
        }
        throw new NoSuchMethodException("SensorSource." + name);
    }

    /** SENSOR_VEHICLE_ENERGY_MODEL_DATA */
    static final int SENSOR_EV_MODEL = 23;

    /** the offered sensor list with one more type (once) */
    static int[] withSensor(int[] in, int type) {
        for (int s : in) {
            if (s == type) {
                return in;
            }
        }
        int[] out = new int[in.length + 1];
        System.arraycopy(in, 0, out, 0, in.length);
        out[in.length] = type;
        return out;
    }

    /** SensorSource.nativeReportDiagnosticsData([B)I: HMG-API's point if it has one, else by name. */
    static Method reportDiagnostics(Object sensorSource) throws Exception {
        if (Points.has("gpm.sensor_source.report_diagnostics")) {
            return Points.method(sensorSource.getClass().getClassLoader(), "gpm.sensor_source.report_diagnostics");
        }
        for (Class<?> c = sensorSource.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod("nativeReportDiagnosticsData", byte[].class);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException e) {
                // superclass
            }
        }
        throw new NoSuchMethodException("SensorSource.nativeReportDiagnosticsData([B)I");
    }

    @Override
    public void onEnabled(ModContext mod, boolean enabled) {
        ModEntry cp = sCarPlay;
        if (cp != null) {
            try {
                cp.onEnabled(mod, enabled);
            } catch (Throwable t) {
                mod.error("CarPlay EV routing", t);
            }
        }
        if (!enabled) {
            EvModelSender.stop();
            LiveData.stop();
            Precond.stop();
        }
    }

    /** the preconditioning thresholds from the settings (defaults where unset; PrecondCore clamps) */
    static PrecondCore.Config precondConfig(ModContext mod) {
        PrecondCore.Config d = PrecondCore.DEFAULT_CONFIG;
        return new PrecondCore.Config(
                mod.settingInt("precond_min_kw", d.minDcKw),
                mod.settingInt("precond_window_min", d.windowSeconds / 60) * 60,
                mod.settingInt("precond_arrival_m", d.arrivalMeters),
                mod.settingInt("precond_max_starts", d.maxStartsPerRoute));
    }

    @Override
    public void onSettingsChanged(ModContext mod) {
        Precond.configure(precondConfig(mod));
        tripSettings(mod);   // at once when sensor 26 is already offered; else from the next session
        if (!mod.settingBoolean("energy_model", true)) {
            EvModelSender.stop();
        }
        if (!mod.settingBoolean("live_data", true)) {
            LiveData.stop();
        }
        if (routeDataOn()) {
            Precond.check();
        } else {
            Precond.stop();
        }
    }
}
