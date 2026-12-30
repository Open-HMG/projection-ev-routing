package android.net;
public class LocalSocketAddress {
    public enum Namespace {ABSTRACT}
    public final String name;
    public LocalSocketAddress(String name,Namespace n){this.name=name;}
}
