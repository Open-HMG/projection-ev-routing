package hmgapi.hook;
public final class Bridge {
    public static MethodHook hooked;
    public static void hookMethod(java.lang.reflect.Member m,MethodHook h){hooked=h;}
}
