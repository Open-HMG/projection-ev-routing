/* SPDX-License-Identifier: GPL-3.0-or-later
 * Reads 0x5201 before the stock parser and asks for the charging facts in 0x5200.
 * Two pointers in the loaded libiap2session.so change, no code:
 *   receive: the handler in iAP2CtlHandleMsgFuncList's 0x5201 row (.data, writable)
 *   request: the GOT slot the stock start takes its packet builder from (.got, read-only
 *            after relocation, so that one page is opened and closed again)
 * Both stock functions always still run, with the arguments they were given. HMG-API doesn't
 * see changes like these: a pointer that isn't the stock one is another mod's and is left alone.
 *
 * rg_arm, rg_forget and rg_read are called with the Java service's native lock held. The
 * library's own threads run rg_tap and rg_start at any time; rg_mutex is between them and
 * those three, and is never held while stock runs.
 */
#include "rg_parse.c"
#ifdef RG_HOST
typedef unsigned long uptr;
#else
typedef u32 uptr;
#endif
typedef struct {uptr name,command,name2,reply,handler,builder;} RgRow;            /* 24 bytes on the unit */
typedef struct {u16 used,id,type,pad;uptr init,length,done,children;} RgParam;    /* 24 bytes on the unit */
typedef int (*RgHandler)(uptr,uptr,const u8*,int);
typedef uptr (*RgStart)(uptr,uptr,uptr,uptr,uptr);
typedef void *(*RgLookup)(u16,u16,u16*,void*,int*);
typedef uptr (*RgBuilder)(uptr,uptr,uptr,uptr,uptr,void*,uptr,const char*,RgLookup);
typedef struct {
    RgRow *rows;u32 row_count;
    uptr *start_slot;
    const RgParam *start_table;                                                    /* 4 rows: ids 0,3,1,2 */
    RgHandler update;RgStart start;RgLookup lookup;RgBuilder build;
    void *(*context)(uptr);
    int (*lock)(void*),(*unlock)(void*),(*protect)(void*,uptr,int);
    u32 index_offset;                                                              /* context: component list position */
} RgApi;
enum {RG_OFF=0,RG_ASK=2};
enum {RG_NO_API=-30,RG_NO_ROW=-31,RG_ROW_TAKEN=-32,RG_SLOT_TAKEN=-33,RG_TABLE=-34,RG_PROTECT=-35,RG_MODE=-36};
#define RG_START 0x5200
#define RG_UPDATE 0x5201

static RgApi rg_api;                                                               /* set once: a call may still be in rg_tap */
static RgRow *rg_row;                                                              /* 0: not armed */
static int rg_mode;
static u32 rg_mutex;                                                               /* bionic: 0 is an unlocked mutex */
static RgRoute rg_route;
static void *rg_session;                                                           /* the control context rg_route is of */
static u32 rg_asked,rg_plain,rg_waiting;                                           /* starts with 4+5; without; any, since an update */

/* nothing known, as at the start of a session. Its next stop is a new one. */
static void rg_clear(void){
    u32 gen=rg_route.stop_gen,ends=rg_route.ends;
    rg_zero(&rg_route,sizeof rg_route);
    rg_route.stop_gen=gen+1;rg_route.ends=ends+1;rg_session=0;rg_waiting=0;
}
static int rg_tap(uptr link,uptr session,const u8 *p,int n){
    __atomic_thread_fence(__ATOMIC_ACQUIRE);                                       /* stock read the pointer to here: rg_api is there too */
    if(__atomic_load_n(&rg_mode,__ATOMIC_ACQUIRE)!=RG_OFF){
        RgUpdate u;int rc=rg_parse(p,n,&u);
        void *key=link?rg_api.context(link):0;
        if(key && !rg_api.lock(&rg_mutex)){
            if(rg_session!=key){rg_clear();rg_session=key;}
            rg_waiting=0;
            if(rc)rg_route.bad++;else rg_apply(&rg_route,&u);
            rg_api.unlock(&rg_mutex);
        }
    }
    return rg_api.update(link,session,p,n);
}
static int rg_table_ok(const RgParam *t){
    static const u16 id[4]={0,3,1,2},type[4]={5,10,12,12};
    for(u32 i=0;i<4;i++)if(t[i].id!=id[i] || t[i].type!=type[i])return 0;
    return 1;
}
static void rg_count(int plain){
    if(rg_api.lock(&rg_mutex))return;
    if(plain)rg_plain++;else rg_asked++;
    rg_waiting++;
    rg_api.unlock(&rg_mutex);
}
/* Every third unanswered start goes out as stock sends it, so a phone that refuses 4+5 still
 * gives turns. Only that: a phone with no route may not answer at all, so what it left
 * unanswered says nothing about the next start. Wireless re-asks at 3, 10, 25 and 55 s, so its
 * five starts end on one with 4+5. */
static int rg_turn_plain(void){
    if(rg_api.lock(&rg_mutex))return 1;
    int plain=rg_waiting%3==2;
    rg_api.unlock(&rg_mutex);
    return plain;
}
/* Called by the stock sender with the stock route-guidance mutex held, for every start request,
 * whoever asked (the CarPlay app, Phone Turn-by-Turn, Wireless). Anything unexpected: the
 * stock builder. */
