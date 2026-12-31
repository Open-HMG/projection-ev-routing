# Compatibility

One mod ZIP accepts the Ioniq 5 model families NEEV23 and NEEV, the Ioniq 6 family CEEV and the EV6 family CVEV without restricting region or firmware. The combined mod (`egmp-aa-ev`) also gives NEEV23SE the Ioniq 5 profiles: HMG-API's US 260507 and 260903 maps are for NEEV, NEEV23 and NEEV23SE alike, with the same files, and the battery is chosen from the BMS on the car; no NEEV23SE has tried it yet. This mod on its own still leaves it out. The tested baseline remains USA 260507. Runtime selects a prepared profile by the BMS nominal capacity (within 1,000 Wh; another plausible capacity gets the nearest profile scaled to it, as a logged estimate): Ioniq 5 supports 58, 72.6, 77.4 and 84 kWh; Ioniq 6 supports 53 and 77.4 kWh; EV6 supports 58, 77.4 and 84 kWh. EV6 and Ioniq 6 energy-model values are unvalidated and may produce inaccurate Apple Maps estimates.

Required on-disk MD5s:

| Library | MD5 |
|---|---|
| libiap2session.so | fc7cb675b46a44bd893a1edc054c5e71 |

HMG-API must resolve its map on the actual car, with every iAP2 service point the mod needs: `iap2.service.on_create`, `on_destroy`, `on_bind`, `native_handle` and `native_lock`. The Korean EV6's map (`CVEV.KOR.`, 260902, in HMG-API 1.1.0-rc.10) lacks all but `on_create`, because it was made from a Car Report older than those points. There the mod installs but stays inactive, and logs `missing hook map`. HMG-API also turns off the mod's hooks there, since it declares `on_destroy`. A Car Report from a current HMG-API would map them. The Korean Ioniq 5 (`NEEV.KOR.`) and Ioniq 6 (`CEEV.KOR.`) 260902 maps have all five.

## Reading Apple Maps' next stop (the combined mod only)

With "Precondition the battery for Apple Maps" on "Watch only" or "On", the mod changes two
pointers of `libiap2session.so` in the CarPlay service's memory: the handler in the table row
for message 0x5201, and the slot the route guidance start takes its packet builder from. No
code and no file changes. This is outside HMG-API's native recipes, so HMG-API neither shows
it nor reports a conflict. If another mod has changed either pointer, ours refuses, says so
in the log, and the rest of CarPlay EV goes on. A mod that changes them after ours is not
noticed unless it checks too.

It is off by default (`precond_carplay`), and this mod on its own never does it. After two
crashes in a row the combined mod leaves the pointers alone by itself. To try again, set the
setting to Off, restart, then turn it on and restart.

## Startup checks

Startup repeats both native-hash and required-point checks; unknown native layouts remain inactive. Accepting a model family does not establish the mod's native ABI, battery-profile fit or contract accuracy on every vehicle in that family.

On a native-library mismatch, the mod remains inactive and logs `libiap2session.so`'s expected hash, actual hash and explicit `match` or `MISMATCH` status (`unavailable` if it cannot be read). The hash guard runs at startup; accepting a model identifier does not bypass it. `libiap2client.so` is not loaded, patched or used by this mod and is not a compatibility requirement.
