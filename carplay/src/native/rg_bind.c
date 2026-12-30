/* SPDX-License-Identifier: GPL-3.0-or-later
 * Finds what rg_tap.c needs in the one library build it is made for (libiap2session.so MD5
 * fc7cb675b46a44bd893a1edc054c5e71: EvRouting checks the hash before anything here is loaded).
 * The offsets are that build's; rg_arm checks what is in both places before it changes them. */
#include "rg_tap.c"
#define SO_START_SLOT 0x2fe80u        /* .got: iAP2ControlRouteStartGuidanceUpdate */
#define SO_UPDATE     0x235acu        /* iAP2ControlRouteGuidanceUpdate */
#define SO_INDEX      0x49614u        /* control context: position in the component list */
#define SO_ROWS 45u
static int rg_bind(RgApi *a,void *(*sym)(void*,const char*),void *lib,void *libc){
    a->rows=sym(lib,"iAP2CtlHandleMsgFuncList");a->row_count=SO_ROWS;
    a->start_table=sym(lib,"iAP2StartSetRouteGuidanceControl");
    a->update=(RgHandler)(uptr)sym(lib,"iAP2ControlRouteGuidanceUpdate");
    a->start=(RgStart)(uptr)sym(lib,"iAP2ControlRouteStartGuidanceUpdate");
    a->lookup=(RgLookup)(uptr)sym(lib,"_Z37iAP2ControlRouteStartUpdateGetPointerttPtPvPi");
    a->build=(RgBuilder)(uptr)sym(lib,"iAP2SessionPacketMakePacketUsingParamListNew");
    a->context=(void*(*)(uptr))(uptr)sym(lib,"iAP2SessionGetControlContext");
    a->lock=(int(*)(void*))(uptr)sym(libc,"pthread_mutex_lock");
    a->unlock=(int(*)(void*))(uptr)sym(libc,"pthread_mutex_unlock");
    a->protect=(int(*)(void*,uptr,int))(uptr)sym(libc,"mprotect");
    a->index_offset=SO_INDEX;
    uptr update=(uptr)a->update;
    if(!(update&1) || ((update&~1u)-SO_UPDATE)&4095)return RG_NO_API;
    a->start_slot=(uptr*)((update&~1u)-SO_UPDATE+SO_START_SLOT);
    return 0;
}
