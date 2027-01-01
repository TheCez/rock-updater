#!/usr/bin/env python3
"""Runs the real programs, as they are sent, on an emulated Cortex-M4 with the watch's peripherals:
store + install from an update, then a switch, then a switch without a copy.
Usage: emulate.py <0|1> <firmware_dfu.zip> <store.zip> <switch.zip>"""
import json, struct, sys, zipfile, zlib
from unicorn import *
from unicorn.arm_const import *

def app(path):
    z = zipfile.ZipFile(path)
    return z.read(json.loads(z.read("manifest.json"))["manifest"]["application"]["bin_file"])
slot, (fw, full, small) = int(sys.argv[1]), map(app, sys.argv[2:5])
LOW, HIGH = ((0x2C0000, 0x370000), (0x370000, 0x3FF000))[slot]
chip = bytearray(b"\xA5" * 0x800000)

def record(image):
    b = struct.pack("<22I", 1, 0xff, 1, 0, 0, len(image), zlib.crc32(image), 1, *([0] * 14))
    return struct.pack("<I", zlib.crc32(b)) + b

def run(image):
    """What the bootloader sees afterwards: (flash, GPREGRET, seconds of flash and SPI work)"""
    uc = Uc(UC_ARCH_ARM, UC_MODE_THUMB | UC_MODE_MCLASS, UC_CPU_ARM_CORTEX_M4)
    uc.mem_map(0, 0x100000); uc.mem_map(0x20000000, 0x40000)
    uc.mem_write(0, b"\x42" * 0x26000); uc.mem_write(0x26000, image.ljust(0xD2000, b"\xff"))
    uc.mem_write(0xF8000, b"\x42" * 0x7000); uc.mem_write(0xFF000, record(image).ljust(4096, b"\xff"))
    regs, st = {}, dict(us=0.0, mode=0, wel=False, busy=0.0, asleep=True, done=False, gp=0, fed=0.0, wdt=False, started=False)

    def nor(tx, nrx):
        op, a = tx[0], int.from_bytes(tx[1:4], "big")
        if op == 0xAB: st["asleep"] = False; return b""
        assert not st["asleep"]
        busy = st["us"] < st["busy"]
        if op == 5: return bytes([busy])
        assert not busy, hex(op)
        if op == 6: st["wel"] = True
        elif op in (0x66, 0x99): pass
        elif op == 0x9F: return b"\x0b\x40\x17"
        elif op == 3: return bytes(chip[a:a + nrx])
        else:
            assert st["wel"] and LOW <= a < HIGH, hex(a)
            st["wel"] = False
            if op == 0x20: assert a % 4096 == 0; chip[a:a + 4096] = b"\xff" * 4096; st["busy"] = st["us"] + 50000
            elif op == 2:
                d = tx[4:]; assert a % 256 == 0 and len(d) == 256
                chip[a:a + 256] = bytes(x & y for x, y in zip(chip[a:a + 256], d)); st["busy"] = st["us"] + 600
            else: raise AssertionError(hex(op))
        return b""

    def read(uc, off, size, base):
        a = base + off
        if a == 0x40009540: st["us"] += 2; return int(st["us"]) & 0xFFFFFFFF
        if a == 0x40010400: return int(st["wdt"])
        if a == 0x4001E400: return 1
        return regs.get(a, 0)

    def write(uc, off, size, v, base):
        a = base + off; regs[a] = v; st["started"] = True      # main() runs: no more code from flash
        if a in (0x40003010, 0x40004010):                     # SPIM0 / SPIM1 start
            b = a - 0x10; ntx, nrx = regs.get(b + 0x548, 0), regs.get(b + 0x538, 0)
            st["us"] += max(ntx, nrx)                          # 8 MHz
            for p, n in ((b + 0x544, ntx), (b + 0x534, nrx)):
                assert not n or 0x20000000 <= regs[p] and regs[p] + n <= 0x20040000, "EasyDMA reads RAM only"
            if b == 0x40004000:
                out = nor(bytes(uc.mem_read(regs[b + 0x544], ntx)), max(0, nrx - ntx))
                if out: uc.mem_write(regs[b + 0x534] + ntx, out)
            regs[b + 0x118] = 1
        elif a == 0x4001E504: assert v in (0, 1, 2); st["mode"] = v
        elif a == 0x4001E508:
            assert st["mode"] == 2 and v % 4096 == 0 and (0x26000 <= v < 0xF5000 or v == 0xFF000), hex(v)
            uc.mem_write(v, b"\xff" * 4096); st["us"] += 85000
        elif a == 0x40010000: st["wdt"] = True; st["fed"] = st["us"]
        elif a == 0x40010600: assert v == 0x6E524635; st["fed"] = st["us"]
        elif a == 0x4000051C: st["gp"] = v
        elif a == 0xE000ED0C and v == 0x05FA0004: st["done"] = True; uc.emu_stop()
        if st["wdt"]: assert st["us"] - st["fed"] < 5e6, "watchdog"

    for base, n in ((0x40000000, 0x20000), (0x50000000, 0x1000), (0xE000E000, 0x1000)):
        uc.mmio_map(base, n, read, base, write, base)

    errors = []                                               # exceptions in a callback don't stop unicorn
    sys.unraisablehook = lambda e: (errors.append(e.exc_value), uc.emu_stop())
    def flash_write(uc, kind, a, size, v, _):
        ok = st["mode"] == 1 and size == 4 and a % 4 == 0 and (0x26000 <= a < 0xF5000 or a >= 0xFF000) and uc.mem_read(a, 4) == b"\xff" * 4
        if not ok: errors.append(AssertionError("flash write " + hex(a))); uc.emu_stop()
        st["us"] += 41
    def flash_code(uc, a, size, _):
        if st["started"] or a >= 0x26200: errors.append(AssertionError("runs from flash " + hex(a))); uc.emu_stop()
    uc.hook_add(UC_HOOK_MEM_WRITE, flash_write, begin=0, end=0xFFFFF)
    uc.hook_add(UC_HOOK_BLOCK, flash_code, begin=0, end=0xFFFFF)
    sp, pc = struct.unpack_from("<II", image)
    uc.reg_write(UC_ARM_REG_SP, sp)
    uc.emu_start(pc, 0xFFFFFFFE, timeout=170 * 1000000)
    if errors: raise errors[0]
    assert st["done"], "didn't finish, pc %#x" % uc.reg_read(UC_ARM_REG_PC)
    return bytes(uc.mem_read(0, 0x100000)), st["gp"], st["us"] / 1e6

def starts_new(r):
    flash, gp, s = r
    n, crc, code = struct.unpack_from("<III", flash, 0xFF018)
    assert zlib.crc32(flash[0xFF004:0xFF05C]) == struct.unpack_from("<I", flash, 0xFF000)[0], "record"
    assert (gp, code, n, crc) == (0, 1, len(fw), zlib.crc32(fw)) and flash[0x26000:0x26000 + n] == fw
    assert set(flash[:0x26000] + flash[0xF8000:0xFF000]) == {0x42} and set(flash[0xF5000:0xF8000]) == {0xFF}
    return "%.0f s" % s
a = starts_new(run(full)); b = starts_new(run(small))
chip[LOW:LOW + 4096] = b"\xff" * 4096
flash, gp, s = run(small)
assert gp == 1 and flash[0x26000:0x26000 + len(small)] == small and flash[0xFF000:0xFF05C] == record(small), "no copy: back to DfuTarg, nothing changed"
print("EMULATED_OK slot %d: store and install %s, switch %s (CPU time not counted), no copy -> DfuTarg %.0f s" % (slot, a, b, s))
