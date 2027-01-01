#!/usr/bin/env python3
"""Make the single update file for the Rock Updater app: firmware and assets in one zip.
  update.json   name, build, sizes, SHA-256 of both parts, CRC of the assets
  firmware.zip  Nordic DFU package of PebbleOS
  assets.zip    Nordic DFU package of the asset installer
  store.zip     the firmware again, packed: keeps a copy on the watch and installs that (kospet_rock_updater/switcher)
Refuses a firmware that expects other assets, and an installer that carries other ones.
Usage: make_update_bundle.py <name> <build> <firmware_dfu.zip> <assets_dfu.zip> <pack.pbpack> <store.zip> <out.zip>"""
import datetime, hashlib, json, os, struct, sys, zipfile, zlib

name, build, fw, assets, pack, store, out = sys.argv[1:]
app = lambda path: (lambda z: z.read(json.loads(z.read("manifest.json"))["manifest"]["application"]["bin_file"]))(zipfile.ZipFile(path))
store_bin = app(store)
pack = open(pack, "rb").read()
crc = struct.unpack_from("<I", pack, 4)[0]
fw_bin, assets_bin = app(fw), app(assets)
assert struct.pack("<II", crc, struct.unpack_from("<I", pack, 8)[0]) in fw_bin, "the firmware expects other assets"
assert build.encode() in fw_bin, "the firmware reports another version"
assert pack in assets_bin, "the installer carries other assets"
assert struct.pack("<II", len(fw_bin), zlib.crc32(fw_bin)) in store_bin, "the packed firmware is another one"
part = lambda path, size: {"sha256": hashlib.sha256(open(path, "rb").read()).hexdigest(), "size": size}
info = {"format": 1, "board": "rock", "name": name, "build": build,
        "created": datetime.datetime.now().strftime("%Y-%m-%d %H:%M"), "assets_crc": "%08x" % crc,
        "firmware": part(fw, len(fw_bin)), "assets": part(assets, len(assets_bin)),
        "store": part(store, len(app(store)))}
with zipfile.ZipFile(out + ".tmp", "w", zipfile.ZIP_STORED) as z:
    z.writestr("update.json", json.dumps(info, indent=1))
    z.write(fw, "firmware.zip"); z.write(assets, "assets.zip"); z.write(store, "store.zip")
os.replace(out + ".tmp", out)
print("BUNDLE_OK %s build %s assets %08x, %d bytes" % (os.path.basename(out), build, crc, os.path.getsize(out)))
