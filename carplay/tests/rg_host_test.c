/* SPDX-License-Identifier: GPL-3.0-or-later
 * src/native/rg_parse.c and rg_tap.c on the build machine, over a made-up library: no byte of
 * the car's. tools/build-release.py builds it twice:
 *   rg_host_test [fuzz rounds]   the reader, the route, the tap, then generated and damaged
 *                                messages (AddressSanitizer, UndefinedBehaviorSanitizer)
 *   rg_host_test race            messages and starts on four threads while it is armed, read,
 *                                told to forget and disarmed (ThreadSanitizer)
 */
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#define RG_HOST
#include "../src/native/rg_tap.c"
static int fails,checks;
#define CHECK(x) do{checks++;if(!(x)){fails++;printf("FAIL %s:%d %s\n",__FILE__,__LINE__,#x);}}while(0)

/* --- messages --- */
typedef struct{u8 b[70000];int n;}Msg;
static void put(Msg *m,u32 id,const void *d,int n){u8 *p=m->b+m->n;int l=n+4;p[0]=(u8)(l>>8);p[1]=(u8)l;p[2]=(u8)(id>>8);p[3]=(u8)id;if(n)memcpy(p+4,d,(size_t)n);m->n+=l;}
static void p8(Msg *m,u32 id,u32 v){u8 b=(u8)v;put(m,id,&b,1);}
static void p16(Msg *m,u32 id,u32 v){u8 b[2]={(u8)(v>>8),(u8)v};put(m,id,b,2);}
static void p32(Msg *m,u32 id,u32 v){u8 b[4]={(u8)(v>>24),(u8)(v>>16),(u8)(v>>8),(u8)v};put(m,id,b,4);}
static void p64(Msg *m,u32 id,unsigned long long v){u8 b[8];for(int i=0;i<8;i++)b[i]=(u8)(v>>(56-8*i));put(m,id,b,8);}
static void str(Msg *m,u32 id,const char *s){put(m,id,s,(int)strlen(s)+1);}
static void station(Msg *m,int type,int volts,long watts){
    u8 b[32];Msg *g=calloc(1,sizeof *g);
    if(type>=0)p8(g,0,(u32)type);
    if(volts>=0)p16(g,1,(u32)volts);
    if(watts>=0)p32(g,2,(u32)watts);
    memcpy(b,g->b,(size_t)g->n);put(m,23,b,g->n);free(g);
}
/* the exact-size heap copy lets ASan see a read of one byte too many */
static int parse(const Msg *m,RgUpdate *u){u8 *c=malloc(m->n?(size_t)m->n:1);memcpy(c,m->b,(size_t)m->n);int r=rg_parse(c,m->n,u);free(c);return r;}

static void reader(void){
    static Msg m;RgUpdate u;m.n=0;
    CHECK(parse(&m,&u)==0 && !u.have);
    CHECK(rg_parse(0,0,&u)==0 && rg_parse(0,4,&u)==RG_BAD_ARG && rg_parse(m.b,-6,&u)==RG_BAD_ARG && rg_parse(m.b,65530,&u)==RG_BAD_ARG);
    p16(&m,0,1);p8(&m,1,1);str(&m,4,"Stop A");p64(&m,6,1234);p32(&m,7,56789);p8(&m,22,3);
    station(&m,0,800,350000);station(&m,2,240,11000);p32(&m,24,20000);p32(&m,25,60000);p32(&m,26,9000);
    CHECK(parse(&m,&u)==0 && u.state==1 && u.stop==3 && u.seconds==1234 && u.metres==56789 && u.stations==2 && !u.odd);
    CHECK(u.st[0].type==0 && u.st[0].volts==800 && u.st[0].watts==350000 && u.st[1].type==2);
    CHECK(u.energy[0]==20000 && u.energy[1]==60000 && u.energy[2]==9000);
    /* every truncation: refused or a clean prefix, never a read past the end */
    int whole=m.n;for(int n=0;n<whole;n++){m.n=n;CHECK(parse(&m,&u)<=0);}
    m.n=0;p8(&m,22,3);m.b[1]=3;CHECK(parse(&m,&u)==RG_LENGTH);           /* a length under its own header: no endless loop */
    m.b[1]=0;CHECK(parse(&m,&u)==RG_LENGTH);
    m.b[0]=m.b[1]=0xff;CHECK(parse(&m,&u)==RG_LENGTH);
    m.n=0;p16(&m,22,3);CHECK(parse(&m,&u)==0 && !(u.have&RG_BIT(22)) && (u.odd&RG_BIT(22)));
    m.n=0;p8(&m,22,3);p8(&m,22,2);CHECK(parse(&m,&u)==0 && !(u.have&RG_BIT(22)) && u.odd);   /* said twice */
    m.n=0;p64(&m,6,1ull<<40);CHECK(parse(&m,&u)==0 && u.seconds==0xffffffffu);
    m.n=0;{u8 g[]={0,9,0,2,0,5};put(&m,23,g,6);}CHECK(parse(&m,&u)==0 && (u.odd&RG_BIT(23)) && !(u.have&RG_BIT(23)));  /* a group past its own end */
    m.n=0;{static Msg g;g.n=0;p8(&g,0,0);p32(&g,2,150000);p8(&g,0,7);p32(&g,2,250000);put(&m,23,g.b,g.n);}
    CHECK(parse(&m,&u)==0 && u.stations==2 && u.st[1].type==7 && u.st[1].watts==250000);     /* a list in one group */
    m.n=0;for(int i=0;i<40;i++)station(&m,i%9,400,100000+i);CHECK(parse(&m,&u)==0 && u.stations==40);
    m.n=0;p32(&m,99,1);p8(&m,1,1);put(&m,21,"ab",2);CHECK(parse(&m,&u)==0 && u.have==RG_BIT(1) && !u.odd);
}