static uptr rg_start(uptr handle,uptr session,uptr a,uptr b,uptr command){
    __atomic_thread_fence(__ATOMIC_ACQUIRE);
    const RgParam *stock=rg_api.start_table;
    void *key=0;
    if(__atomic_load_n(&rg_mode,__ATOMIC_ACQUIRE)==RG_ASK && command==RG_START && handle && rg_table_ok(stock)
            && stock[0].used==1 && !stock[1].used && (key=rg_api.context(handle)) && !rg_turn_plain()){
        RgParam t[6];
        for(u32 i=0;i<4;i++)t[i]=stock[i];
        rg_zero(&t[4],2*sizeof t[4]);
        t[4].used=t[5].used=1;t[4].id=4;t[5].id=5;t[4].type=t[5].type=12;           /* no value: 4 bytes each */
        *(u32*)((char*)key+rg_api.index_offset)=0;                                  /* as the stock builder does */
        uptr packet=rg_api.build(handle,session,a,b,command,t,6,"EV route guidance start",rg_api.lookup);
        if(packet){rg_count(0);return packet;}
    }
    rg_count(1);
    return rg_api.start(handle,session,a,b,command);
}
static int rg_set_slot(uptr value){
    void *page=(void*)((uptr)rg_api.start_slot&~(uptr)4095);
    if(rg_api.protect(page,4096,3))return RG_PROTECT;
    __atomic_store_n(rg_api.start_slot,value,__ATOMIC_RELEASE);
    rg_api.protect(page,4096,1);                                                    /* left writable if this fails: harmless */
    return 0;
}
/* Both pointers back, only where they are still ours. The library stays loaded, and what is
 * already inside rg_tap or rg_start finishes with the stock function. */
static int rg_disarm(void){
    int rc=0;
    __atomic_store_n(&rg_mode,RG_OFF,__ATOMIC_RELEASE);
    if(!rg_row)return 0;
    if(rg_row->handler==(uptr)rg_tap)__atomic_store_n(&rg_row->handler,(uptr)rg_api.update,__ATOMIC_RELEASE);
    if(*rg_api.start_slot==(uptr)rg_start)rc=rg_set_slot((uptr)rg_api.start);
    rg_row=0;
    return rc;
}
/* RG_OFF or RG_ASK. Below 0: a refusal, and nothing has changed. */
static int rg_arm(const RgApi *a,int mode){
    if(mode==RG_OFF)return rg_disarm();
    if(mode!=RG_ASK)return RG_MODE;
    if(!a || !a->rows || !a->start_slot || !a->start_table || !a->update || !a->start || !a->lookup || !a->build
            || !a->context || !a->lock || !a->unlock || !a->protect)return RG_NO_API;
    if(rg_api.update && (rg_api.update!=a->update || rg_api.rows!=a->rows))return RG_NO_API;   /* another library: never */
    if(rg_row)return 0;
    RgRow *row=0;
    for(u32 i=0;i<a->row_count;i++)if(a->rows[i].command==RG_UPDATE){if(row)return RG_NO_ROW;row=&a->rows[i];}
    if(!row)return RG_NO_ROW;
    /* stock's, or ours still there from before (put back by a mod that had hooked over it) */
    if((row->handler!=(uptr)a->update && row->handler!=(uptr)rg_tap) || row->builder)return RG_ROW_TAKEN;
    if(*a->start_slot!=(uptr)a->start && *a->start_slot!=(uptr)rg_start)return RG_SLOT_TAKEN;
    if(!rg_table_ok(a->start_table))return RG_TABLE;
    if(!rg_api.update)rg_api=*a;
    if(rg_api.lock(&rg_mutex))return RG_NO_API;
    rg_clear();rg_asked=rg_plain=0;
    rg_api.unlock(&rg_mutex);
    int rc=rg_set_slot((uptr)rg_start);if(rc)return rc;
    rg_row=row;
    __atomic_store_n(&rg_mode,mode,__ATOMIC_RELEASE);
    __atomic_store_n(&row->handler,(uptr)rg_tap,__ATOMIC_RELEASE);
    return 0;
}
/* the phone is gone */
static void rg_forget(void){
    if(!rg_row || rg_api.lock(&rg_mutex))return;
    rg_clear();
    rg_api.unlock(&rg_mutex);
}
/* For Java (NativeBridge.nextStopRead says what is where): RG_FIELDS ints, then the first four
 * stations as {type, volts, watts}. -1: not known. There is no name in it. */
#define RG_FIELDS 20
#define RG_OUT (RG_FIELDS+12)
static int rg_int(int known,u32 v){return known && v<=0x7fffffffu?(int)v:-1;}
static int rg_read(int *o){
    if(!rg_row)return 0;
    RgRoute r;u32 s[3];
    if(rg_api.lock(&rg_mutex))return 0;
    r=rg_route;s[0]=rg_asked;s[1]=rg_plain;s[2]=rg_waiting;
    rg_api.unlock(&rg_mutex);
#define RG_KNOWN(id,v) rg_int((r.known&RG_BIT(id))!=0,v)
    int v[RG_FIELDS]={rg_mode,(int)r.updates,(int)r.bad,(int)r.odd,(int)s[0],(int)s[1],(int)s[2],(int)r.stop_gen,
        (int)r.known,(int)r.fresh,RG_KNOWN(P_STATE,r.state),rg_int(r.fresh!=0,r.stop),
        RG_KNOWN(P_METRES,r.metres),RG_KNOWN(P_SECONDS,r.seconds),(int)r.stations,(int)rg_dc_watts(&r),
        RG_KNOWN(P_ARRIVAL,r.energy[0]),RG_KNOWN(P_DEPARTURE,r.energy[1]),RG_KNOWN(P_FINAL,r.energy[2]),(int)r.ends};
#undef RG_KNOWN
    for(u32 i=0;i<RG_FIELDS;i++)o[i]=v[i];
    for(u32 i=0;i<4;i++){
        const RgStation *c=&r.st[i];int *at=&o[RG_FIELDS+3*i];
        at[0]=rg_int(c->has&1,c->type);at[1]=rg_int(c->has&2,c->volts);at[2]=rg_int(c->has&4,c->watts);
    }
    return RG_OUT;
}
