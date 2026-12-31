package hmgapi.hook;
import java.lang.reflect.*;
import java.util.*;
public final class Points {
    public static final Object LOCK=new Object();
    /** route guidance: the iAP2 service's own flag */
    public static int offered;
    public static final Set<String> MISSING=new HashSet<String>();
    public static boolean has(String id){return !MISSING.contains(id);}
    public static Object get(ClassLoader cl,String id,Object target){
        if("iap2.service.native_lock".equals(id))return LOCK;
        throw new IllegalArgumentException(id);
    }
    public static Object call(ClassLoader cl,String id,Object target,Object... args){return new android.os.Binder();}
    public static Method method(ClassLoader cl,String id){return null;}
    public static Field field(ClassLoader cl,String id){try{return Points.class.getField("offered");}catch(NoSuchFieldException e){throw new IllegalStateException(e);}}
}
