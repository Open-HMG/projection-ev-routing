package com.google.android.projection.protocol;

import java.util.Arrays;
import java.util.List;

/**
 * The cars automatic preconditioning was made and checked for, by model code
 * (ro.build.product's first field). The relay service, which starts it, and Google's app
 * (HmgApiEntry) go by this one list.
 */
final class PrecondCars {
    private PrecondCars() {}

    /** E-GMP: Ioniq 5, EV6, Ioniq 6 */
    static final List<String> EGMP = Arrays.asList("NEEV", "NEEV23", "NEEV23SE", "CVEV", "CEEV");

    static boolean egmp(String product) {
        if (product == null || product.isEmpty()) {
            return true;   // unknown: as before
        }
        int dot = product.indexOf('.');
        return EGMP.contains(dot < 0 ? product : product.substring(0, dot));
    }
}