/* --- what the messages say together --- */
static RgRoute R;
static void feed(Msg *m){RgUpdate u;CHECK(parse(m,&u)==0);rg_apply(&R,&u);m->n=0;}
static int knows(u32 id){return (R.known&RG_BIT(id))!=0;}
/* on the way to charger A, 90 km off */
static void to_a(Msg *m){
    memset(&R,0,sizeof R);m->n=0;
    p8(m,1,1);str(m,4,"A");p32(m,7,90000);p64(m,6,3000);p8(m,22,3);station(m,0,800,350000);station(m,2,240,11000);
    p32(m,24,20000);p32(m,25,60000);feed(m);
}
static void route(void){
    static Msg m;
    to_a(&m);u32 g=R.stop_gen;CHECK(rg_dc_watts(&R)==350000 && !R.ends);
    /* nothing we read in it: the values stay, and it is no news (NextStop would take them for new) */
    CHECK(R.updates==1);feed(&m);CHECK(R.updates==1);
    p32(&m,99,1);put(&m,21,"ab",2);feed(&m);CHECK(R.updates==1 && R.metres==90000 && rg_dc_watts(&R)==350000);
    p8(&m,7,1);feed(&m);CHECK(R.updates==1 && !knows(7));                                              /* a distance that can't be read */
    p32(&m,99,1);p32(&m,7,90000);feed(&m);CHECK(R.updates==2 && knows(7));                             /* beside one that can: news */
    p8(&m,1,1);feed(&m);CHECK(R.updates==3);
    p32(&m,7,80000);feed(&m);CHECK(rg_dc_watts(&R)==350000 && R.stop_gen==g && R.metres==80000);       /* only changes are sent */
    p8(&m,1,5);feed(&m);CHECK(rg_dc_watts(&R)==350000 && R.stop_gen==g);                               /* rerouting */
    p8(&m,22,3);station(&m,0,800,350000);station(&m,2,240,11000);p32(&m,7,95000);feed(&m);CHECK(R.stop_gen==g);   /* said again */

    /* the station list of the same stop changes, any way: still the same stop, distance and all */
    station(&m,0,800,150000);feed(&m);CHECK(R.stop_gen==g && rg_dc_watts(&R)==150000 && R.metres==95000 && knows(7));
    p8(&m,22,3);station(&m,7,400,250000);station(&m,0,800,350000);station(&m,2,240,11000);feed(&m);CHECK(R.stop_gen==g && rg_dc_watts(&R)==350000);
    /* the type alone: certain now, or said again. The stations and the energy are still this stop's */
    p8(&m,22,2);feed(&m);CHECK(R.stop_gen==g && R.stop==2 && rg_dc_watts(&R)==350000 && R.stations==3 && knows(25) && R.energy[1]==60000);
    p8(&m,22,3);feed(&m);CHECK(R.stop_gen==g && R.stop==3 && rg_dc_watts(&R)==350000 && R.stations==3 && knows(24) && knows(25));
    p8(&m,22,3);feed(&m);p32(&m,7,94000);feed(&m);CHECK(R.stop_gen==g && rg_dc_watts(&R)==350000 && R.metres==94000 && knows(25));
    p8(&m,22,1);feed(&m);CHECK(!rg_dc_watts(&R));p8(&m,22,0);feed(&m);CHECK(!rg_dc_watts(&R) && R.stop_gen==g);   /* no charge there after all */
    p8(&m,22,3);station(&m,0,800,350000);feed(&m);CHECK(R.stop_gen==g && rg_dc_watts(&R)==350000 && knows(6) && R.seconds==3000);
    p16(&m,23,1);feed(&m);CHECK(R.stop_gen==g && !rg_dc_watts(&R));                                    /* a list that can't be read */

    /* another name: another stop, and nothing of the old one is said of it */
    to_a(&m);p32(&m,7,50);p64(&m,6,5);feed(&m);g=R.stop_gen;
    str(&m,4,"B");feed(&m);CHECK(R.stop_gen==g+1 && !rg_dc_watts(&R) && !knows(7) && !knows(6) && !knows(24) && !knows(25) && !R.stations && !R.fresh);
    p32(&m,7,70000);feed(&m);CHECK(R.stop_gen==g+1 && knows(7) && R.metres==70000);                    /* from unknown: no jump */
    p8(&m,22,0);feed(&m);CHECK(!rg_dc_watts(&R) && R.stop_gen==g+1);
    p8(&m,22,2);station(&m,7,-1,250000);feed(&m);CHECK(rg_dc_watts(&R)==250000 && R.stop_gen==g+1);
    str(&m,4,"C");p32(&m,7,60000);p8(&m,22,3);station(&m,0,800,200000);feed(&m);                       /* all in one message */
    CHECK(R.stop_gen==g+2 && rg_dc_watts(&R)==200000 && R.metres==60000 && !knows(6));
    str(&m,4,"C2");p8(&m,22,3);feed(&m);CHECK(R.stop_gen==g+3 && !rg_dc_watts(&R) && !R.stations);   /* another stop's type: never with the last one's stations */
    str(&m,4,"D");feed(&m);station(&m,0,800,175000);feed(&m);CHECK(rg_dc_watts(&R)==175000);           /* its stations, the type unchanged and not repeated */

    /* the next leg to a stop of the same name */
    to_a(&m);p32(&m,7,300);p64(&m,6,30);feed(&m);g=R.stop_gen;
    p32(&m,7,900);feed(&m);CHECK(R.stop_gen==g && rg_dc_watts(&R)==350000);                            /* past it and round the block */
    p32(&m,7,120000);feed(&m);CHECK(R.stop_gen==g+1 && !rg_dc_watts(&R) && R.metres==120000 && !knows(6));
    p8(&m,22,3);station(&m,0,800,350000);feed(&m);CHECK(R.stop_gen==g+1 && rg_dc_watts(&R)==350000);
    p32(&m,7,40000);feed(&m);p32(&m,7,80000);feed(&m);CHECK(R.stop_gen==g+1);                          /* never near: a longer way, not another stop */

    /* the route ends */
    p8(&m,1,0);feed(&m);CHECK(R.stop_gen==g+2 && R.ends==1 && !rg_dc_watts(&R) && R.known==RG_BIT(1) && !R.metres);
    p8(&m,1,0);feed(&m);CHECK(R.stop_gen==g+2 && R.ends==1);                                           /* once */
    p8(&m,1,1);feed(&m);CHECK(!rg_dc_watts(&R) && R.stop_gen==g+2);                                    /* nothing kept from before */

    /* no charger we could name */
    p8(&m,22,1);station(&m,0,800,350000);feed(&m);CHECK(!rg_dc_watts(&R) && R.stations==1);            /* a station, no charge planned */
    p8(&m,22,3);station(&m,4,230,22000);feed(&m);CHECK(!rg_dc_watts(&R));                              /* AC */
    p8(&m,22,3);station(&m,9,800,350000);feed(&m);CHECK(!rg_dc_watts(&R));                             /* unknown plug */
    p8(&m,22,3);station(&m,0,800,-1);feed(&m);CHECK(!rg_dc_watts(&R));                                 /* no power */
    p8(&m,22,3);station(&m,1,800,0x7fffffff);feed(&m);CHECK(!rg_dc_watts(&R));                         /* nonsense */
    p8(&m,22,3);station(&m,1,800,150000);feed(&m);CHECK(rg_dc_watts(&R)==150000);
    p16(&m,22,3);feed(&m);CHECK(!rg_dc_watts(&R) && !knows(22));                                       /* odd form: not known */
    to_a(&m);p16(&m,7,3);p8(&m,6,1);feed(&m);CHECK(!knows(7) && !knows(6) && rg_dc_watts(&R)==350000); /* nor a distance we can't read */
    to_a(&m);g=R.stop_gen;str(&m,4,"A");str(&m,4,"B");feed(&m);CHECK(!rg_dc_watts(&R) && !knows(7) && R.stop_gen==g);
    memset(&R,0,sizeof R);p8(&m,22,3);station(&m,0,800,350000);feed(&m);CHECK(!rg_dc_watts(&R));       /* no route state yet */
}

