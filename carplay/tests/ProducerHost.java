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
        Car(String profile,int override,boolean learned) throws Exception {super(null,profile,override,learned);}
        /** the iPhone asks for the status, as AppProvider starts it; then each poll after that many seconds */
        void begin(RelayState.Transport r){long id=++asks;newSession(id);startSession(id,RelayState.read(r,wantsConsumption()));}
        void next(RelayState.Transport r,int seconds){clock+=seconds*1000000000L;refresh(asks,r);}
        long asks;
        boolean startSession(RelayState.Learned learned){newSession(++asks);return startSession(asks,learned);}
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
    /** the relay service, as far as the CarPlay half asks it */
    static final class Relay implements RelayState.Transport {
        final java.util.Map<String,String> values=new java.util.HashMap<String,String>();
        boolean down;
        /** requests for the consumption */
        int asked;
        public String exchange(String request) throws Exception {
            if(down)throw new java.io.IOException("connection refused");
            String key=request.substring(4);if(key.equals("consumption"))asked++;
            return "ok "+values.get(key);
        }
    }
    /** the ten consumption values a status has */
    static double[] ten(VehicleSource.Snapshot s) throws Exception {
        JSONArray a=new JSONObject(new String(s.consumption,"UTF-8")).getJSONObject("vehicle_parameters").getJSONArray("vehicle_consumption_values_wh_per_m");
        double[] v=new double[a.length()];check(v.length==10,"ten values");for(int i=0;i<10;i++)v[i]=a.getDouble(i);return v;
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
        final String dc="0:230000 16264:235000 31471:228000 33359:135000 50354:135000 50983:70000 53501:48500 56648:33500 59795:25500 61684:17000 62943:12000";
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
        // the learned consumption: the ten values, and what may change them during a session
        JSONArray bundledValues=p.getJSONObject("consumption_contract").getJSONObject("vehicle_parameters").getJSONArray("vehicle_consumption_values_wh_per_m");
        Car plain=new Car(profile,0);plain.startSession(null);byte[] today=plain.poll().consumption;
        Relay relay=new Relay();relay.values.put("capacity_wh","-");relay.values.put("dc_curve","-");relay.values.put("consumption","1 - 0 0.0 15");
        Car mild=new Car(profile,0);mild.begin(relay);
        check(Arrays.equals(mild.poll().consumption,today) && mild.consumptionContract().equals(plain.consumptionContract()),"nothing learned and mild: byte for byte what was sent before");
        while(mild.takeBatterySelectionEvent()!=null){}
        // learned: the factor, kept for the session
        relay.values.put("consumption","1 203.2 41 0.0 15");
        mild.next(relay,10);check(mild.consumptionFactor()==1 && Arrays.equals(mild.poll().consumption,today),"learned during the session: not used in it");
        mild.begin(relay);double[] now=ten(mild.poll());
        check(Math.abs(mild.consumptionFactor()-0.9811)<0.0002,"... from the next one: "+mild.consumptionFactor());
        for(int i=0;i<10;i++)check(Math.abs(now[i]-bundledValues.getDouble(i)*mild.consumptionFactor())<0.00001,"every value times the factor");
        check(mild.takeBatterySelectionEvent().indexOf("consumption: the profile's x 0.981 (41 highway stretches")==0 && mild.takeBatterySelectionEvent()==null,"... logged once");
        JSONObject rest=new JSONObject(new String(mild.poll().consumption,"UTF-8")).getJSONObject("vehicle_parameters");
        check(rest.getDouble("vehicle_altitude_gain_consumption_wh_per_m")==6.35 && rest.getDouble("vehicle_auxiliary_power_w")==400 && rest.length()==4,"altitude and auxiliary as before");
        // the cold: once freely in the first two minutes, then in big steps and seldom
        Car winter=new Car(profile,0);relay.values.put("consumption","1 203.2 41 45.9 -7");winter.begin(relay);
        check(winter.coldWhPerKm()==45.9 && Math.abs(ten(winter.poll())[5]-(0.1721*winter.consumptionFactor()+0.0459))<0.00002,"the last drive's cold at the start, on top of the factor");
        relay.values.put("consumption","1 203.2 41 0.0 -");winter.next(relay,10);check(winter.coldWhPerKm()==45.9,"no temperature yet: the cold stays");
        relay.values.put("consumption","1 210.0 60 40.0 -5");winter.next(relay,50);
        check(winter.coldWhPerKm()==40 && Math.abs(winter.consumptionFactor()-0.9811)<0.0002,"today's temperature in the first two minutes: taken, the factor stays");
        relay.values.put("consumption","1 210.0 60 37.0 -4");winter.next(relay,20);check(winter.coldWhPerKm()==40,"... once only");
        String moved=null;for(String e;(e=winter.takeBatterySelectionEvent())!=null;)moved=e;
        check(moved!=null && moved.equals("consumption: the profile's x 0.981 (41 highway stretches, 203.2 Wh/km at 100 to 140 km/h), cold +40.0 Wh/km at -5 C"),"the log says what the session's factor came from, not what is learned by now: "+moved);
        relay.values.put("consumption","1 210.0 60 60.0 -9");for(int s=0;s<840;s+=10)winter.next(relay,10);
        check(winter.coldWhPerKm()==40,"a big step held for 15 minutes after the last change");
        for(int s=0;s<120;s+=10)winter.next(relay,10);check(winter.coldWhPerKm()==60,"... then taken");
        relay.values.put("consumption","1 210.0 60 45.4 -7");for(int s=0;s<3600;s+=10)winter.next(relay,10);
        check(winter.coldWhPerKm()==60,"14.6 Wh/km: never");
        relay.values.put("consumption","1 210.0 60 45.3 -7");for(int s=0;s<120;s+=10)winter.next(relay,10);
        check(winter.coldWhPerKm()==45.3,"14.7 Wh/km: taken");
        int before=relay.asked;for(int s=0;s<600;s+=10)winter.next(relay,10);
        check(relay.asked-before==10,"the relay is asked about the cold once a minute: "+(relay.asked-before));
        // after two minutes a small change isn't free, used or not
        Car steady=new Car(profile,0);relay.values.put("consumption","1 - 0 10.0 5");steady.begin(relay);
        for(int s=0;s<130;s+=10)steady.next(relay,10);relay.values.put("consumption","1 - 0 14.0 4");for(int s=0;s<3600;s+=10)steady.next(relay,10);
        check(steady.coldWhPerKm()==10,"a small change after two minutes: never");
        // cold, then mild again: the very bytes from before, not the values computed anew
        relay.values.put("consumption","1 - 0 0.0 15");steady.begin(relay);
        check(steady.coldWhPerKm()==0 && Arrays.equals(steady.poll().consumption,today),"mild again in the next session: byte for byte as before");
        // a temperature that comes late counts as the session's first, whenever it does
        Car late=new Car(profile,0);relay.values.put("consumption","1 - 0 0.0 -");late.begin(relay);
        for(int s=0;s<300;s+=10)late.next(relay,10);relay.values.put("consumption","1 - 0 45.9 -7");for(int s=0;s<60;s+=10)late.next(relay,10);
        check(late.coldWhPerKm()==45.9 && late.consumptionFactor()==1,"the first temperature after five minutes: taken");
        // the last drive's cold, no temperature yet, then today's after the two minutes: that one is the first
        for(double real:new double[]{47.6,11}){
            Car stale=new Car(profile,0);relay.values.put("consumption","1 - 0 0.0 15");stale.begin(relay);
            stale.next(relay,10);relay.values.put("consumption","1 - 0 0.0 -");for(int s=0;s<110;s+=10)stale.next(relay,10);
            relay.values.put("consumption","1 - 0 "+real+" -7");for(int s=0;s<70;s+=10)stale.next(relay,10);
            check(stale.coldWhPerKm()==real,"today's cold after a stored one, late: taken, "+real);
            relay.values.put("consumption","1 - 0 "+(real+5)+" -8");for(int s=0;s<3600;s+=10)stale.next(relay,10);
            check(stale.coldWhPerKm()==real,"... and the rules hold from there");
            // Google's app started again mid-drive: no temperature for a moment, but the cold in use is today's
            relay.values.put("consumption","1 - 0 0.0 -");for(int s=0;s<60;s+=10)stale.next(relay,10);
            relay.values.put("consumption","1 - 0 "+(real+5)+" -8");for(int s=0;s<3600;s+=10)stale.next(relay,10);
            check(stale.coldWhPerKm()==real,"... also after a value without a temperature");
        }
        // values that can't be right
        Car wrong=new Car(profile,0);relay.values.put("consumption","1 203.2 41 271 -40");wrong.begin(relay);
        check(Arrays.equals(wrong.poll().consumption,today) && wrong.takeBatterySelectionEvent()!=null,"a cold out of range: refused whole, the profile's values");
        String said=null;for(String e;(e=wrong.takeBatterySelectionEvent())!=null;)said=e;
        check(said!=null && said.indexOf("learned consumption not used")==0,"... logged: "+said);
        for(int s=0;s<100;s+=10)wrong.next(relay,10);check(wrong.takeBatterySelectionEvent()==null,"... once");
        relay.values.put("consumption","1 203.2 41 0.0 15");wrong.next(relay,10);check(wrong.consumptionFactor()<1,"... and a good one is still taken after it");
        // the phone again, and the relay down or saying nonsense: the profile's values, not the last session's
        for(int nonsense=0;nonsense<2;nonsense++){
            Car again=new Car(profile,0);relay.values.put("consumption","1 203.2 41 45.9 -7");again.begin(relay);again.poll();
            check(again.consumptionFactor()<1 && again.coldWhPerKm()==45.9,"a session with learned values");
            while(again.takeBatterySelectionEvent()!=null){}
            if(nonsense==1)relay.values.put("consumption","1 203.2 41 271 -40");else relay.down=true;
            again.clock+=3600000000000L;again.begin(relay);
            check(again.consumptionFactor()==1 && again.coldWhPerKm()==0 && Arrays.equals(again.poll().consumption,today),"the next one without: the profile's own bytes");
            said=again.takeBatterySelectionEvent();check(said!=null && said.indexOf(nonsense==1?"learned consumption not used":"consumption: the profile's, until")==0,"... logged: "+said);
            for(int s=0;s<60;s+=10)again.next(relay,10);
            check(again.consumptionFactor()==1 && again.coldWhPerKm()==0 && again.takeBatterySelectionEvent()==null,"... and kept, logged once");
            relay.down=false;relay.values.put("consumption","1 203.2 41 40.0 -5");again.next(relay,10);
            check(again.consumptionFactor()<1 && again.coldWhPerKm()==40,"... until the relay answers");
        }
        // the phone asks again while the earlier session's worker still waits for the relay: its late answer changes nothing
        for(int first=0;first<2;first++)for(int outage=0;outage<2;outage++){
            final Car raced=new Car(profile,0);final Relay link=new Relay();final boolean down=outage==1;final boolean[] once=new boolean[1];
            link.values.put("consumption","1 - 0 0.0 15");link.values.put("capacity_wh","-");link.values.put("dc_curve","-");
            RelayState.Transport slow=new RelayState.Transport(){public String exchange(String request) throws Exception {
                if(request.equals("get consumption") && !once[0]){once[0]=true;link.down=down;raced.begin(link);}   // the next session begins and has its answer first
                return request.equals("get consumption")?"ok 1 203.2 41 45.9 -7":request.equals("get capacity_wh")?"ok 62943 1":"ok "+dc;
            }};
            if(first==1)raced.begin(slow);   // late for its own start
            else {link.down=true;raced.begin(link);link.down=false;raced.next(slow,10);}   // ... or for a later poll
            String which=(first==1?"start":"refresh")+(down?", relay down since":"");
            check(once[0] && raced.asks==2,"the next session began in the middle: "+which);
            check(raced.consumptionFactor()==1 && raced.coldWhPerKm()==0 && Arrays.equals(raced.poll().consumption,today),"a late answer of the session before: consumption not taken, "+which);
            check(raced.batterySelection().indexOf("learned")<0,"... nor its battery, "+which);
            link.down=false;link.values.put("consumption","1 - 0 14.0 4");raced.next(link,10);
            check(raced.coldWhPerKm()==14,"... and the new session goes on as usual, "+which);
        }
        // the setting off: nothing asked, nothing changed
        Car off=new Car(profile,0,false);relay.asked=0;off.begin(relay);for(int s=0;s<600;s+=10)off.next(relay,10);
        check(Arrays.equals(off.poll().consumption,today) && relay.asked==0,"carplay_learned_consumption off: today's bytes, the relay isn't asked for it");
        off.startSession(off.asks,new RelayState.Learned(null,null,"1 203.2 41 45.9 -7",true));
        check(Arrays.equals(off.poll().consumption,today) && off.consumptionFactor()==1,"... and not taken if handed one");
        // a relay that isn't up yet: asked at each poll until it answers, then left alone
        Car boot=new Car(profile,0);relay.down=true;boot.begin(relay);check(boot.poll().values[1]==77400,"no relay: the profile meanwhile");
        relay.values.put("capacity_wh","62943 1");relay.values.put("dc_curve",dc);
        for(int i=0;i<5;i++)boot.next(relay,10);check(boot.batterySelection().indexOf("bms_")==0,"... still down");
        relay.down=false;boot.next(relay,10);
        check(boot.batterySelection().equals("learned_capacity_62943") && boot.consumptionFactor()<1 && boot.poll().values[1]==62943,"... up: the learned values, at the next poll");
        relay.values.put("capacity_wh","70000 1");relay.values.put("dc_curve",dc.replace("62943:","70000:"));
        for(int i=0;i<60;i++)boot.next(relay,10);check(boot.batterySelection().equals("learned_capacity_62943"),"... and then fixed for the session");
        boot.begin(relay);check(boot.batterySelection().equals("learned_capacity_70000"),"... the next session reads again");
        // a relay that has none answered: nothing changes later in this session
        Car first=new Car(profile,0);relay.values.put("capacity_wh","-");first.begin(relay);first.poll();
        relay.values.put("capacity_wh","70000 1");for(int i=0;i<60;i++)first.next(relay,10);
        check(first.batterySelection().indexOf("bms_")==0,"nothing learned at the start: the profile for the session");
        // a capacity and a curve read around a change don't fit: asked again, logged once
        Car torn=new Car(profile,0);relay.values.put("capacity_wh","62943 1");torn.begin(relay);
        check(torn.takeBatterySelectionEvent().indexOf("learned values not used")==0,"a curve of another capacity: not used");
        torn.next(relay,10);while((said=torn.takeBatterySelectionEvent())!=null)check(said.indexOf("not used")<0,"... logged once");
        relay.values.put("dc_curve",dc);torn.next(relay,10);check(torn.batterySelection().equals("learned_capacity_62943"),"... taken once they fit");
        // what the EV log is told
        VehicleSource.Snapshot sent=boot.poll();
        check(RelayState.statusLine(0,sent.values,sent.auxiliaryW,0.98114,45.9,21000).equals("tell carplay 0 50000 "+sent.values[2]+" 70000 206 "+Math.round(sent.auxiliaryW)+" 0.981 45.9 21000"),"the log's line: "+RelayState.statusLine(0,sent.values,sent.auxiliaryW,0.98114,45.9,21000));
        VehicleSource.Snapshot blind=VehicleSource.encode(0,77400,ch,co,null,null,Integer.valueOf(400),false);
        check(RelayState.statusLine(-3,blind.values,blind.auxiliaryW,1,0,-1).equals("tell carplay -3 -1 -1 77400 -1 400 1.0 0.0 -1"),"... without charge and range: "+RelayState.statusLine(-3,blind.values,blind.auxiliaryW,1,0,-1));
        relay.down=true;RelayState.tell(relay,"tell carplay 0");
        System.out.println("PASS producer fixtures, compiled capacity-profile selection, Hyundai SOC flooring, auxiliary averaging and hysteresis, the contracts from the learned model, the learned consumption, and subscription lifecycle");
    }
}
