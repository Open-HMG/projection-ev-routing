/* SPDX-License-Identifier: GPL-3.0-or-later
 * What the iPhone's RouteGuidanceUpdate (iAP2 0x5201) says about the next stop of Apple Maps'
 * route. It only reads the message. No libc, no allocation, no pointers kept.
 *
 * Wire form: parameters of {u16 length incl. these 4 bytes, u16 id, data}, big endian. A
 * group's data is parameters again.
 *    1 RouteGuidanceState u8     4 DestinationName utf-8    6 TimeRemaining u64 s
 *    7 DistanceRemaining u32 m  22 StopType u8             23 ChargingStationInfo, a group,
 *      repeated: 0 ConnectorType u8, 1 Voltage u16 V, 2 Power u32 W
 *   24/25/26 battery at arrival / departure / final waypoint, u32 Wh
 * The meanings are facts from other projects' documentation (NOTICE.md); no code of theirs is
 * here. That an iPhone sends 22-26 to these cars hasn't been seen on one yet.
 * The destination's name is only hashed, to notice another stop. It is never stored, logged or
 * handed on.
 */
typedef unsigned char u8;
typedef unsigned short u16;
typedef unsigned int u32;

#define RG_STATIONS 16
#define RG_BIT(id) (1u<<(id))
enum {P_STATE=1,P_NAME=4,P_SECONDS=6,P_METRES=7,P_STOP=22,P_STATION=23,P_ARRIVAL=24,P_DEPARTURE=25,P_FINAL=26};
enum {RG_OK=0,RG_BAD_ARG=-1,RG_SHORT=-2,RG_LENGTH=-3};
/* the largest payload a u16 message length can carry */
#define RG_MAX_PAYLOAD (65535-6)
#define RG_ENERGY (RG_BIT(P_ARRIVAL)|RG_BIT(P_DEPARTURE)|RG_BIT(P_FINAL))
#define RG_CHARGING (RG_BIT(P_STOP)|RG_BIT(P_STATION)|RG_ENERGY)

typedef struct {u32 watts;u16 volts;u8 type,has;} RgStation;      /* has: bit 0 type, 1 volts, 2 watts */
/* one message */
typedef struct {
    u32 have,odd;                /* RG_BIT(id): read; there, but not of the expected form (then not read) */
    u32 name_hash,name_len,seconds,metres,energy[3];
    u32 stations;                /* seen; the first RG_STATIONS are kept */
    u8 state,stop;
    RgStation st[RG_STATIONS];
} RgUpdate;
/* what the messages say together */
typedef struct {
    u32 updates,bad,odd;         /* messages that said something we read (NextStop's age counts from these),
                                    malformed ones dropped, ids ever odd */
    u32 stop_gen;                /* another number: another next stop. Not for new facts about the same one */
    u32 ends;                    /* routes that ended */
    u32 known;                   /* RG_BIT(id): there is a value for this stop (1 and 4: for this route) */
    u32 fresh;                   /* the stop type is this stop's */
    u32 name_hash,name_len,seconds,metres,energy[3],stations;
    u8 state,stop;
    RgStation st[RG_STATIONS];
} RgRoute;

static void rg_zero(void *p,u32 n){volatile u8 *b=(volatile u8*)p;while(n--)*b++=0;}
static u32 be16(const u8 *p){return (u32)p[0]<<8|p[1];}
static u32 be32(const u8 *p){return be16(p)<<16|be16(p+2);}

/* the next parameter of [p,end): 1 one, 0 none left, <0 malformed. data and n are always inside [p,end) */
static int rg_next(const u8 **at,const u8 *end,u32 *id,const u8 **data,u32 *n){
    const u8 *p=*at;u32 left=(u32)(end-p);
    if(!left)return 0;
    if(left<4)return RG_SHORT;
    u32 len=be16(p);
    if(len<4 || len>left)return RG_LENGTH;
    *id=be16(p+2);*data=p+4;*n=len-4;*at=p+len;
    return 1;
}
static void rg_keep(RgUpdate *u,const RgStation *s){
    if(!s->has)return;
    if(u->stations<RG_STATIONS)u->st[u->stations]=*s;
    u->stations++;
}
/* one group 23. A repeated member starts the next station, should a build put its list in one group. */
static int rg_station(const u8 *p,u32 n,RgUpdate *u){
    const u8 *end=p+n,*d;u32 id,len;int rc;RgStation s={0,0,255,0};
    while((rc=rg_next(&p,end,&id,&d,&len))>0){
        if(id>2)continue;                                   /* a later iOS: skipped */
        if(len!=(id==0?1u:id==1?2u:4u))return RG_LENGTH;
        if(s.has&(1u<<id)){rg_keep(u,&s);rg_zero(&s,sizeof s);s.type=255;}
        if(id==0)s.type=d[0];else if(id==1)s.volts=(u16)be16(d);else s.watts=be32(d);
        s.has|=(u8)(1u<<id);
    }
    if(rc<0)return rc;
    rg_keep(u,&s);
    return 0;
}
/* Whole message or nothing: a framing fault gives <0 and *u is not to be used. */
static int rg_parse(const u8 *p,int size,RgUpdate *u){
    if(!u)return RG_BAD_ARG;
    rg_zero(u,sizeof *u);
    if(size<0 || size>RG_MAX_PAYLOAD || (!p && size))return RG_BAD_ARG;
    if(!size)return RG_OK;
    const u8 *end=p+size,*d;u32 id,n;int rc;
    while((rc=rg_next(&p,end,&id,&d,&n))>0){
        u32 want;
        switch(id){
            case P_STATE:case P_STOP:want=1;break;
            case P_SECONDS:want=8;break;
            case P_METRES:case P_ARRIVAL:case P_DEPARTURE:case P_FINAL:want=4;break;
            case P_NAME:case P_STATION:want=n;break;
            default:continue;
        }
        u32 bit=RG_BIT(id);
        if(n!=want || (id!=P_STATION && (u->have&bit))){u->odd|=bit;continue;}
        u->have|=bit;
        switch(id){
            case P_STATE:u->state=d[0];break;
            case P_STOP:u->stop=d[0];break;
            case P_METRES:u->metres=be32(d);break;
            case P_SECONDS:u->seconds=be32(d)?0xffffffffu:be32(d+4);break;
            case P_NAME:{
                u32 h=2166136261u,k=0;
                while(k<n && d[k]){h=(h^d[k])*16777619u;k++;}
                u->name_hash=h;u->name_len=k;break;
            }
            case P_STATION:if(rg_station(d,n,u))u->odd|=bit;break;
            default:u->energy[id-P_ARRIVAL]=be32(d);
        }
    }
    if(rc<0)return rc;
    u->have&=~u->odd;
    return RG_OK;
}

