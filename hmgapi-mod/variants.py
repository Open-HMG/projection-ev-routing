#!/usr/bin/env python3
"""The mod's two builds, from hmgapi-mod/mod.json and settings.json:

  egmp-aa-ev             as written, HMG-API 2.0 or newer: CarPlay Identity (carplay-identity) and
                         the Wireless CarPlay + Android Auto mod (2.x or 3.x) are optional
                         requirements. With either one's CarPlay identification API the CarPlay
                         half (carplay/) runs; without (no iPhone), the Android Auto half runs
                         alone. CarPlay Identity (not released yet) needs no Wi-Fi chip; the
                         Wireless mod itself does. The 2.0 floor is because
                         HMG-API before 2.0 reads an optional requirement as a plain one, and the
                         two providers conflict. Maps' route data (battery preconditioning):
                         Wireless 2.x's turn-by-turn library patch, Phone Turn-by-Turn's, or else
                         its own copy of that patch, as the standalone build carries.
  egmp-aa-ev-standalone  no Wireless mod: wired Android Auto or the car's own wireless
                         Android Auto. Everything, preconditioning included where it has the
                         route data: it carries the Wireless mod's turn-by-turn library
                         recipes itself (hmgapi-mod/route/, credited there), each merged with
                         the energy model's recipe for the same library build, since HMG-API
                         applies one recipe per library for a mod. No "requires", and so no
                         CarPlay half. Each conflicts with the other.
                         It is for HMG-API 1.x units (1.1.0 or newer: see standalone()), which
                         can't take the full build. On 2.0 the
                         full build does all of this without the Wireless mod too, and "replaces"
                         this one: the catalogue offers it to this one's owners and swaps them. So
                         don't list a 0.9 standalone in HMG-API's catalogue (2.0 owners would be
                         offered both); its zip is for 1.x owners to install from USB. Its "hmgapi"
                         stays open upwards on purpose: with an upper bound HMG-API's own update to
                         2.0 would be refused, or this mod left not loading, before the swap.

  variants.py <full|standalone> <out dir>    writes mod.json and settings.json there
"""
import json, os, sys

HERE = os.path.dirname(os.path.abspath(__file__))
STANDALONE = "egmp-aa-ev-standalone"
# the CarPlay half's settings (the full build only)
CARPLAY_SETTINGS = ("carplay_ev", "precond_carplay", "carplay_learned_consumption", "battery_capacity_wh_override")
# what the other settings' descriptions say about CarPlay, and the standalone build's words for it
STANDALONE_TEXTS = {
    "preconditioning": [
        ("Applies to Google Maps; for Apple Maps see the CarPlay setting. ", ""),
        ("Needs Maps' route data: from the Wireless CarPlay + Android Auto mod's turn-by-turn (2.x), "
         "Phone Turn-by-Turn, or this mod's own Android Auto library patch",
         "Needs Maps' route data: from Phone Turn-by-Turn, or this build's own Android Auto library patch")],
    "ev_connectors": [
        ("The plugs Maps is told the car takes, on both phones (Google Maps and Apple Maps), which",
         "The plugs Google Maps is told the car takes, which"),
        (" An iPhone may need to be paired with the car again after a change.", "")],
    "model_learning": [
        (" (Apple Maps too, with its preconditioning setting on Watch only or On)", "")],
    "ev_connector_nacs": [
        (" Apple Maps needs the CarPlay Identity mod, and the iPhone may need to be paired with the car again.", "")],
}
# the CarPlay half's author (Isaac Wisdom, egmp-carplay-ev-routing): credited where it's in the build
CARPLAY_AUTHORS = ("isaacwisdom",)


