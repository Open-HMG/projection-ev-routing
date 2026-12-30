package org.egmp.carplay.ev;

import java.lang.reflect.Method;
import java.util.Arrays;

/**
 * Plugs: the plugs Google Maps is told (HmgApiEntry.carPlayPlugs, for the ev_connectors and
 * ev_connector_nacs settings) in the CarPlay identification API's numbers, for both versions
 * of it (hmgapi-mod/test/run.sh). EvRouting, which reads the version and adds the power, needs
 * that API and isn't here.
 */
public final class PlugsTest {
    static int passed, failed;
    static Method sPlugs;

    static void check(String name, boolean ok) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL: " + name);
        }
    }

    static void is(String name, int[] got, int... want) {
        check(name + ": " + Arrays.toString(got) + ", not " + Arrays.toString(want), Arrays.equals(got, want));
    }

    /** what HmgApiEntry hands setPlugs */
    static int[] aa(String setting, String region, boolean nacs) throws Exception {
        return (int[]) sPlugs.invoke(null, setting, "NEEV." + region + ".0000.V015.012.260507", nacs);
    }

    public static void main(String[] args) throws Exception {
        Class<?> entry = Class.forName("com.google.android.projection.protocol.HmgApiEntry");
        sPlugs = entry.getDeclaredMethod("carPlayPlugs", String.class, String.class, boolean.class);
        sPlugs.setAccessible(true);
        for (String[] s : new String[][] {{"J1772", "1"}, {"TYPE2", "2"}, {"CHADEMO", "3"}, {"CCS1", "4"}, {"CCS2", "5"}, {"NACS", "14"}}) {
            java.lang.reflect.Field theirs = entry.getDeclaredField(s[0]), ours = Plugs.class.getDeclaredField(s[0]);
            theirs.setAccessible(true);
            check(s[0] + " is Android Auto's", theirs.getInt(null) == Integer.parseInt(s[1]) && ours.getInt(null) == theirs.getInt(null));
        }

        // the US defaults: the profile's CCS1 and J1772 (0 and 2 in both versions), as before
        for (int v = 2; v <= 3; v++) {
            is("USA, auto, version " + v, Plugs.apple(aa("auto", "USA", false), v), 0, 2);
            is("KOR, auto, version " + v, Plugs.apple(aa("auto", "KOR", false), v), 0, 2);
            is("ccs1 anywhere, version " + v, Plugs.apple(aa("ccs1", "EUR", false), v), 0, 2);
        }
        is("EUR, version 2: any CCS, any AC", Plugs.apple(aa("auto", "EUR", false), 2), 0, 2);
        is("EUR, version 3: CCS2 and Type 2", Plugs.apple(aa("auto", "EUR", false), 3), 1, 4);
        is("ccs2 set in the USA, version 3", Plugs.apple(aa("ccs2", "USA", false), 3), 1, 4);
        is("JPN, version 2: CHAdeMO is 1", Plugs.apple(aa("auto", "JPN", false), 2), 1, 2);
        is("JPN, version 3: CHAdeMO is 3, not CCS2's 1", Plugs.apple(aa("auto", "JPN", false), 3), 3, 2);
        is("NACS, version 2: left out", Plugs.apple(aa("auto", "USA", true), 2), 0, 2);
        is("NACS, version 3", Plugs.apple(aa("auto", "USA", true), 3), 0, 2, 7);

        is("each type once, version 2", Plugs.apple(new int[] {4, 5, 1, 2, 3}, 2), 0, 2, 1);
        is("each type once, version 3", Plugs.apple(new int[] {4, 4, 1}, 3), 0, 2);
        is("a plug nobody knows is left out", Plugs.apple(new int[] {4, 99, 1}, 3), 0, 2);
        for (int v : new int[] {-1, 0, 1, 4, 99}) {
            check("version " + v + ": the profile's plugs", Plugs.apple(aa("auto", "USA", true), v) == null);
        }
        check("no plugs given, or none left: the profile's", Plugs.apple(null, 3) == null && Plugs.apple(new int[0], 3) == null
                && Plugs.apple(new int[] {14}, 2) == null);

        System.out.println("PlugsTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