/* --- the tap over a made-up library --- */
static RgRow rows[45];static uptr got[1024] __attribute__((aligned(4096)));static RgParam table[4];
static RgRow stock_rows[45];static uptr stock_got[1024];static RgParam stock_table[4];
static char ctx_a[0x100],ctx_b[0x100];
static int seen,plain,built,built_rows,prot_fail,build_fail,order_ok,seen_n,prots[8],nprot;
static const u8 *seen_p;static RgParam last[8];
static int s_update(uptr l,uptr s,const u8 *p,int n){(void)l;(void)s;seen++;seen_p=p;seen_n=n;return 77;}
static uptr s_start(uptr h,uptr s,uptr a,uptr b,uptr c){(void)h;(void)s;(void)a;(void)b;(void)c;plain++;return 0x111;}
static void *s_lookup(u16 a,u16 b,u16 *c,void *d,int *e){(void)a;(void)b;(void)c;(void)d;(void)e;return 0;}
static uptr s_build(uptr h,uptr s,uptr a,uptr b,uptr c,void *t,uptr n,const char *w,RgLookup l){
    (void)h;(void)s;(void)a;(void)b;(void)w;built++;built_rows=(int)n;memcpy(last,t,n*sizeof(RgParam));order_ok=c==0x5200 && l==s_lookup;return build_fail?0:0x222;}
