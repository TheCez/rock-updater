#!/usr/bin/env python3
"""Make the Rock Updater file of an Espruino (C16 Open) build: update.json, firmware.zip and
store.zip (packed: keeps a copy on the watch and installs that; kospet_rock_updater/switcher), no assets.
Refuses a build whose Storage could reach PebbleOS's part of the watch's flash.
Usage: make_espruino_bundle.py <firmware/out of the Espruino project> <out.zip>"""
import datetime, hashlib, json, os, re, subprocess, sys, tempfile, zipfile

src, out = sys.argv[1:]
fw = os.path.join(src, "c16_open_dfu.zip")
release = dict(l.strip().split("=", 1) for l in open(os.path.join(src, "RELEASE.txt")) if "=" in l)
commit = release["c16_commit"]
data = open(fw, "rb").read()
assert hashlib.sha256(data).hexdigest() == release["dfu_zip_sha256"], "the DFU file isn't the one of RELEASE.txt"
assert not commit.endswith("-dirty"), "build from a commit, so that the version on the watch says what it is"
z = zipfile.ZipFile(fw)
manifest = json.loads(z.read("manifest.json"))["manifest"]
assert list(manifest) == ["application"], "application only"
app = z.read(manifest["application"]["bin_file"])
assert commit.encode() in app, "the firmware is from another commit"
assert b"Flash after Storage is reserved" in app, "this build could overwrite PebbleOS's data"
build = release["version"]  # 2v29.655-001; the app reads both halves from the watch
base, ours = build.split("-")
assert re.search(rb"(?<![\w.])" + re.escape(base.encode()) + rb"(?![\w.])", app), "the firmware reports another Espruino version"
assert b'build="%s"' % ours.encode() in app, "the firmware has another maintenance number"
with tempfile.TemporaryDirectory() as tmp:
    subprocess.run([os.path.join(os.path.dirname(os.path.abspath(__file__)), "build.sh"), "1", fw, tmp + "/store.zip"], check=True)
    store = open(tmp + "/store.zip", "rb").read()
    store_size = zipfile.ZipFile(tmp + "/store.zip").getinfo("switch_store.bin").file_size
info = {"format": 1, "board": "rock", "system": "espruino", "name": "espruino", "build": build,
        "created": datetime.datetime.now().strftime("%Y-%m-%d %H:%M"),
        "firmware": {"sha256": hashlib.sha256(data).hexdigest(), "size": len(app)},
        "store": {"sha256": hashlib.sha256(store).hexdigest(), "size": store_size}}
with zipfile.ZipFile(out + ".tmp", "w", zipfile.ZIP_STORED) as z:
    z.writestr("update.json", json.dumps(info, indent=1))
    z.writestr("firmware.zip", data)
    z.writestr("store.zip", store)
os.replace(out + ".tmp", out)
print("BUNDLE_OK %s build %s, %d bytes" % (os.path.basename(out), build, os.path.getsize(out)))
