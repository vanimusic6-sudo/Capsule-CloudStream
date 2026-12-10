#!/usr/bin/env bash
set -euo pipefail
build=CapsuleOnline/build
input="$build/libs/CapsuleOnline-11.jar"
out="$build/dex"
test -f "$input"
mkdir -p "$out"
javap -v -classpath "$input" com.capsule.online.CapsulePlugin | grep -F 'com.lagradost.cloudstream3.plugins.CloudstreamPlugin' >/dev/null
args=()
for lib in "$build"/dex-classpath/*.jar; do
  case "$(basename "$lib")" in
    android.jar) ;;
    *) args+=(--classpath "$lib");;
  esac
done
"$ANDROID_HOME/build-tools/36.0.0/d8" --debug --min-api 23 --lib "$ANDROID_HOME/platforms/android-35/android.jar" "${args[@]}" --output "$out" "$input"
python3 - <<'PY'
from pathlib import Path
import json, zipfile
root=Path("CapsuleOnline/build")
dex=root/"dex"/"classes.dex"
assert dex.is_file() and dex.read_bytes().startswith(b"dex\n")
assert len(list(dex.parent.glob("*.dex")))==1
manifest={"pluginClassName":"com.capsule.online.CapsulePlugin","name":"CapsuleOnline","version":11,"requiresResources":False}
with zipfile.ZipFile(root/"CapsuleOnline.cs3","w",compression=zipfile.ZIP_DEFLATED) as z:
    z.write(dex,"classes.dex")
    z.writestr("manifest.json",json.dumps(manifest,separators=(",",":")))
with zipfile.ZipFile(root/"CapsuleOnline.cs3") as z:
    assert z.testzip() is None and set(z.namelist())=={"manifest.json","classes.dex"}
    assert json.loads(z.read("manifest.json"))==manifest
print("CS3 package structure verified")
PY