static void *s_ctx(uptr h){return h==1?ctx_a:h==2?ctx_b:0;}
static int locked;
static int s_lock(void *m){(void)m;if(locked){printf("FAIL: locked twice\n");exit(2);}locked=1;return 0;}
static int s_unlock(void *m){(void)m;locked=0;return 0;}
static int s_prot(void *p,uptr n,int f){CHECK(p==(void*)got && n==4096);if(nprot<8)prots[nprot++]=f;return prot_fail;}
static RgApi lib(void){RgApi a={rows,45,&got[5],table,s_update,s_start,s_lookup,s_build,s_ctx,s_lock,s_unlock,s_prot,0x40};return a;}
static void fresh_lib(void){
    static const u16 id[4]={0,3,1,2},type[4]={5,10,12,12};
    memset(rows,0,sizeof rows);for(int i=0;i<45;i++)rows[i].command=(uptr)(0x1000+i);
    rows[31].command=0x5201;rows[31].handler=(uptr)s_update;
    memset(got,0,sizeof got);got[5]=(uptr)s_start;
    memset(table,0,sizeof table);for(int i=0;i<4;i++){table[i].id=id[i];table[i].type=type[i];table[i].used=i!=1;}
    seen=plain=built=nprot=prot_fail=build_fail=0;memset(ctx_a,0x5a,sizeof ctx_a);
    memcpy(stock_rows,rows,sizeof rows);memcpy(stock_got,got,sizeof got);memcpy(stock_table,table,sizeof table);
}
static int is_stock(void){return !memcmp(rows,stock_rows,sizeof rows) && !memcmp(got,stock_got,sizeof got) && !memcmp(table,stock_table,sizeof table);}
static uptr go(void){return ((RgStart)got[5])(1,2,0,0,0x5200);}
/* stock always gets the message as it came, and its answer goes back */
static void recv_(uptr h,Msg *m){int before=seen;CHECK(((RgHandler)rows[31].handler)(h,3,m->b,m->n)==77);CHECK(seen==before+1 && seen_p==m->b && seen_n==m->n);}
static void tap(void){
    static Msg m;int o[RG_OUT];RgApi a=lib();m.n=0;
    /* never armed: off touches nothing */
    fresh_lib();CHECK(rg_arm(0,RG_OFF)==0 && is_stock() && nprot==0 && !rg_read(o));rg_forget();
    /* each refusal leaves the library as it was */
    CHECK(rg_arm(&a,1)==RG_MODE && rg_arm(&a,3)==RG_MODE && rg_arm(0,RG_ASK)==RG_NO_API && is_stock());
    rows[31].handler=1;CHECK(rg_arm(&a,2)==RG_ROW_TAKEN && rows[31].handler==1 && got[5]==(uptr)s_start);fresh_lib();
    rows[31].builder=1;CHECK(rg_arm(&a,2)==RG_ROW_TAKEN);fresh_lib();
    rows[7].command=0x5201;CHECK(rg_arm(&a,2)==RG_NO_ROW);fresh_lib();
    rows[31].command=1;CHECK(rg_arm(&a,2)==RG_NO_ROW);fresh_lib();
    got[5]=9;CHECK(rg_arm(&a,2)==RG_SLOT_TAKEN && rows[31].handler==(uptr)s_update);fresh_lib();
    table[2].id=6;CHECK(rg_arm(&a,2)==RG_TABLE);fresh_lib();
    prot_fail=1;CHECK(rg_arm(&a,2)==RG_PROTECT && is_stock() && !rg_read(o));fresh_lib();
    {RgApi b=a;b.build=0;CHECK(rg_arm(&b,2)==RG_NO_API);b=a;b.rows=rows+1;CHECK(rg_arm(&b,2)==RG_NO_API && is_stock());}
    /* armed: the two pointers, nothing else */
    CHECK(rg_arm(&a,2)==0 && nprot==2 && prots[0]==3 && prots[1]==1);
    CHECK(rows[31].handler!=(uptr)s_update && got[5]!=(uptr)s_start && !memcmp(table,stock_table,sizeof table));
    CHECK(rg_arm(&a,2)==0 && nprot==2);                                                /* twice is once */
    CHECK(rg_read(o)==RG_OUT && o[0]==2 && o[1]==0 && o[10]==-1 && o[11]==-1 && o[12]==-1 && o[13]==-1 && o[15]==0 && o[16]==-1 && o[20]==-1);
    p8(&m,1,1);p8(&m,22,3);station(&m,0,800,350000);p32(&m,7,5000);p32(&m,25,61000);recv_(1,&m);
    CHECK(rg_read(o)==RG_OUT && o[1]==1 && o[10]==1 && o[11]==3 && o[15]==350000 && o[12]==5000 && o[13]==-1 && o[14]==1);
    CHECK(o[16]==-1 && o[17]==61000 && o[20]==0 && o[21]==800 && o[22]==350000 && o[23]==-1);
    int gen=o[7],ends=o[19];
    m.n=0;p32(&m,7,0xfffffff0u);p64(&m,6,1ull<<40);recv_(1,&m);rg_read(o);CHECK(o[12]==-1 && o[13]==-1);      /* past an int: not known */
    /* the phone changes: nothing carried over, malformed messages reach stock as they are */
    m.n=0;p8(&m,1,1);recv_(2,&m);rg_read(o);CHECK(o[15]==0 && o[14]==0 && o[11]==-1 && o[7]!=gen && o[19]!=ends);
    m.b[1]=2;recv_(2,&m);rg_read(o);CHECK(o[2]==1);recv_(0,&m);m.n=-5;recv_(2,&m);
    gen=o[7];rg_forget();rg_read(o);CHECK(o[1]==0 && o[10]==-1 && o[7]!=gen);
    CHECK(rg_arm(0,0)==0 && is_stock() && !rg_read(o));
    /* the request */
    fresh_lib();CHECK(rg_arm(&a,2)==0);
    CHECK(go()==0x222 && built==1 && plain==0 && built_rows==6 && order_ok && *(u32*)(void*)(ctx_a+0x40)==0);
    CHECK(!memcmp(last,table,4*sizeof(RgParam)) && last[4].id==4 && last[4].type==12 && last[4].used==1 && last[5].id==5 && last[5].type==12 && last[5].used==1);
    CHECK(go()==0x222 && go()==0x111 && go()==0x222 && go()==0x222);                   /* Wireless' five starts */
    m.n=0;p8(&m,1,1);recv_(1,&m);rg_read(o);CHECK(o[6]==0 && o[4]==4 && o[5]==1);
    /* however often only the stock form gets an answer, the next start asks again */
    for(int i=0;i<5;i++){CHECK(go()==0x222 && go()==0x222 && go()==0x111);recv_(1,&m);}
    for(int i=0;i<5;i++){CHECK(go()==0x222);recv_(1,&m);rg_read(o);CHECK(o[6]==0);}         /* each answered: never the stock form */
    build_fail=1;built=plain=0;CHECK(go()==0x111 && built==1 && plain==1);build_fail=0;recv_(1,&m);   /* no packet of ours: stock's */
    table[0].used=0;CHECK(go()==0x111);table[0].used=1;recv_(1,&m);table[1].used=1;CHECK(go()==0x111);table[1].used=0;recv_(1,&m);
    CHECK(((RgStart)got[5])(1,2,0,0,0x5203)==0x111 && ((RgStart)got[5])(5,2,0,0,0x5200)==0x111);
    /* someone hooked over us: theirs stays, ours passes everything on */
    RgHandler mine=(RgHandler)rows[31].handler;RgStart start=(RgStart)got[5];rows[31].handler=0x99;got[5]=0x98;
    CHECK(rg_arm(0,0)==0 && rows[31].handler==0x99 && got[5]==0x98 && mine(1,3,m.b,m.n)==77 && start(1,2,0,0,0x5200)==0x111);
    CHECK(rg_arm(&a,2)==RG_ROW_TAKEN);
    rows[31].handler=(uptr)mine;got[5]=(uptr)start;CHECK(rg_arm(&a,2)==0);             /* and back: ours again */
    CHECK(rg_arm(0,0)==0 && is_stock());
    /* the slot can't be put back: ours stays there as a pass-through, and arming takes it up again */
    CHECK(rg_arm(&a,2)==0);prot_fail=1;CHECK(rg_arm(0,0)==RG_PROTECT && rows[31].handler==(uptr)s_update && go()==0x111);
    prot_fail=0;CHECK(rg_arm(&a,2)==0 && go()==0x222 && rg_arm(0,0)==0 && is_stock());
}

