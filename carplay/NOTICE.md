# Attribution and external dependencies

- [augard/evmaps](https://github.com/augard/evmaps): charging/consumption parameter dictionaries and reference material. The model pairing and Gen5W integration were validated separately; see docs/CONTRACTS.md.
- [HMG-API](https://github.com/VysseCodes/HMG-API): required mod/hook runtime, native recipe engine and signing tools, AGPL-3.0. HMG-API implementation classes and executables are not bundled. Compile-only API stubs adapted from its references retain their upstream licensing; they are excluded from the shipped JAR.
- [NEMESIS](https://github.com/xwtk/hmg_nemesis), by xwtk: AGPL-3.0; not bundled or modified.
- [egmp-aa-ev-feat](https://github.com/willemcvu/egmp-aa-ev-feat): vehicle-data research reference.
- [projection.ev-routing](https://github.com/xwtk/projection.ev-routing), by xwtk and others (GPL-3.0), and [mib2q-carplay](https://github.com/luka-dev/mib2q-carplay-rgi): their documentation says what the charging fields of the iPhone's RouteGuidanceUpdate mean (stop type, charging stations with connector, voltage and power, battery on arrival and departure), and which start parameters ask for them. `src/native/rg_*.c` uses those facts, with parameter names as public iOS symbols have them. No code was copied. None of it has been confirmed on these cars yet.
- OpenJDK, Clang/LLD, R8/D8, Android API classes, JSON-java and pyelftools: external build/test tools, not bundled in release packages.

Original project code is GPL-3.0-or-later. Dependency copyrights/licenses remain applicable; see LICENSE. Manufacturer applications, libraries and firmware are private runtime/test inputs, never distributed here. No signing private keys or raw HU captures are included.

Official NEMESIS wrappers include unmodified HMG-API lifecycle scripts under AGPL-3.0, with the upstream license and a source link. The embedded EV-routing mod retains its own license and signing identity.
