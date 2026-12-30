package org.egmp.carplay.ev;
// SPDX-License-Identifier: GPL-3.0-or-later
import hmgapi.hook.*;
/**
 * Offers route guidance to the iPhone, which sends Apple Maps' route only then. EvRouting
 * installs it in com.tcc.iap2server when precond_carplay isn't "off". Does nothing yet.
 */
final class GuidanceOffer {
    private GuidanceOffer() {}
    static void install(ModContext mod,LoadedApp app) {}
}