static unsigned long long rs=88172645463325252ull;
static u32 rnd(void){rs^=rs<<13;rs^=rs>>7;rs^=rs<<17;return (u32)rs;}
static void fuzz(long rounds){
    static Msg m;long ok=0,bad=0,dc=0;static const u8 ids[]={0,1,4,6,7,13,21,22,23,23,24,25,26,30};
    memset(&R,0,sizeof R);
    for(long i=0;i<rounds;i++){
        m.n=0;int k=(int)(rnd()%9);
        if(rnd()%8==0){m.n=(int)(rnd()%64);for(int j=0;j<m.n;j++)m.b[j]=(u8)(rnd()%4?rnd()%30:rnd());}
        else while(k--){
            u32 id=ids[rnd()%sizeof ids];
            if(id==23)station(&m,(int)(rnd()%12)-1,(int)(rnd()%1000)-1,(long)(rnd()%400000)-1);
            else{u8 d[64];int n=(int)(rnd()%6?(id==1||id==22?1:id==6?8:id==4?rnd()%40:4):rnd()%64);for(int j=0;j<n;j++)d[j]=(u8)(rnd()%5);put(&m,id,d,n);}
        }
        for(int f=(int)(rnd()%3?0:1+rnd()%4);f-->0 && m.n;)m.b[rnd()%(u32)m.n]=(u8)(rnd()%3?rnd()%8:rnd());
        if(rnd()%6==0 && m.n)m.n-=(int)(rnd()%(u32)m.n);
        RgUpdate u;RgRoute was=R;
        if(parse(&m,&u)){bad++;continue;}
        ok++;if(u.have&u.odd)CHECK(!"have and odd");
        rg_apply(&R,&u);
        u32 w=rg_dc_watts(&R);if(w)dc++;
        if(w && !(R.fresh && R.state && R.stop>=2 && R.stop<=3 && w<=2000000))CHECK(!"DC without its facts");
        if(R.stop_gen!=was.stop_gen){
            if(!(u.have&(RG_BIT(1)|RG_BIT(4)|RG_BIT(7))))CHECK(!"another stop from charging facts alone");
            if((knows(7) && !(u.have&RG_BIT(7))) || (knows(6) && !(u.have&RG_BIT(6))) || (w && !(u.have&RG_BIT(23))))CHECK(!"the last stop's facts");
        }
        if(R.stop_gen<was.stop_gen || R.stop_gen>was.stop_gen+1)CHECK(!"stop number");
    }
    printf("fuzz: %ld messages, %ld read, %ld refused, %ld with a DC stop\n",rounds,ok,bad,dc);
    CHECK(ok>rounds/10 && bad>rounds/10 && dc>0);
}