def standalone(mod, settings):
    mod = dict(mod)
    mod["id"] = STANDALONE
    mod["name"] = "EV routing for Android Auto (E-GMP), standalone"
    # (NEMESIS shows at most 256 characters, with "<name> <version>, a HMG-API mod (needs HMG-API). " first)
    mod["description"] = ("Wired or the car's own wireless Android Auto. Google Maps EV routing: battery, "
                          "charge curves, EV plugs, DC preconditioning. Built for E-GMP; other EVs learn as they go.")
    mod.pop("requires", None)
    # no optional requirements, so nothing that needs HMG-API 2.0: it stays installable on 1.x.
    # From 1.1.0 on: before it, every reading of the car took 3 s and came back as an error with
    # the right values (HMG-API #145), so the relay service would never precondition
    mod["hmgapi"] = ">=1.1.0"
    # the models it had (the first entry) only: the newer builds' products and firmware (the
    # rest) have maps on HMG-API 2.0 alone, and on 1.x it would install with its hooks off. On
    # 2.0 those cars take egmp-aa-ev, whose Wireless mod is optional (AwsomeFox on #60)
    assert set(mod["system"][0]) == {"model"}, "mod.json's first system entry isn't the model list: update variants.py"
    mod["system"] = mod["system"][:1]
    mod["conflicts"] = ["egmp-aa-ev"]
    mod["nemesis_conflicts"] = ["hmgapi.egmp-aa-ev", "aa.ev.model"]
    # HMG-API prefixes the mod's own log lines with its id
    mod["logs"] = dict(mod["logs"], match=["[%s]" % STANDALONE])
    # no CarPlay half: it needs a CarPlay identification API (CarPlay Identity, or the Wireless
    # mod 2.2+), which only a mod that (optionally) requires one can use (HmgApiEntry.carPlayHalf)
    mod["name"] = mod["name"].replace(" and CarPlay", "")
    mod.pop("replaces", None)
    mod.pop("parts", None)
    mod["hooks"] = dict(mod["hooks"], points={p: m for p, m in mod["hooks"]["points"].items() if not p.startswith("iap2.")})
    mod["logs"] = dict(mod["logs"], tags=[t for t in mod["logs"]["tags"] if t != "CarPlayEV"])
    mod["authors"] = [a for a in mod["authors"] if a not in CARPLAY_AUTHORS]
    mod["license"] = "AGPL-3.0"
    keep = []
    for s in settings["settings"]:
        if s["key"] in CARPLAY_SETTINGS:
            continue
        for old, new in STANDALONE_TEXTS.get(s["key"], []):
            assert old in s["description"], "settings.json %s text changed: update variants.py" % s["key"]
            s = dict(s, description=s["description"].replace(old, new))
        keep.append(s)
    return mod, dict(settings, settings=keep)


ROUTE = os.path.join(HERE, "route")
RECIPES = os.path.join(HERE, "recipes")
LIB = "libautoreceiver_infobank.so"


def body(text):
    """a recipe's lines but its id and file lines"""
    return [l for l in text.splitlines() if l.split()[:1] not in (["id"], ["file"])]


def route_recipes(mod, out):
    """
    Both builds' library recipes: for each Wireless turn-by-turn recipe
    (route/aa-tbt-<md5>), one recipe with the energy model's patches for that build too
    (ev-sensor-route-<md5>), or the route data alone (route-<md5>). They go first in
    hooks.native, before the energy model's own recipes (which still apply where the
    route data's don't fit); HMG-API applies the first that fits. Beside Wireless 2.x (the full build
    requires it, so loads after it) its own turn-by-turn patch is on those bytes first, and the energy
    model's alone fits; beside Wireless 3.0 (no library patch) the route data is ours; beside Phone
    Turn-by-Turn ours waits for its patch (HmgApiEntry.yieldRoute), and the energy model's fits.
    """
    os.makedirs(os.path.join(out, "recipes"), exist_ok=True)
    names = []
    for f in sorted(os.listdir(ROUTE)):
        if not (f.startswith("aa-tbt-") and f.endswith(".recipe")):
            continue
        md5 = f[len("aa-tbt-"):-len(".recipe")]
        tbt = open(os.path.join(ROUTE, f)).read()
        ev = os.path.join(RECIPES, "ev-sensor-%s.recipe" % md5)
        if os.path.exists(ev):
            rid = "ev-sensor-route-" + md5
            parts = ["# egmp-aa-ev: ev-sensor-%s (the energy model) and the Wireless mod's" % md5,
                     "# aa-tbt-%s (Maps' route data, copied unchanged: hmgapi-mod/route/) in one recipe," % md5,
                     "# since HMG-API applies one recipe per library for a mod.",
                     "id " + rid, "file /system/lib/" + LIB] + body(open(ev).read()) + body(tbt)
        else:
            rid = "route-" + md5
            parts = ["# egmp-aa-ev: the Wireless mod's aa-tbt-%s (Maps' route data, copied" % md5,
                     "# unchanged: hmgapi-mod/route/); no energy model recipe for this build yet.",
                     "id " + rid, "file /system/lib/" + LIB] + body(tbt)
        with open(os.path.join(out, "recipes", rid + ".recipe"), "w") as w:
            w.write("\n".join(parts) + "\n")
        names.append("recipes/%s.recipe" % rid)
    nat = mod["hooks"]["native"]
    nat[LIB] = names + nat[LIB]
    return route_sites(mod, out)


