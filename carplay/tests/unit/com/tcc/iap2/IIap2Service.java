package com.tcc.iap2;
public interface IIap2Service extends android.os.IInterface {
    boolean Iap2SvcInit(IIap2Listener listener,Iap2ListenerInfo info) throws android.os.RemoteException;
    boolean Iap2SvcStopMain(IIap2Listener listener) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IIap2Service {
        /** the listener that is registered */
        public static volatile IIap2Listener listener;
        public static IIap2Service asInterface(android.os.IBinder b){return new Stub(){
            public android.os.IBinder asBinder(){return this;}
            public boolean Iap2SvcInit(IIap2Listener l,Iap2ListenerInfo i){listener=l;return true;}
            public boolean Iap2SvcStopMain(IIap2Listener l){listener=null;return true;}
        };}
    }
}
