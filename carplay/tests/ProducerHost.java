package org.egmp.carplay.ev.app;
// SPDX-License-Identifier: GPL-3.0-or-later
import org.json.*;
import java.nio.file.*;
import java.util.Arrays;
public final class ProducerHost {
    /** the car's values, for poll() */
    static final class Car extends VehicleSource {
        int capacity=77400,energy=0xffff,climate=10,heater=0;
        long clock=1000000000L;
        Car(String profile,int override) throws Exception {super(null,profile,override);}
        long now(){return clock;}
        /** a poll this many seconds after the last one */
        Snapshot after(int seconds) throws Exception {clock+=seconds*1000000000L;return poll();}
        Object[] display(){return new Object[]{Double.valueOf(50),Integer.valueOf(206)};}
        int hev(int transaction,Integer flag) throws java.io.IOException {
            if(transaction==27)return 2;
            switch(flag.intValue()){
                case 0x35:return capacity/2;
                case 0x31:return energy;
                case 0x4f:if(climate==-2)throw new java.io.IOException("HEV refused");return climate;
                case 0x43:return heater;
                default:return 5;
            }
        }
    }
    /** the auxiliary power a status has */
    static double co(VehicleSource.Snapshot s) throws Exception {return new JSONObject(new String(s.consumption,"UTF-8")).getJSONObject("vehicle_parameters").getDouble("vehicle_auxiliary_power_w");}
    static void check(boolean ok,String name){if(!ok)throw new AssertionError(name);}
    public static void main(String[] args) throws Exception {
        JSONArray fixtures=new JSONArray(new String(Files.readAllBytes(Paths.get(args[0])),"UTF-8"));
        for(int i=0;i<fixtures.length();i++){
            JSONObject f=fixtures.getJSONObject(i);JSONArray s=f.getJSONArray("sample");int[] expected=new int[9];for(int n=0;n<9;n++)expected[n]=s.getInt(n);
            VehicleSource.Snapshot actual=VehicleSource.encode(expected[0],expected[1],f.getString("charging"),f.getString("consumption"),expected[7]==1?Double.valueOf(expected[3]/1000.0):null,expected[7]==1?Integer.valueOf(expected[4]):null,null,false);
            check(Arrays.equals(expected,actual.values),f.getString("name"));
            check(new JSONObject(new String(actual.charging,"UTF-8")).toString().equals(new JSONObject(f.getString("charging")).toString()),"charging");
            check(new JSONObject(new String(actual.consumption,"UTF-8")).toString().equals(new JSONObject(f.getString("consumption")).toString()),"consumption");
        }
        check(VehicleSource.auxiliary(0,31,0,0)==310,"observed auxiliary");
        check(VehicleSource.auxiliary(26,24,10,20)==2960,"mixed auxiliary");
        check(VehicleSource.auxiliary(0,0,0,0)==0,"zero auxiliary");
        check(VehicleSource.displayedSoc(0)==0 && VehicleSource.displayedSoc(0.5)==0,"floor zero half-step");
        check(VehicleSource.displayedSoc(74)==74 && VehicleSource.displayedSoc(74.5)==74,"floor display SOC");
        check(VehicleSource.displayedSoc(99.5)==99 && VehicleSource.displayedSoc(100)==100,"floor upper half-step");
        for(double bad:new double[]{-0.5,100.5,Double.NaN,Double.POSITIVE_INFINITY})try{VehicleSource.displayedSoc(bad);throw new AssertionError("accepted invalid SOC");}catch(IllegalArgumentException expected){}
        VehicleSource.AuxiliaryAverage avg=new VehicleSource.AuxiliaryAverage(400);
        for(int i=0;i<6;i++)check(avg.update(Integer.valueOf(300+i*10),i*10000000000L)==400,"hold auxiliary during first minute");
        check(avg.update(Integer.valueOf(1000),60000000000L)==325 && avg.hasAverage(),"publish rounded one-minute average");
        check(avg.update(null,70000000000L)==325,"hold published auxiliary on missing sample");
        check(avg.update(Integer.valueOf(1049),120000000000L)==1000,"publish available samples only");
        String profile=new String(Files.readAllBytes(Paths.get(args[1])),"UTF-8");
        new VehicleSource(null,profile);
        VehicleSource forced=new VehicleSource(null,profile,84000);
        check(forced.batterySelection().equals("settings_override_profile_84000"),"settings override selects compiled 84 kWh profile");
        check(forced.takeBatterySelectionEvent().indexOf("profile=84000 Wh")>=0 && forced.takeBatterySelectionEvent()==null,"settings override logs selection once");
        JSONObject p=new JSONObject(profile);
        String ch=p.getJSONObject("charging_contract").toString(),co=p.getJSONObject("consumption_contract").toString();
        JSONObject variants=p.getJSONObject("capacity_profiles");
        check(p.getJSONArray("supported_capacities_wh").toString().equals("[58000,72600,77400,84000]"),"Ioniq 5 compiled capacity list");
        JSONObject scaledValues=variants.getJSONObject("84000").getJSONObject("charging_contract").getJSONObject("vehicle_parameters");
        check(scaledValues.getJSONArray("vehicle_energy_axis_wh").getInt(10)==84000,"compiled capacity energy axis");
        check(scaledValues.getJSONArray("energy_w_per_h").getInt(20)==83620,"compiled secondary Wh axis");
        check(scaledValues.getJSONArray("vehicle_charge_axis_w").getInt(1)==235000,"compiled capacity does not scale charging power");
        JSONObject selected=new JSONObject(VehicleSource.selectCharging(variants,58000)).getJSONObject("vehicle_parameters");
        check(selected.getJSONArray("vehicle_energy_axis_wh").getInt(10)==58000,"runtime selects compiled 58 kWh profile");
        check(VehicleSource.selectCapacity(variants,77360)==77400,"capacity tolerance selects 77.4 kWh");
        check(VehicleSource.selectCapacity(variants,71600)==72600,"capacity tolerance accepts boundary");
        try{VehicleSource.selectCapacity(variants,71599);throw new AssertionError("accepted capacity outside tolerance");}catch(java.io.IOException expected){check(expected.getMessage().indexOf("difference=1001 Wh")>=0,"capacity tolerance diagnostic");}
        JSONObject tied=new JSONObject();tied.put("58000",new JSONObject());tied.put("60000",new JSONObject());
        try{VehicleSource.selectCapacity(tied,59000);throw new AssertionError("accepted tied capacity");}catch(java.io.IOException expected){check(expected.getMessage().indexOf("reported=59000 Wh")>=0 && expected.getMessage().indexOf("ambiguous tie")>=0,"capacity tie diagnostic");}
        try{VehicleSource.selectCharging(variants,63000);throw new AssertionError("accepted unsupported capacity");}catch(java.io.IOException expected){check(expected.getMessage().indexOf("capacity_wh=63000")>=0,"unsupported capacity diagnostic");}
        VehicleSource unlisted=new VehicleSource(null,profile,63000);
        check(unlisted.batterySelection().equals("automatic_bms") && unlisted.takeBatterySelectionEvent().indexOf("no 63000 Wh profile")>=0,"an override without a profile: automatic, logged");
        String ev6Profile=new String(Files.readAllBytes(Paths.get(args[2])),"UTF-8");
        check(new VehicleSource(null,ev6Profile,72600).batterySelection().equals("automatic_bms"),"EV6 with the Ioniq 5's 72.6 kWh setting: automatic");
        Car ev6=new Car(ev6Profile,72600);ev6.capacity=77400;
        ev6.startSession(null);check(ev6.poll().values[1]==77400,"... and it gets the BMS capacity's profile");
        check(ev6.takeBatterySelectionEvent().indexOf("setting not used: no 72600 Wh profile")>=0,"... the setting left out is still logged after the first status");
        check(ev6.takeBatterySelectionEvent().indexOf("source=BMS")>=0 && ev6.takeBatterySelectionEvent()==null,"... then what was taken instead, once each");
        String ioniq6Profile=new String(Files.readAllBytes(Paths.get(args[4])),"UTF-8");
        VehicleSource ioniq6=new VehicleSource(null,ioniq6Profile,53000);
        check(ioniq6.batterySelection().equals("settings_override_profile_53000"),"Ioniq 6 selects compiled 53 kWh profile");
        JSONObject i6=new JSONObject(ioniq6Profile);
        check(i6.getJSONArray("supported_capacities_wh").toString().equals("[53000,77400]"),"Ioniq 6 compiled capacity list");
        check(i6.getJSONObject("capacity_profiles").getJSONObject("77400").getJSONObject("charging_contract").getJSONObject("vehicle_parameters").getJSONArray("vehicle_charge_axis_w").getInt(2)==233000,"Ioniq 6 charging peak");
        VehicleSource.Snapshot held=VehicleSource.encode(0,77400,ch,co,Double.valueOf(50),Integer.valueOf(206),Integer.valueOf(310),false);
        check(held.auxiliarySource.equals("profile_default") && held.auxiliaryW==310,"profile auxiliary before first average");
        check(VehicleSource.fresh(1,15000000001L) && !VehicleSource.fresh(1,15000000002L) && !VehicleSource.fresh(2,1),"sample freshness");
        Subscription gate=new Subscription();gate.connected(3);long a=gate.start();check(gate.current(a),"start");
        check(gate.start()==a,"duplicate start idempotent");check(!gate.disconnected(4) && gate.current(a),"unrelated component");
        gate.stop();check(!gate.current(a),"stop invalidates worker");long b=gate.start();check(b!=a && gate.current(b),"rapid resubscribe");
        gate.connected(5);check(!gate.current(b),"new transport invalidates old worker");long c=gate.start();check(gate.disconnected(5) && !gate.current(c),"matching disconnect");
        gate.close();check(gate.start()==0,"closed provider cannot restart");
        // auxiliary hysteresis: after the first average, only a change of AUXILIARY_STEP_W or more is sent
        VehicleSource.AuxiliaryAverage hy=new VehicleSource.AuxiliaryAverage(400);
        hy.update(Integer.valueOf(1000),0);check(hy.update(null,60000000000L)==1000,"first average sent as before");
        hy.update(Integer.valueOf(1300),61000000000L);check(hy.update(null,121000000000L)==1000,"300 W change held");
        hy.update(Integer.valueOf(1400),122000000000L);check(hy.update(null,182000000000L)==1400,"400 W change sent");
        hy.update(Integer.valueOf(1100),183000000000L);check(hy.update(null,243000000000L)==1400,"300 W drop held");
        // the contracts from the Android Auto half's model (ModelContracts)
        check(ModelContracts.altitudeGainWhPerM(2200,0.06)==6.35 && ModelContracts.altitudeLossWhPerM(2200,0.06)==5.63,"altitude from mass and drivetrain loss");
        JSONObject derived=new JSONObject(co).getJSONObject("vehicle_parameters");
        check(derived.getDouble("vehicle_altitude_gain_consumption_wh_per_m")==6.42,"profile still holds the copied altitude");
        VehicleSource auto=new VehicleSource(null,profile);
        JSONObject autoCo=new JSONObject(new String(VehicleSource.encode(0,77400,ch,auto.consumptionContract(),null,null,null,false).consumption,"UTF-8")).getJSONObject("vehicle_parameters");
        check(autoCo.getDouble("vehicle_altitude_gain_consumption_wh_per_m")==6.35 && autoCo.getDouble("vehicle_altitude_loss_consumption_wh_per_m")==5.63,"sent consumption contract has the derived altitude");
        check(autoCo.getJSONArray("vehicle_consumption_values_wh_per_m").toString().equals(p.getJSONObject("consumption_contract").getJSONObject("vehicle_parameters").getJSONArray("vehicle_consumption_values_wh_per_m").toString()),"the 10 consumption positions untouched");
        String dc="0:230000 16264:235000 31471:228000 33359:135000 50354:135000 50983:70000 53501:48500 56648:33500 59795:25500 61684:17000 62943:12000";
        check(ModelContracts.capacity("62943 1")==62943 && ModelContracts.capacity("-")==0 && ModelContracts.capacity(null)==0 && ModelContracts.capacity("900 1")==0,"learned capacity parsed");
        check(auto.useLearned(new RelayState.Learned("62943 1",dc)),"learned capacity and curve used");
        check(auto.batterySelection().equals("learned_capacity_62943"),"battery source names the learned capacity");
        check(auto.takeBatterySelectionEvent().indexOf("learned capacity=62943 Wh")>=0,"learned selection logged");
        JSONObject gen=new JSONObject(auto.chargingContract()).getJSONObject("vehicle_parameters");
        check(gen.getJSONArray("vehicle_energy_axis_wh").getInt(10)==62943 && gen.getJSONArray("vehicle_charge_axis_w").getInt(3)==135000,"generated charging contract from the DC curve");
        check(gen.getJSONArray("energy_w_per_h").length()==21 && gen.getJSONArray("energy_w_per_h").getInt(20)==Math.round(77050.0*62943/77400.0),"energy_w_per_h scaled by capacity as today");
        check(gen.getDouble("efficiency_factor")==0.95 && new JSONObject(auto.chargingContract()).getInt("model_id")==12582922,"efficiency and model id kept");
        check(auto.useLearned(new RelayState.Learned(null,null)) && auto.batterySelection().equals("learned_capacity_62943"),"nothing read later: the learned values stay");
        check(auto.useLearned(new RelayState.Learned("62943 1","0:1 1:2")) && auto.takeBatterySelectionEvent().indexOf("not used")>=0,"a bad curve isn't used, logged");
        VehicleSource fresh=new VehicleSource(null,profile);
        check(!fresh.useLearned(new RelayState.Learned(null,dc)) && fresh.batterySelection().equals("automatic_bms"),"no learned capacity: the bundled profiles as before");
        check(!fresh.useLearned(new RelayState.Learned("62943 1",dc.replace("62943:12000","70000:12000"))),"a curve that doesn't end at the capacity isn't used");
        VehicleSource chosen=new VehicleSource(null,profile,84000);
        check(!chosen.useLearned(new RelayState.Learned("62943 1",dc)) && chosen.batterySelection().equals("settings_override_profile_84000"),"the owner's capacity override wins over the learned one");
        VehicleSource.Snapshot bms=VehicleSource.encode(0,62943,ch,co,Double.valueOf(50),Integer.valueOf(206),null,false,"learned",Integer.valueOf(29800));
        check(bms.values[2]==29800 && bms.values[3]==50000,"current energy from the BMS available energy, SOC as shown");
        check(VehicleSource.encode(0,62943,ch,co,Double.valueOf(50),Integer.valueOf(206),null,false,"learned",Integer.valueOf(70000)).values[2]==62943,"energy capped at the capacity");
        check(ModelContracts.availableWh(14900,62943)==29800 && ModelContracts.availableWh(0xffff,62943)==-1 && ModelContracts.availableWh(0,62943)==-1 && ModelContracts.availableWh(40000,62943)==-1,"BMS available energy decoded, invalid refused");
        for(String bad:new String[]{null,"",dc.substring(0,dc.lastIndexOf(' ')),dc.replace("0:230000","100:230000"),dc.replace("33359:135000","30000:135000"),dc.replace("17000","17")})
            try{ModelContracts.parseCurve(bad,62943);throw new AssertionError("accepted DC curve "+bad);}catch(IllegalArgumentException expected){}
        // one invalid auxiliary value costs the sample, not the BMS energy
        Car car=new Car(profile,0);car.useLearned(new RelayState.Learned("62943 1",dc));car.energy=14900;
        check(car.poll().values[2]==29800,"BMS energy with good auxiliary values");
        car.heater=0xff;check(car.poll().values[2]==29800,"BMS energy with a battery heater that isn't sent");
        car.heater=0;car.climate=0xffff;check(car.poll().values[2]==29800,"BMS energy with no climate power");
        car.climate=-2;check(car.poll().values[2]==29800,"BMS energy with the climate power unreadable");
        car.energy=0xffff;check(car.poll().values[2]==31472,"no BMS energy: SOC x capacity");
        // the same with learned values
        Car ev6Learned=new Car(ev6Profile,72600);
        check(ev6Learned.startSession(new RelayState.Learned("62943 1",dc)) && ev6Learned.poll().values[1]==62943,"a setting left out: the learned capacity is used");
        check(ev6Learned.takeBatterySelectionEvent().indexOf("setting not used: no 72600 Wh profile")>=0
            && ev6Learned.takeBatterySelectionEvent().indexOf("learned capacity=62943 Wh")>=0 && ev6Learned.takeBatterySelectionEvent()==null,"... and both are logged");
        // the auxiliary averages, when the iPhone asks for the status again
        Car aux=new Car(profile,0);aux.climate=140;aux.startSession(null);double standard=co(aux.poll());
        check(co(aux.after(10))==standard && co(aux.after(60))==2950,"first average after a minute: "+standard);
        aux.startSession(null);check(co(aux.after(10))==2950,"asked again mid-drive: the average stays");
        aux.climate=-2;for(int i=0;i<30;i++)aux.after(10);
        aux.startSession(null);check(co(aux.after(10))==2950,"... five minutes after the last sample too");
        aux.climate=40;aux.clock+=601000000000L;aux.startSession(null);
        VehicleSource.Snapshot next=aux.poll();check(co(next)==standard && next.auxiliarySource.equals("profile_default"),"the next drive: the profile's default, not the last drive's average");
        check(co(aux.after(60))==950,"... and its first average is from its own samples");
        // a BMS capacity no bundled profile matches
        Car other=new Car(profile,0);other.capacity=63000;
        for(int i=0;i<2;i++)try{other.poll();throw new AssertionError("unmatched capacity taken at once");}catch(java.io.IOException expected){check(expected.getMessage().indexOf("reported=63000 Wh")>=0,"unmatched capacity diagnostic");}
        VehicleSource.Snapshot est=other.poll();JSONObject ev=new JSONObject(new String(est.charging,"UTF-8")).getJSONObject("vehicle_parameters");
        check(est.values[1]==63000 && ev.getJSONArray("vehicle_energy_axis_wh").getInt(10)==63000 && est.values[2]==31500,"the third time: the capacity the BMS reports, not a profile's");
        check(ev.getJSONArray("vehicle_charge_axis_w").toString().equals(variants.getJSONObject("58000").getJSONObject("charging_contract").getJSONObject("vehicle_parameters").getJSONArray("vehicle_charge_axis_w").toString()),"... with the nearest profile's powers");
        check(est.batterySource.equals("bms_evenergycapa_reported_63000_estimated_from_58000") && other.takeBatterySelectionEvent().indexOf("estimated")>=0 && other.takeBatterySelectionEvent()==null,"... said to be an estimate, once");
        other.capacity=63002;check(other.poll().values[1]==63000,"... and kept");
        Car jumpy=new Car(profile,0);
        for(int i=0;i<6;i++){jumpy.capacity=63000+2000*(i%2);try{jumpy.poll();throw new AssertionError("took a capacity that keeps changing");}catch(java.io.IOException expected){}}
        jumpy.capacity=77360;check(jumpy.poll().values[1]==77400,"a matching capacity is taken at once");
        for(int bad:new int[]{20000,130000}){Car no=new Car(profile,0);no.capacity=bad;for(int i=0;i<5;i++)try{no.poll();throw new AssertionError("took "+bad+" Wh");}catch(java.io.IOException expected){}}
        check(VehicleSource.nearestCapacity(tied,59000)==58000 && VehicleSource.nearestCapacity(variants,80700)==77400,"of two as near, the smaller");
        for(int wh:new int[]{58000,72600,84000}){
            JSONObject made=new JSONObject(new Car(profile,0).estimatedCharging(77400,wh)),bundled=variants.getJSONObject(String.valueOf(wh)).getJSONObject("charging_contract");
            for(String k:new String[]{"vehicle_energy_axis_wh","vehicle_charge_axis_w","energy_w_per_h"}){
                JSONArray m=made.getJSONObject("vehicle_parameters").getJSONArray(k),n=bundled.getJSONObject("vehicle_parameters").getJSONArray(k);
                check(m.length()==n.length(),k);for(int i=0;i<m.length();i++)check(Math.abs(m.getDouble(i)-n.getDouble(i))<=1,"scaling gives the bundled "+wh+" Wh variant: "+k);
            }
        }
        System.out.println("PASS producer fixtures, compiled capacity-profile selection, Hyundai SOC flooring, auxiliary averaging and hysteresis, the contracts from the learned model, and subscription lifecycle");
    }
}
