package android.os;
public class Binder implements IBinder {
    public String getInterfaceDescriptor(){return null;}
    public boolean pingBinder(){return true;}
    public boolean isBinderAlive(){return true;}
    public IInterface queryLocalInterface(String d){return null;}
    public void dump(java.io.FileDescriptor f,String[] a){}
    public void dumpAsync(java.io.FileDescriptor f,String[] a){}
    public boolean transact(int c,Parcel d,Parcel r,int f){return false;}
    public void linkToDeath(DeathRecipient r,int f){}
    public boolean unlinkToDeath(DeathRecipient r,int f){return true;}
}
