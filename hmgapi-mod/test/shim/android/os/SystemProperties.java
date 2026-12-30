package android.os;

import java.util.HashMap;
import java.util.Map;

/** Host test shim: empty, unless a test sets one. */
public final class SystemProperties {
    public static final Map<String, String> props = new HashMap<String, String>();

    private SystemProperties() {}

    public static String get(String key, String def) {
        String v = props.get(key);
        return v == null ? def : v;
    }
}
