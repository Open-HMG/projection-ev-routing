package org.egmp.carplay.ev;
// SPDX-License-Identifier: GPL-3.0-or-later
/** The car's plugs, from Android Auto's numbers to the CarPlay identification API's. */
final class Plugs {
    private Plugs() {}
    /**
     * aa: Android Auto's EvConnectorType; apiVersion: CarPlayIdentification.API_VERSION of the
     * mod that runs. The API's connector types, each once, or null: the profile's plugs, as
     * before (EvRouting). Always null so far.
     */
    static int[] apple(int[] aa,int apiVersion) {return null;}
}
