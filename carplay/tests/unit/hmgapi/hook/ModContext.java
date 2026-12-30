package hmgapi.hook;
import java.util.*;
public class ModContext {
    public final String id="test";
    public final List<String> logs=Collections.synchronizedList(new ArrayList<String>()),errors=Collections.synchronizedList(new ArrayList<String>());
    public volatile boolean on=true;
    /** hook(): what mod.json declares */
    public boolean declared;
    public MethodHook hooked;
    public boolean enabled(){return on;}
    public void log(String s){logs.add(s);}
    public void error(String s,Throwable t){errors.add(t==null?s:s+": "+t);}
    public java.lang.reflect.Member hook(ClassLoader cl,String point,MethodHook h){if(!declared)throw new IllegalStateException(point);hooked=h;return null;}
}
