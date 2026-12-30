package org.egmp.carplay.ev.app;
// SPDX-License-Identifier: GPL-3.0-or-later
import hmgapi.hook.*;
/**
 * The next stop of Apple Maps' route, for battery preconditioning (the precond_carplay
 * setting). Only the calls AppProvider makes so far: nothing is read, and nothing is changed
 * in the iAP2 library.
 */
final class NextStop {
    private NextStop() {}
    /** mode: "off", "watch" or "on". Called once NativeBridge is open, without the native lock. Never throws. */
    static void start(ModContext mod,LoadedApp app,Object service,String mode) {}
    /** The phone disconnected. The native lock is held. */
    static void phoneGone() {}
    /** The provider closes: before NativeBridge.shutdown(), also when start() never ran. The native lock is held. */
    static void stop() {}
    /** The battery energy Apple Maps expects on arrival at that stop, Wh; -1 unknown. */
    static int arrivalWh() {return -1;}
}
