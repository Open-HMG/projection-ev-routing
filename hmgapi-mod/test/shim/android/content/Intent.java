package android.content;

import java.util.HashMap;
import java.util.Map;

/** Host test shim: what Precond.toast puts in one (android.jar's throws "Stub!"). */
public class Intent {
    public static final String ACTION_SHUTDOWN = "android.intent.action.ACTION_SHUTDOWN";
    public final Map<String, Object> extras = new HashMap<String, Object>();
    private final String action;

    public Intent(String action) {
        this.action = action;
    }

    public String getAction() {
        return action;
    }

    public Intent putExtra(String name, String value) {
        extras.put(name, value);
        return this;
    }

    public Intent putExtra(String name, boolean value) {
        extras.put(name, value);
        return this;
    }
}