def site_names(lines):
    return {l.split()[1] for l in lines if l.split()[:1] == ["site"]}


def route_sites(mod, out):
    """
    The same for the relocatable recipes (hooks.native_sites, HMG-API 2.0): for each of
    projection-tbt's aa-tbt*.sites (route/, one per combination of the library's string
    helpers), one recipe with recipes/ev-sensor.sites in it too (ev-sensor-route*.sites)
    ahead of ev-sensor.sites, and the route data alone (route*.sites) after it, for builds
    the energy model's sites don't fit. HMG-API tries them in order and takes the first
    that fits, so a build gets both where both fit, else the energy model's (beside
    projection-tbt, whose patch is on those bytes first), else the route data's.
    """
    ev = body(open(os.path.join(RECIPES, "ev-sensor.sites")).read())
    both, alone = [], []
    for f in sorted(os.listdir(ROUTE), key=lambda f: (f != "aa-tbt.sites", f)):
        if not (f.startswith("aa-tbt") and f.endswith(".sites")):
            continue
        suffix = f[len("aa-tbt"):-len(".sites")]
        tbt = body(open(os.path.join(ROUTE, f)).read())
        clash = site_names(ev) & site_names(tbt)
        assert not clash, "ev-sensor.sites and route/%s both name site %s" % (f, ", ".join(sorted(clash)))
        for rid, head, lines, to in (
                ("ev-sensor-route" + suffix,
                 ["# egmp-aa-ev: recipes/ev-sensor.sites (the energy model) and projection-tbt's",
                  "# %s (Maps' route data, copied unchanged: hmgapi-mod/route/) in one" % f,
                  "# relocatable recipe, since HMG-API applies one recipe per library for a mod."], ev + tbt, both),
                ("route" + suffix,
                 ["# egmp-aa-ev: projection-tbt's %s (Maps' route data, copied unchanged:" % f,
                  "# hmgapi-mod/route/), for builds recipes/ev-sensor.sites doesn't fit."], tbt, alone)):
            with open(os.path.join(out, "recipes", rid + ".sites"), "w") as w:
                w.write("\n".join(head + ["id " + rid, "file /system/lib/" + LIB] + lines) + "\n")
            to.append("recipes/%s.sites" % rid)
    ns = mod["hooks"]["native_sites"]
    ns[LIB] = both + ns[LIB] + alone
    return mod


def main():
    kind, out = sys.argv[1], sys.argv[2]
    mod = json.load(open(os.path.join(HERE, "mod.json")))
    settings = json.load(open(os.path.join(HERE, "settings.json")))
    if kind == "standalone":
        mod, settings = standalone(mod, settings)
    elif kind != "full":
        sys.exit("variants.py: full or standalone, not %r" % kind)
    os.makedirs(out, exist_ok=True)
    mod = route_recipes(mod, out)   # both builds: see route_recipes
    for name, d in (("mod.json", mod), ("settings.json", settings)):
        with open(os.path.join(out, name), "w") as f:
            json.dump(d, f, indent=2, ensure_ascii=False)
            f.write("\n")
    print(mod["id"])


if __name__ == "__main__":
    main()
