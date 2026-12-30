#!/bin/sh
# Every reason preconditioning can wait for (the EV log's precond_wait) is explained in
# docs/LOGGING.md and named in tools/evlog_schema.json. The codes are read from the sources.
set -e
cd "$(dirname "$0")/../.."
python3 -I - <<'P'
import glob, re, sys
p = "/com/google/android/projection/protocol/"
src = "".join(open(f, encoding="utf-8").read() for f in ["gpm-ev/src" + p + "PrecondCore.java", "hmgapi-mod/src" + p + "Precond.java"]
              + glob.glob("hmgapi-mod/service/src" + p + "*.java") + glob.glob("hmgapi-mod/shared/src" + p + "PrecondHub.java"))
codes = set(re.findall(r'(?:waiting|Refused)\("([a-z_]+)', src)) | set(re.findall(r'return "([a-z]+(?:_[a-z]+)*)";', src)) | set(re.findall(r'"([a-z]+_(?:unreadable|down))"', src))
codes -= {"aa", "cp", "ok"}
doc = open("docs/LOGGING.md", encoding="utf-8").read()
schema = re.search(r'why battery preconditioning is waiting[^"]*', open("tools/evlog_schema.json", encoding="utf-8").read()).group(0)
gone = [c for c in sorted(codes) if not re.search(r"^\| `%s(:<value>)?` \|" % c, doc, re.M) or not re.search(r"\b%s\b" % c, schema)]
ok = len(codes) >= 20 and not gone
print(("ok    " if ok else "FAIL  ") + "%d wait codes in the sources, not explained: %s" % (len(codes), ", ".join(gone) or "none"))
if not ok: print("      " + " ".join(sorted(codes)))
sys.exit(not ok)
P