/* --- threads --- */
static pthread_mutex_t ours=PTHREAD_MUTEX_INITIALIZER,stock_route=PTHREAD_MUTEX_INITIALIZER;static int done;
static int t_lock(void *m){(void)m;return pthread_mutex_lock(&ours);}
static int t_unlock(void *m){(void)m;return pthread_mutex_unlock(&ours);}
static int t_prot(void *p,uptr n,int f){(void)p;(void)n;(void)f;return 0;}
static int t_update(uptr l,uptr s,const u8 *p,int n){(void)l;(void)s;(void)p;(void)n;return 1;}
static uptr t_start(uptr h,uptr s,uptr a,uptr b,uptr c){(void)h;(void)s;(void)a;(void)b;(void)c;return 1;}
static uptr t_build(uptr h,uptr s,uptr a,uptr b,uptr c,void *t,uptr n,const char *w,RgLookup l){(void)h;(void)s;(void)a;(void)b;(void)c;(void)t;(void)n;(void)w;(void)l;return 2;}
static const u8 msg[]={0,5,0,1,1,0,5,0,22,3,0,17,0,23,0,5,0,0,0,0,8,0,2,0,5,0x57,0x30};
static void *rx(void *h){
    long bad=0;
    while(!__atomic_load_n(&done,__ATOMIC_RELAXED))if(((RgHandler)__atomic_load_n(&rows[31].handler,__ATOMIC_ACQUIRE))((uptr)h,3,msg,sizeof msg)!=1)bad++;
    return (void*)bad;
}
static void *tx(void *h){                                               /* stock holds its own mutex around every start */
    long bad=0;
    while(!__atomic_load_n(&done,__ATOMIC_RELAXED)){
        pthread_mutex_lock(&stock_route);uptr p=((RgStart)__atomic_load_n(&got[5],__ATOMIC_ACQUIRE))((uptr)h,3,0,0,0x5200);pthread_mutex_unlock(&stock_route);
        if(p!=1 && p!=2)bad++;
    }
    return (void*)bad;
}
static void race(void){
    fresh_lib();rows[31].handler=(uptr)t_update;got[5]=(uptr)t_start;
    RgApi a={rows,45,&got[5],table,t_update,t_start,s_lookup,t_build,s_ctx,t_lock,t_unlock,t_prot,0x40};
    pthread_t t[4];int o[RG_OUT];long dc=0,armed=0;
    for(int i=0;i<4;i++)pthread_create(t+i,0,i<2?rx:tx,(void*)(uptr)(1+i%2));
    /* this thread is the service's, with the native lock: arm, read, forget, disarm */
    for(int i=0;i<60000;i++){
        if(i%50==0){if(rg_arm(&a,RG_ASK))CHECK(!"arm");else armed++;}
        if(rg_read(o)!=RG_OUT || (o[15]!=0 && o[15]!=350000))CHECK(!"a torn read");
        dc+=o[15]!=0;
        if(i%17==0)rg_forget();
        if(i%50==49 && rg_arm(0,RG_OFF))CHECK(!"disarm");
    }
    __atomic_store_n(&done,1,__ATOMIC_RELAXED);
    for(int i=0;i<4;i++){void *bad=0;pthread_join(t[i],&bad);CHECK(!bad);}
    CHECK(dc>0 && rows[31].handler==(uptr)t_update && got[5]==(uptr)t_start);
    printf("race: armed %ld times under load, %ld reads with a charger\n",armed,dc);
}
int main(int c,char **v){
    if(c>1 && !strcmp(v[1],"race"))race();
    else{reader();route();tap();fuzz(c>1?atol(v[1]):200000);}
    printf("%s: %d checks, %d failed\n",fails?"FAIL":"PASS rg_host_test",checks,fails);
    return fails!=0;
}
