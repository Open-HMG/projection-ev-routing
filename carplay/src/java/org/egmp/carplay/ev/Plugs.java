package org.egmp.carplay.ev;
// SPDX-License-Identifier: GPL-3.0-or-later
import android.util.Log;
/**
 * The car's plugs, from Android Auto's numbers to the CarPlay identification API's.
 *
 * The API's numbers changed: 1 is CHAdeMO in version 2 (the Wireless mod's) and CCS2 in
 * version 3 (CarPlay Identity's), so the version must be the running one's, never the constant
 * this was compiled with (EvRouting reads it).
 */
final class Plugs {
    private Plugs() {}
    /** Android Auto's EvConnectorType, as HmgApiEntry has them */
    static final int J1772=1,TYPE2=2,CHADEMO=3,CCS1=4,CCS2=5,NACS=14;
    /**
     * aa: Android Auto's EvConnectorType; apiVersion: CarPlayIdentification.API_VERSION of the
     * mod that runs. The API's connector types, each once, or null: the profile's plugs, as
     * before (EvRouting), for a version not known here and when nothing is left. A plug the
     * API has no number for (NACS in version 2) is left out, and logged.
     */
    static int[] apple(int[] aa,int apiVersion) {
        if(aa==null || apiVersion!=2 && apiVersion!=3)return null;
        int[] out=new int[aa.length];int n=0;
        for(int plug:aa){
            int kind=apiVersion==2?v2(plug):v3(plug);
            if(kind<0){Log.w("CarPlayEV","the iPhone isn't told about "+(plug==NACS?"the NACS plug":"plug "+plug)
                +": CarPlay identification version "+apiVersion+" has none"+(plug==NACS?" (CarPlay Identity has)":""));continue;}
            boolean had=false;for(int i=0;i<n;i++)had|=out[i]==kind;
            if(!had)out[n++]=kind;
        }
        return n==0?null:java.util.Arrays.copyOf(out,n);
    }
    /** version 2: one CCS and one AC, whichever kind */
    private static int v2(int plug){
        switch(plug){
            case CCS1:case CCS2:return 0;
            case CHADEMO:return 1;
            case J1772:case TYPE2:return 2;
            default:return -1;
        }
    }
    private static int v3(int plug){
        switch(plug){
            case CCS1:return 0;
            case CCS2:return 1;
            case J1772:return 2;
            case CHADEMO:return 3;
            case TYPE2:return 4;
            case NACS:return 7;   // the DC one: the car charges by it at Superchargers only
            default:return -1;
        }
    }
}
