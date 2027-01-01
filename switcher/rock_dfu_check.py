#!/usr/bin/env python3
"""Check a Rock app-only DFU package: manifest, hw 52, sd_req, type, size, SHA-256, ECDSA signature
(key = Espruino default DFU key), and that the image is exactly the ELF's flash load range starting
with a valid Cortex-M vector table at 0x26000 and ending below the bootloader (0xF8000).
Usage: rock_dfu_check.py <zip> <elf> <private_key.pem>"""
import hashlib, json, struct, subprocess, sys, zipfile
from cryptography.hazmat.primitives import serialization, hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import encode_dss_signature

def varint(b, i):
    v = s = 0
    while True:
        x = b[i]; i += 1; v |= (x & 0x7f) << s; s += 7
        if x < 0x80: return v, i

def fields(b):
    i, out = 0, []
    while i < len(b):
        k, i = varint(b, i); f, t = k >> 3, k & 7
        if t == 0: v, i = varint(b, i)
        elif t == 2: n, i = varint(b, i); v = b[i:i+n]; i += n
        else: raise ValueError("wire type %d" % t)
        out.append((f, t, v))
    return out

z = zipfile.ZipFile(sys.argv[1]); m = json.loads(z.read("manifest.json"))["manifest"]
assert list(m) == ["application"], m
dat, binf = z.read(m["application"]["dat_file"]), z.read(m["application"]["bin_file"])
packet = dict((f, v) for f, t, v in fields(dat)); signed = fields(packet[2])
command = [v for f, t, v in signed if f == 1][0]; sig = [v for f, t, v in signed if f == 3][0]
init = [v for f, t, v in fields(command) if f == 2][0]; ini = fields(init)
get = lambda n: [v for f, t, v in ini if f == n]
sd = set(); p = get(3)[0]; j = 0
while j < len(p): v, j = varint(p, j); sd.add(v)
assert get(2) == [52] and sd == {0xa9, 0xb6, 0xae} and get(4) == [0] and get(7) == [len(binf)]
assert [v for f, t, v in fields(get(8)[0]) if f == 2][0] == hashlib.sha256(binf).digest()[::-1]
key = serialization.load_pem_private_key(open(sys.argv[3], "rb").read(), None).public_key()
key.verify(encode_dss_signature(int.from_bytes(sig[:32][::-1], "big"), int.from_bytes(sig[32:][::-1], "big")), init, ec.ECDSA(hashes.SHA256()))
sp, reset = struct.unpack_from("<II", binf)
assert 0x20000000 < sp <= 0x20040000 and sp % 8 == 0, hex(sp)
assert 0x26000 <= (reset & ~1) < 0x26000 + len(binf) and reset & 1, hex(reset)
hdr = subprocess.run(["readelf", "-lW", sys.argv[2]], capture_output=True, text=True).stdout
fl = [(int(x[3], 16), int(x[3], 16) + int(x[4], 16)) for x in (l.split() for l in hdr.splitlines() if l.strip().startswith("LOAD")) if int(x[3], 16) < 0x20000000 and int(x[4], 16) > 0]
lo, hi = min(a for a, b in fl), max(b for a, b in fl)
assert lo == 0x26000 and hi <= 0xF8000 and 0 <= len(binf) - (hi - lo) <= 3, (hex(lo), hex(hi), len(binf))  # nrfutil pads to a word
print("DFU_OK app=%d bytes span=0x26000..%#x sp=%#x reset=%#x sd_req=%s hw=52 signature=espruino-default" % (len(binf), hi, sp, reset, sorted(map(hex, sd))))
