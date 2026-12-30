package hmgapi.vehicle;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A simulated car behind HMG-API's own Commands (the SDK's hmgapi-runtime.jar; in its
 * package, since the class isn't public), so that the preconditioning is tested against the
 * guards the car really has. PrecondSim drives it.
 */
public final class SimCar {
    public int ready = 1, setting = 2, indicator, pack = 5;
    public boolean unreadable;
    /** the car's own service breaks off in the middle of the next request */
    public boolean breaks;
    /** what the owner answered for the mod's commands: "yes", "no" or "" (not asked yet) */
    public String permission = "yes";
    public String model = "NEEV";
    public long now;
    /** what reached the car: "START km/min", "STOP" */
    public final List<String> sent = new ArrayList<String>();
    private int km, min;
    private final Commands commands;

    public SimCar() {
        commands = new Commands((Commands.Car) Proxy.newProxyInstance(SimCar.class.getClassLoader(),
                new Class<?>[] {Commands.Car.class}, new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method m, Object[] a) {
                        return call(m, a);
                    }
                }));
    }

    private Object call(Method m, Object[] a) {
        String n = m.getName();
        if (n.equals("conditioningRoute")) {
            km = (Integer) a[0];
        } else if (n.equals("conditioningTime")) {
            min = (Integer) a[0];
        } else if (n.equals("conditioningStation")) {
            sent.add((Integer) a[0] == 2 ? "START " + km + "/" + min : "STOP");
            if (breaks) {
                breaks = false;
                throw new IllegalStateException("simulated");
            }
        } else if (n.equals("ready")) {
            return unreadable ? -1 : ready;
        } else if (n.equals("conditioningSetting")) {
            return unreadable ? -1 : setting;
        } else if (n.equals("conditioningIndicator")) {
            return unreadable ? -1 : indicator;
        } else if (n.equals("packTempMin")) {
            return pack;
        } else if (n.equals("model")) {
            return model;
        } else if (n.equals("now")) {
            return now;
        } else if (n.equals("needsOk")) {
            return true;
        } else if (n.equals("answer")) {
            return permission;
        }
        Class<?> r = m.getReturnType();
        return r == boolean.class ? (Object) false : r == int.class ? (Object) 0 : r == long.class ? (Object) 0L : null;
    }

    /** as hmgapid answers a mod's service: "ok ...", else the text in an exception */
    public String command(String mod, String... args) throws Exception {
        String r = commands.handle(mod, "conditioning", args);
        if (!r.startsWith("ok")) {
            throw new Exception(r);
        }
        return r;
    }

    public Map<String, String> readings() {
        Map<String, String> m = new HashMap<String, String>();
        m.put("hv.ready", unreadable ? "-" : String.valueOf(ready));
        m.put("hv.conditioning", unreadable ? "-" : String.valueOf(setting));
        m.put("hv.conditioning_active", unreadable ? "-" : String.valueOf(indicator));
        return m;
    }

    public String holder() {
        return commands.conditioningBy;
    }

    public void newDrive() {
        commands.onNewSession();
    }

    public void tick(String... mods) {
        Map<String, Set<String>> declared = new HashMap<String, Set<String>>();
        for (String m : mods) {
            declared.put(m, Collections.singleton("conditioning"));
        }
        breaks = false;
        commands.tick(declared);
    }
}
