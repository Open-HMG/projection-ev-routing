package com.google.android.projection.protocol;

import java.util.ArrayList;
import java.util.List;

/**
 * Host test for the HMG-API mod's own pieces (hmgapi-mod/test/run.sh):
 *  - Precond.HmgVehicle: the real PrecondCore driving it through a route to a
 *    DC charger, with the reads faked and Relay's transport recorded, sends
 *    exactly start / route / stop to the relay service;
 *  - HmgApiEntry.withSensor: sensor 23 added once; HmgApiEntry.connectors: the plugs by
 *    region, or the owner's pick;
 *  - EvCar with HMG-API absent (no hook map on a desktop): every read is
 *    "unknown", nothing throws (the shared EvDriveLog row is SenderRowTest's).
 * Reuses PrecondTest's protobuf builders (gpm-ev/test).
 */
public final class ModTest {
    static int passed, failed;

    static void check(String name, boolean ok) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL: " + name);
        }
    }

    /** the relay service, as Relay's transport sees it */
    static final class FakeRelay implements Relay.Transport {
        final List<String> requests = new ArrayList<String>();
        String answer = "ok";

        @Override
        public String exchange(String request) {
            requests.add(request);
            return "ping".equals(request) ? "ok" : answer;
        }

        String drain() {
            String s = String.join(" | ", requests);
            requests.clear();
            return s;
        }
    }

    /** PrecondCore's vehicle: faked reads, HmgVehicle's writes */
    static final class Car implements PrecondCore.Vehicle {
        final Precond.HmgVehicle hmg = new Precond.HmgVehicle();
        int enabled = 2, ready = 1, indicator = 0;

        public boolean compatible() {
            return true;
        }

        public int readEnabled() {
            return enabled;
        }

        public int readReady() {
            return ready;
        }

        public int readIndicator() {
            return indicator;
        }

        public void write(int tx, int[] v) throws Exception {
            hmg.write(tx, v);
        }

        public void pause(long ms) {
        }
    }

    static void testWrites() throws Exception {
        FakeRelay relay = new FakeRelay();
        Relay.sTransport = relay;
        Car car = new Car();
        PrecondTest.FakeJournal journal = new PrecondTest.FakeJournal();
        PrecondCore core = new PrecondCore(car, journal, new PrecondCore.Logger() {
            public void log(String m) {
                if (System.getenv("VERBOSE") != null) System.out.println("    EvPrecond: " + m);
            }
        });
        long t = 1000000;
        core.recover(t);
        check("nothing sent before a route", relay.drain().isEmpty());

        // Maps guides to a 150 kW charger 30 km / 20 min away
        core.onNavStatus(1, t);
        NavProto.Dump s = NavProto.parse(PrecondTest.sMsg(new Object[] {"x", PrecondTest.DC150}));
        core.onDestinations(s.destinations, t);
        NavProto.Dump p = NavProto.parse(PrecondTest.pMsg(new int[][] {{30000, 1200}}));
        core.onRemaining(p.remaining, t);
        t += PrecondCore.REFRESH_MS;
        core.tick(t);
        String sent = relay.drain();
        check("start with the real distance and time: " + sent, sent.equals("start 30 20"));
        check("owned after start", journal.owned);

        // the car reports Active; each refresh keeps the values current
        car.indicator = 1;
        p = NavProto.parse(PrecondTest.pMsg(new int[][] {{25000, 1000}}));
        core.onRemaining(p.remaining, t);
        t += PrecondCore.REFRESH_MS;
        core.tick(t);
        sent = relay.drain();
        check("refresh as route values: " + sent, sent.contains("route 25 17") && !sent.contains("start"));

        // the route ends (guidance off): cancel
        core.onNavStatus(2, t);
        t += PrecondCore.REFRESH_MS;
        core.tick(t);
        sent = relay.drain();
        check("cancel as one stop: " + sent, sent.equals("stop"));
        check("no route values after the stop", !sent.contains("route"));

        // another mod (or the owner) already conditioning: the start fails, so we never own it
        Car car2 = new Car();
        relay.answer = "err already conditioning (launchpad)";
        boolean threw = false;
        try {
            car2.write(PrecondCore.TX_ROUTE_KM, new int[] {12});
            car2.write(PrecondCore.TX_REMAIN_MIN, new int[] {9});
            car2.write(PrecondCore.TX_STATION, new int[] {2, 3});
        } catch (IllegalStateException e) {
            threw = true;
        }
        check("a refused start throws (PrecondCore doesn't own it)", threw);
        relay.answer = "ok";
        relay.drain();

        threw = false;
        try {
            new Precond.HmgVehicle().write(PrecondCore.TX_STATION, new int[] {2, 3});
        } catch (IllegalStateException e) {
            threw = true;
        }
        check("no start without route values", threw && relay.drain().isEmpty());

        threw = false;
        try {
            new Precond.HmgVehicle().write(21, new int[] {1});
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check("anything outside the profile is refused", threw && relay.drain().isEmpty());
        Relay.sTransport = Relay.LOCAL_SOCKET;
    }

    static void testSensor() {
        int[] in = {1, 10, 13};
        int[] out = HmgApiEntry.withSensor(in, 23);
        check("23 added", out.length == 4 && out[3] == 23);
        check("23 added once", HmgApiEntry.withSensor(out, 23) == out);
        check("the CarPlay half runs in the full build with carplay_ev on, never in the standalone one",
                HmgApiEntry.carPlayHalf("egmp-aa-ev", true) && !HmgApiEntry.carPlayHalf("egmp-aa-ev", false)
                && !HmgApiEntry.carPlayHalf("egmp-aa-ev-standalone", true));
        check("its entry is the CarPlay mod's", HmgApiEntry.CARPLAY_ENTRY.equals("org.egmp.carplay.ev.EvRouting"));
        testConnectors();
    }

    /** HmgApiEntry.connectors: the plugs by region, or the owner's pick (AwsomeFox on #60) */
    static void testConnectors() {
        int[] mj = {HmgApiEntry.CCS1, HmgApiEntry.J1772};
        check("plugs, auto: USA keeps mod.json's CCS1 and J1772",
                HmgApiEntry.connectors("auto", "CVEV.USA.0000.V015.012.260507", mj) == mj);
        check("... Korea too", HmgApiEntry.connectors("auto", "AX1EV.KOR.0000.V100.001.260902", mj) == mj);
        check("... India: CCS2 and Type 2", java.util.Arrays.equals(HmgApiEntry.connectors("auto", "SU2IEV.IND.0000.V102.001.260430", mj),
                new int[] {HmgApiEntry.CCS2, HmgApiEntry.TYPE2}));
        check("... Brazil and Singapore: CCS2 and Type 2",
                HmgApiEntry.connectors("auto", "OSPEEV.BRA.0000.V100.001.260415", mj)[0] == HmgApiEntry.CCS2
                && HmgApiEntry.connectors("auto", "CEEV.SGP.0000.V100.001.260907", mj)[0] == HmgApiEntry.CCS2);
        check("... Japan: CHAdeMO and Type 1", java.util.Arrays.equals(HmgApiEntry.connectors("auto", "AX1EV.JPN.0000.V100.001.260729", mj),
                new int[] {HmgApiEntry.CHADEMO, HmgApiEntry.J1772}));
        check("... an unknown region or product: mod.json's", HmgApiEntry.connectors("auto", "XX.ZZZ.1", mj) == mj
                && HmgApiEntry.connectors("auto", "", mj) == mj && HmgApiEntry.connectors("auto", null, mj) == mj);
        check("the owner's pick wins over the region", java.util.Arrays.equals(HmgApiEntry.connectors("ccs1", "SU2IEV.IND.0000.V102.001.260430", mj), mj)
                && HmgApiEntry.connectors("ccs2", "CVEV.USA.0000.V015.012.260507", mj)[0] == HmgApiEntry.CCS2
                && HmgApiEntry.connectors("chademo", "CVEV.USA.0000.V015.012.260507", mj)[0] == HmgApiEntry.CHADEMO);
        check("the CarPlay half gets the same plugs", java.util.Arrays.equals(HmgApiEntry.carPlayPlugs("auto", "CVEV.USA.0000.V015.012.260507", false), mj)
                && java.util.Arrays.equals(HmgApiEntry.carPlayPlugs("auto", "OSPEEV.BRA.0000.V100.001.260415", false), new int[] {HmgApiEntry.CCS2, HmgApiEntry.TYPE2})
                && java.util.Arrays.equals(HmgApiEntry.carPlayPlugs("ccs1", "", true), new int[] {HmgApiEntry.CCS1, HmgApiEntry.J1772, HmgApiEntry.NACS}));
        check("NACS still adds to the region's pair",
                java.util.Arrays.equals(HmgApiEntry.withConnector(HmgApiEntry.connectors("auto", "SU2IEV.IND.0000.V102.001.260430", mj), HmgApiEntry.NACS),
                        new int[] {HmgApiEntry.CCS2, HmgApiEntry.TYPE2, HmgApiEntry.NACS}));
    }

    /** LiveData: the fuel and odometer reports Android Auto apps read (CarInfo) */
    static void testLiveData() throws Exception {
        final java.util.List<String> sent = new java.util.ArrayList<String>();
        LiveData.Out out = new LiveData.Out() {
            public void fuel(int percent, int rangeMeters, boolean low) { sent.add("fuel " + percent + " " + rangeMeters + " " + low); }

            public void odometer(double km) { sent.add("odo " + km); }
        };
        LiveData.send(out, 187, 412, 233201);
        check("93.5% shown as 94%, 412 km as m, odometer 0.1 km: " + sent,
                sent.equals(java.util.Arrays.asList("fuel 94 412000 false", "odo 23320.1")));
        sent.clear();
        LiveData.send(out, 19, -1, -1);
        check("9.5% (10%): low; range unknown left out (-1), no odometer: " + sent, sent.equals(java.util.Arrays.asList("fuel 10 -1 true")));
        sent.clear();
        LiveData.send(out, -1, 300, -1);
        check("no state of charge: no fuel report: " + sent, sent.isEmpty());
        check("a range past 999 km is unknown", LiveData.fuel(100, 1500)[1] == -1);
        check("200 raw is 100%", LiveData.fuel(200, 0)[0] == 100);
        check("sensors 6 and 5 offered once", java.util.Arrays.equals(
                HmgApiEntry.withSensor(HmgApiEntry.withSensor(HmgApiEntry.withSensor(new int[] {1, 13}, 6), 5), 6), new int[] {1, 13, 6, 5}));
    }

    public static class FakeSource {
        public void shutdown() {}
    }

    /** shutdown() after HMG-API 2.0's own hook: a hooked method reads as native */
    public static class HookedSource {
        public native void shutdown();
    }

    public static class StaticShutdown {
        public static void shutdown() {}
    }

    public static class NoShutdown {
        void shutdown() {}   // not public: not the one
    }

    /** A learned charge curve in the template: 4.1 powers and the 8.1 seconds integrated from it. */
    static void testChargeCurve() {
        byte[] t = java.util.Base64.getMimeDecoder().decode(EvModelTemplate.TEMPLATE_B64);
        check("the template's own curve passes the placeholder check (powers included)", EvModelSender.checkPlaceholders(t));
        check("the model's own curve: the same bytes as capacity scaling alone",
                java.util.Arrays.equals(EvModelSender.scaleTemplate(t, 70000, ChargeCurve.model()),
                        EvModelSender.scaleTemplate(t, 70000)));
        float[] half = ChargeCurve.model();
        for (int i = 0; i < half.length; i++) half[i] /= 2;
        byte[] h = EvModelSender.scaleTemplate(t, EvModelTemplate.CAPACITY_WH, half);
        int p0 = EvModelTemplate.POWER_OFFSETS[0];
        int v = (h[p0] & 0x7f) | (h[p0 + 1] & 0x7f) << 7 | (h[p0 + 2] & 0x7f) << 14;
        check("half the curve: 4.1's first power " + v, v == EvModelTemplate.CURVE_W[0] / 2);
        int s0 = EvModelTemplate.TIME_OFFSETS[0];
        int sec = (h[s0] & 0x7f) | (h[s0 + 1] & 0x7f) << 7 | (h[s0 + 2] & 0x7f) << 14;
        check("... and the 350 kW row from empty about twice as long: " + sec + " vs " + EvModelTemplate.TIME_S[0],
                sec > 1.9 * EvModelTemplate.TIME_S[0] && sec < 2.1 * EvModelTemplate.TIME_S[0]);
    }

    /** The shutdown guard: stop() waits for a send under way, and finds SensorSource.shutdown(). */
    static void testLifecycle() throws Exception {
        check("SensorSource.shutdown() found by name and shape", HmgApiEntry.sensorShutdown(FakeSource.class) != null);
        check("... also when HMG-API has hooked it already (it reads as native)",
                HmgApiEntry.sensorShutdown(HookedSource.class) != null);
        check("... not a static one", HmgApiEntry.sensorShutdown(StaticShutdown.class) == null);
        check("... not a package-private one", HmgApiEntry.sensorShutdown(NoShutdown.class) == null);
        check("... nor a class without one", HmgApiEntry.sensorShutdown(Object.class) == null);

        final java.util.concurrent.CountDownLatch inSend = new java.util.concurrent.CountDownLatch(1);
        final boolean[] done = {false};
        final int[] sends = {0};
        LiveData.Out slow = new LiveData.Out() {
            public void fuel(int percent, int rangeMeters, boolean low) throws Exception {
                sends[0]++;
                inSend.countDown();
                Thread.sleep(300);
                done[0] = true;
            }

            public void odometer(double km) {}
        };
        EvCar.cacheHev(0x19, 150);
        LiveData.start(slow);
        check("live data sends at once", inSend.await(2, java.util.concurrent.TimeUnit.SECONDS));
        LiveData.stop();
        check("stop() returns only after the send under way (a native call) finished", done[0]);
        int before = sends[0];
        Thread.sleep(100);
        check("... and nothing is sent after it", sends[0] == before);
    }

    static void testNoHmgApi() {
        check("no hook map: not ready", !HmgCar.ready());
        check("HEV read unknown", EvCar.hev(0x19, 0) == -1);
        check("speed unknown", Float.isNaN(EvCar.speedKph()));
        // hscan's classes live in the hcan library, off the boot class path: they
        // resolve through its jar (Dalvik), or this class's loader where it can't open
        check("hscan classes: from the hcan library's jar", HmgCar.HCAN_JAR.equals("/system/framework/com.hkmc.ext.hcan.jar"));
        check("no Dalvik: hscan falls back to the mod's loader", HmgCar.hcanLoader() == HmgCar.class.getClassLoader());
        check("climate unknown", Float.isNaN(EvCar.climate(EvCar.DATC_TEMP)));
        check("unit unknown", EvCar.climateUnitIsCelsius(1) == -1);
        check("no VIN", EvCar.vinModel().isEmpty());
        check("flag falls back to its 260507 number", HmgCar.flag("ENERGYMAP_1000MS", 0x31) == 0x31);
        check("relay down: ping false", !Relay.ping());
        check("no car: the energy model stays off", EvCar.notAnEvWeFit() != null);
        // where the EV log's rows go, by the settings
        check("EV log on: files on the head unit", HmgApiEntry.evLogOutput(true, false) == EvDriveLog.OUT_FILE);
        check("EV log on, USB only: the feed for the drive", HmgApiEntry.evLogOutput(true, true) == EvDriveLog.OUT_USB);
        check("EV log off: no log, whatever USB only says", HmgApiEntry.evLogOutput(false, true) == EvDriveLog.OUT_NONE
                && HmgApiEntry.evLogOutput(false, false) == EvDriveLog.OUT_NONE);
        check("no settings yet: files, and the rows run", HmgApiEntry.evLogOutput() == EvDriveLog.OUT_FILE
                && !HmgApiEntry.evLogUsbOnly() && HmgApiEntry.evRowsOn());
    }

    static void testEvCheck() {
        check("58 kWh fits", EvCar.packFits(29000));
        check("77.4 kWh fits", EvCar.packFits(38700));
        check("84 kWh fits", EvCar.packFits(42000));
        check("99.8 kWh (EV9) doesn't", !EvCar.packFits(49900));
        check("42 kWh doesn't", !EvCar.packFits(21000));
        EvCar.cacheHev(0x19, 0);
        check("no state of charge (not an EV): off", EvCar.notAnEvWeFit() != null);
        EvCar.cacheHev(0x19, 92);
        EvCar.cacheHev(0x35, 38700);
        check("Ioniq 5, 77.4 kWh nominal at 46%: on", EvCar.notAnEvWeFit() == null);
        EvCar.cacheHev(0x35, 49900);
        String why = EvCar.notAnEvWeFit();
        check("99.8 kWh nominal: off, and says why: " + why, why != null && why.contains("99.8 kWh"));
        EvCar.cacheHev(0x35, 0xffff);
        EvCar.cacheHev(0x31, 14462);
        check("no nominal size, energy / SOC = 62.9 kWh: on", EvCar.notAnEvWeFit() == null);
        EvCar.cacheHev(0x31, 23000);
        check("no nominal size, energy / SOC = 100 kWh: off", EvCar.notAnEvWeFit() != null);
        EvCar.cacheHev(0x19, 10);
        check("no nominal size, SOC 5%: too coarse to size, on", EvCar.notAnEvWeFit() == null);
    }

    static void testBcmListener() throws Exception {
        final String desc = "com.hkmc.bcm.IBCMListener";
        final int driveModeTx = 0x11;

        // Prime EvCar.driveMode()'s 60 s retry clock so subsequent driveMode()
        // reads observe sDriveMode directly on the host without a car service.
        EvCar.driveMode();

        // Reproduce Android 4.4 KitKat's unattached Binder NPE (Stub.asInterface
        // calls queryLocalInterface, which evaluates mDescriptor.equals(...)).
        boolean rawThrewNpe = false;
        try {
            new android.os.Binder().queryLocalInterface(desc);
        } catch (NullPointerException expected) {
            rawThrewNpe = true;
        }
        check("unattached KitKat Binder throws NPE on queryLocalInterface", rawThrewNpe);

        EvCar.BcmListener l = new EvCar.BcmListener(desc, driveModeTx);
        check("BcmListener attaches descriptor", desc.equals(l.getInterfaceDescriptor()));
        check("queryLocalInterface returns null without NPE (so Stub.asInterface wraps in Proxy)",
                l.queryLocalInterface(desc) == null);

        // INTERFACE_TRANSACTION
        android.os.Parcel data = android.os.Parcel.obtain();
        android.os.Parcel reply = android.os.Parcel.obtain();
        check("INTERFACE_TRANSACTION handled",
                l.transact(android.os.IBinder.INTERFACE_TRANSACTION, data, reply, 0));
        check("INTERFACE_TRANSACTION writes descriptor", desc.equals(reply.readString()));
        data.recycle();
        reply.recycle();

        // onDriveModeChanged(int): 2 (Sport) -> 3 (Eco) -> out-of-range -> -1
        data = android.os.Parcel.obtain();
        reply = android.os.Parcel.obtain();
        data.writeInterfaceToken(desc);
        data.writeInt(2);
        check("onDriveModeChanged(2) handled", l.transact(driveModeTx, data, reply, 0));
        reply.readException();
        check("driveMode updated to 2 (Sport)", EvCar.driveMode() == 2);
        data.recycle();
        reply.recycle();

        data = android.os.Parcel.obtain();
        reply = android.os.Parcel.obtain();
        data.writeInterfaceToken(desc);
        data.writeInt(0x1ff);
        check("out-of-range drive mode handled", l.transact(driveModeTx, data, reply, 0));
        reply.readException();
        check("out-of-range drive mode stored as -1", EvCar.driveMode() == -1);
        data.recycle();
        reply.recycle();

        // Wrong interface token on driveModeTx: ignored without throwing, still replies cleanly
        data = android.os.Parcel.obtain();
        reply = android.os.Parcel.obtain();
        data.writeInterfaceToken("wrong.Interface");
        data.writeInt(3);
        check("wrong interface token still answered cleanly", l.transact(driveModeTx, data, reply, 0));
        reply.readException();
        check("wrong interface token did not overwrite driveMode", EvCar.driveMode() == -1);
        data.recycle();
        reply.recycle();

        // Callback with an `out byte[]` parameter (IBCMListener.onDigitalKeyDataChanged):
        // caller writes interface token, leading args, and the out-array length as last int;
        // proxy reads writeNoException() followed by byte[n].
        data = android.os.Parcel.obtain();
        reply = android.os.Parcel.obtain();
        data.writeInterfaceToken(desc);
        data.writeInt(7);   // event type
        data.writeInt(32);  // out byte[] length
        check("out byte[] callback handled", l.transact(0x24, data, reply, 0));
        reply.readException();
        byte[] outArr = reply.createByteArray();
        check("out byte[] callback receives zero-filled byte[32] reply",
                outArr != null && outArr.length == 32);
        data.recycle();
        reply.recycle();

        // Ordinary callback whose last int exceeds MAX_OUT_ARRAY (64 KiB): no huge array written
        data = android.os.Parcel.obtain();
        reply = android.os.Parcel.obtain();
        data.writeInterfaceToken(desc);
        data.writeInt(100000);
        check("large last-int callback handled", l.transact(0x12, data, reply, 0));
        reply.readException();
        check("no oversized byte[] appended past writeNoException()", reply.dataSize() == 4);
        data.recycle();
        reply.recycle();
    }

    /** the mod's settings as HMG-API hands them over; made without android.jar's constructor, which only throws */
    static final class Settings extends org.json.JSONObject {
        java.util.Map<String, Object> m;

        @Override
        public Object opt(String key) {
            return m.get(key);
        }
    }

    static void settings(Object... kv) throws Exception {
        java.lang.reflect.Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Settings s = (Settings) ((sun.misc.Unsafe) f.get(null)).allocateInstance(Settings.class);
        s.m = new java.util.HashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) {
            s.m.put((String) kv[i], kv[i + 1]);
        }
        java.lang.reflect.Constructor<?> c = hmgapi.hook.ModContext.class.getDeclaredConstructor(
                String.class, String.class, java.io.File.class, org.json.JSONObject.class);
        c.setAccessible(true);
        Object m = c.newInstance("egmp-aa-ev", "0", new java.io.File("."), s);
        java.lang.reflect.Field on = hmgapi.hook.ModContext.class.getDeclaredField("enabled");
        on.setAccessible(true);
        on.set(m, true);
        HmgApiEntry.sMod = (hmgapi.hook.ModContext) m;
    }

    /** Maps' route data is read for learning too, not only for preconditioning */
    static void testRouteData() throws Exception {
        try {
            settings("preconditioning", false, "model_learning", true);
            check("preconditioning off, learning on: the route is read, nothing may start",
                    HmgApiEntry.routeDataOn() && !HmgApiEntry.precondOn());
            settings("preconditioning", true, "model_learning", false);
            check("preconditioning on, learning off: read", HmgApiEntry.routeDataOn() && HmgApiEntry.precondOn());
            settings("preconditioning", false, "model_learning", false);
            check("both off: not read", !HmgApiEntry.routeDataOn());
        } finally {
            HmgApiEntry.sMod = null;
        }
    }

    public static void main(String[] args) throws Exception {
        testWrites();
        testSensor();
        testLiveData();
        testNoHmgApi();
        testEvCheck();
        testRouteData();
        testLifecycle();
        testChargeCurve();
        testBcmListener();
        // the two builds on one unit (HMG-API doesn't enforce their conflicts for hook-only mods)
        try {
            java.io.File st = java.io.File.createTempFile("state", ".json");
            st.deleteOnExit();
            java.nio.file.Files.write(st.toPath(), ("{\"mods\": {\"egmp-aa-ev\": {\"enabled\": true}, "
                    + "\"egmp-aa-ev-standalone\": {\"enabled\": true}, \"wireless-carplay-aa\": {\"enabled\": true}}}").getBytes("UTF-8"));
            check("both builds and Wireless on: the standalone one stays off", HmgApiEntry.standDown("egmp-aa-ev-standalone", st));
            check("... the full one runs", !HmgApiEntry.standDown("egmp-aa-ev", st));
            java.nio.file.Files.write(st.toPath(), ("{\"mods\": {\"egmp-aa-ev\": {\"enabled\": true}, "
                    + "\"egmp-aa-ev-standalone\": {\"enabled\": true}, \"wireless-carplay-aa\": {\"enabled\": false}}}").getBytes("UTF-8"));
            check("both on, Wireless off (the full one can't run): the standalone one runs", !HmgApiEntry.standDown("egmp-aa-ev-standalone", st));
            java.nio.file.Files.write(st.toPath(), ("{\"mods\": {\"egmp-aa-ev-standalone\": {\"enabled\": true}, "
                    + "\"wireless-carplay-aa\": {\"enabled\": true}}}").getBytes("UTF-8"));
            check("standalone with the Wireless mod on (no full build): off, so the Wireless mod keeps its library patch",
                    HmgApiEntry.standDown("egmp-aa-ev-standalone", st));
            check("no state file: the standalone one runs", !HmgApiEntry.standDown("egmp-aa-ev-standalone", new java.io.File(st.getPath() + ".none")));
            // Wireless 3.0 has no turn-by-turn library patch (it moved to projection-tbt)
            java.nio.file.Files.write(st.toPath(), ("{\"mods\": {\"egmp-aa-ev-standalone\": {\"enabled\": true}, "
                    + "\"wireless-carplay-aa\": {\"enabled\": true, \"version\": \"2.2.0-rc.9\"}}}").getBytes("UTF-8"));
            check("Wireless 2.2.0-rc.9 on: the standalone one stays off", HmgApiEntry.standDown("egmp-aa-ev-standalone", st));
            java.nio.file.Files.write(st.toPath(), ("{\"mods\": {\"egmp-aa-ev-standalone\": {\"enabled\": true}, "
                    + "\"wireless-carplay-aa\": {\"enabled\": true, \"version\": \"3.0.0-beta.1\"}}}").getBytes("UTF-8"));
            check("Wireless 3.0.0-beta.1 on (no library patch): the standalone one runs", !HmgApiEntry.standDown("egmp-aa-ev-standalone", st));
            check("... and has no turn-by-turn mod to yield to", !HmgApiEntry.yieldRoute("egmp-aa-ev-standalone", st));
            java.nio.file.Files.write(st.toPath(), ("{\"mods\": {\"egmp-aa-ev-standalone\": {\"enabled\": true}, "
                    + "\"wireless-carplay-aa\": {\"enabled\": true, \"version\": \"3.0.0\"}, "
                    + "\"projection-tbt\": {\"enabled\": true, \"version\": \"1.0.0-beta.1\"}}}").getBytes("UTF-8"));
            check("Wireless 3.0.0 and projection-tbt on: the standalone one runs", !HmgApiEntry.standDown("egmp-aa-ev-standalone", st));
            check("... and its library patch goes on after projection-tbt's", HmgApiEntry.yieldRoute("egmp-aa-ev-standalone", st));
            check("... the full build's too (beside Wireless 3.0 it carries the route data patch as well)", HmgApiEntry.yieldRoute("egmp-aa-ev", st));
            java.nio.file.Files.write(st.toPath(), ("{\"mods\": {\"egmp-aa-ev-standalone\": {\"enabled\": true}, "
                    + "\"projection-tbt\": {\"enabled\": true}}}").getBytes("UTF-8"));
            check("projection-tbt alone (wired car): the standalone one runs", !HmgApiEntry.standDown("egmp-aa-ev-standalone", st));
            check("... and yields its route patch", HmgApiEntry.yieldRoute("egmp-aa-ev-standalone", st));
            // Wireless is the full build's optional requirement: the CarPlay half needs it, Android Auto doesn't
            check("... the full build alone with it (no Wireless): no CarPlay identity, the CarPlay half stays off",
                    !HmgApiEntry.identityHere(st));
            java.nio.file.Files.write(st.toPath(), ("{\"mods\": {\"egmp-aa-ev\": {\"enabled\": true}, "
                    + "\"wireless-carplay-aa\": {\"enabled\": true, \"version\": \"3.0.0\"}}}").getBytes("UTF-8"));
            check("Wireless 3.0.0 on: the CarPlay half runs", HmgApiEntry.identityHere(st));
            java.nio.file.Files.write(st.toPath(), ("{\"mods\": {\"egmp-aa-ev\": {\"enabled\": true}, "
                    + "\"wireless-carplay-aa\": {\"enabled\": false, \"version\": \"3.0.0\"}}}").getBytes("UTF-8"));
            check("Wireless 3.0.0 turned off: the CarPlay half stays off", !HmgApiEntry.identityHere(st));
            java.nio.file.Files.write(st.toPath(), ("{\"mods\": {\"egmp-aa-ev\": {\"enabled\": true}, "
                    + "\"wireless-carplay-aa\": {\"enabled\": true, \"version\": \"4.0.0\"}}}").getBytes("UTF-8"));
            check("Wireless 4.0.0 (out of the range): the CarPlay half stays off", !HmgApiEntry.identityHere(st));
            java.nio.file.Files.write(st.toPath(), ("{\"mods\": {\"egmp-aa-ev\": {\"enabled\": true}, "
                    + "\"wireless-carplay-aa\": {\"enabled\": true}}}").getBytes("UTF-8"));
            check("Wireless on, no version in the state: taken as here", HmgApiEntry.identityHere(st));
            check("no state file: taken as here (HMG-API checks the requirement)", HmgApiEntry.identityHere(new java.io.File(st.getPath() + ".none")));
            java.nio.file.Files.write(st.toPath(), ("{\"mods\": {\"egmp-aa-ev\": {\"enabled\": true}, "
                    + "\"carplay-identity\": {\"enabled\": true, \"version\": \"1.0.0-beta.1\"}}}").getBytes("UTF-8"));
            check("CarPlay Identity on, no Wireless (no Wi-Fi chip, wired CarPlay): the CarPlay half runs", HmgApiEntry.identityHere(st));
            java.nio.file.Files.write(st.toPath(), ("{\"mods\": {\"egmp-aa-ev\": {\"enabled\": true}, "
                    + "\"carplay-identity\": {\"enabled\": false, \"version\": \"1.0.0\"}, "
                    + "\"wireless-carplay-aa\": {\"enabled\": true, \"version\": \"3.0.0\"}}}").getBytes("UTF-8"));
            check("CarPlay Identity off, Wireless 3.0.0 on: taken as here (the CarPlay half asks both, logs if neither has it)", HmgApiEntry.identityHere(st));
            java.nio.file.Files.write(st.toPath(), ("{\"mods\": {\"egmp-aa-ev\": {\"enabled\": true}, "
                    + "\"carplay-identity\": {\"enabled\": true, \"version\": \"2.0.0\"}}}").getBytes("UTF-8"));
            check("CarPlay Identity 2.0.0 (out of the range): the CarPlay half stays off", !HmgApiEntry.identityHere(st));
            java.nio.file.Files.write(st.toPath(), ("{\"mods\": {\"egmp-aa-ev-standalone\": {\"enabled\": true}, "
                    + "\"projection-tbt\": {\"enabled\": false}}}").getBytes("UTF-8"));
            check("projection-tbt off: nothing to yield to", !HmgApiEntry.yieldRoute("egmp-aa-ev-standalone", st));
            check("Wireless version missing or not one: as before 3.0", HmgApiEntry.withTbt(null) && HmgApiEntry.withTbt("x.y"));
        } catch (java.io.IOException e) {
            check("state file for the two-builds checks: " + e, false);
        }
        System.out.println("ModTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