/* no charging facts, and none of the stop type */
static void rg_no_stop(RgRoute *r){
    r->known&=~RG_CHARGING;r->fresh=0;r->stop=0;r->stations=0;
    rg_zero(r->energy,sizeof r->energy);rg_zero(r->st,sizeof r->st);
}
/* The next stop is another one, or may be: nothing said about the old one is taken for it,
 * its distance least of all (50 m from the last charger isn't "arrived" at the next). The
 * stop type stays known but not fresh, since a phone that sends only what changed may send
 * the new stop's stations without repeating it. */
static void rg_leave(RgRoute *r){
    r->known&=~(RG_BIT(P_STATION)|RG_ENERGY|RG_BIT(P_METRES)|RG_BIT(P_SECONDS));
    r->fresh=0;r->stations=0;r->metres=r->seconds=0;
    rg_zero(r->energy,sizeof r->energy);rg_zero(r->st,sizeof r->st);
}
/* The phone sends what changed, so values stay until replaced. Whenever it isn't clear that
 * the charging facts are this stop's, rg_dc_watts gives nothing. A message without one value
 * that could be read is no news: the old ones must go on ageing. */
static void rg_apply(RgRoute *r,const RgUpdate *u){
    if(u->have)r->updates++;
    r->odd|=u->odd;
    r->known&=~(u->odd&(RG_BIT(P_STATE)|RG_BIT(P_METRES)|RG_BIT(P_SECONDS)));
    if(u->have&RG_BIT(P_STATE)){
        if(!u->state){                                     /* no route: nothing of the old one is kept */
            if(r->known&~RG_BIT(P_STATE) || r->state){r->stop_gen++;r->ends++;}
            rg_no_stop(r);r->known=RG_BIT(P_STATE);r->state=0;
            r->name_hash=r->name_len=r->seconds=r->metres=0;
            return;
        }
        r->state=u->state;
    }
    int renamed=(u->have&RG_BIT(P_NAME)) && (r->known&RG_BIT(P_NAME))
        && (r->name_hash!=u->name_hash || r->name_len!=u->name_len);
    /* a new leg to a stop with the same name: near the old one, then suddenly far */
    int jumped=(u->have&RG_BIT(P_METRES)) && (r->known&RG_BIT(P_METRES))
        && r->metres<=1000 && u->metres>r->metres && u->metres-r->metres>1000;
    if(renamed || jumped)r->stop_gen++;
    if(renamed || jumped || (u->odd&RG_BIT(P_NAME)))rg_leave(r);
    if(u->have&RG_BIT(P_NAME)){r->name_hash=u->name_hash;r->name_len=u->name_len;}
    if(u->odd&RG_CHARGING)rg_no_stop(r);
    else{
        /* the type alone, said again or now certain: still this stop's stations and energy.
         * Another stop has dropped them above. */
        if(u->have&RG_BIT(P_STOP)){r->stop=u->stop;r->fresh=1;}
        if(u->have&RG_BIT(P_STATION)){
            r->stations=u->stations;
            for(u32 i=0;i<RG_STATIONS;i++)r->st[i]=u->st[i];
            if(r->known&RG_BIT(P_STOP))r->fresh=1;
        }
        for(u32 i=0;i<3;i++)if(u->have&RG_BIT(P_ARRIVAL+i))r->energy[i]=u->energy[i];
        r->known|=u->have&RG_CHARGING;
    }
    if(u->have&RG_BIT(P_METRES))r->metres=u->metres;
    if(u->have&RG_BIT(P_SECONDS))r->seconds=u->seconds;
    r->known|=u->have&~RG_CHARGING;
}
/* 0 CCS1, 1 CCS2, 3 CHAdeMO, 5 GB/T DC, 7 NACS DC. 2, 4, 6, 8 are AC; above 8 is unknown: not DC */
static int rg_dc_type(u8 t){return t==0 || t==1 || t==3 || t==5 || t==7;}
/* the strongest DC connector at a stop the phone means to charge at (2 uncertain, 3 expected), else 0 */
static u32 rg_dc_watts(const RgRoute *r){
    u32 best=0,need=RG_BIT(P_STATE)|RG_BIT(P_STOP)|RG_BIT(P_STATION);
    if(!r->fresh || (r->known&need)!=need || !r->state || (r->stop!=2 && r->stop!=3))return 0;
    for(u32 i=0;i<r->stations && i<RG_STATIONS;i++)
        if((r->st[i].has&5)==5 && rg_dc_type(r->st[i].type) && r->st[i].watts>best)best=r->st[i].watts;
    return best>2000000?0:best;                            /* over 2 MW is no charger: a wrong reading */
}
