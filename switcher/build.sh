#!/bin/bash
# Builds and checks the switcher.
#   build.sh                                   the two small ones, into the app's assets
#   build.sh <0|1> <firmware_dfu.zip> <out.zip>  a self-storing firmware (0 PebbleOS, 1 Espruino), for the update files
set -euo pipefail
# Needs an Arm GCC (ROCK_ARM: its prefix), Nordic's nrfutil with nrf5sdk-tools (ROCK_NRFUTIL), Espruino's published development key (ROCK_KEY)
# and Python with cryptography and unicorn (ROCK_PY). The two firmware repositories' scripts set these.
D="$(cd "$(dirname "$0")" && pwd)"
T="${ROCK_ARM:-arm-none-eabi}"; PY="${ROCK_PY:-python3}"; KEY="${ROCK_KEY:?path of dfu_private_key.pem}"; NRFUTIL="${ROCK_NRFUTIL:-nrfutil}"
W="$(mktemp -d)"; trap 'rm -rf "$W"' EXIT

make_zip() { # slot, out.zip, name, extra gcc flags
  local slot=$1 out=$2 n=$3; shift 3
  "$T-gcc" -mcpu=cortex-m4 -mthumb -mfloat-abi=soft -Os -ffreestanding -fno-tree-loop-distribute-patterns -nostdlib \
    -Wall -Wextra -Werror -Wno-override-init -DSLOT="$slot" "$@" -I"$D" -T "$D/link.ld" -Wl,--gc-sections,--no-warn-rwx-segments "$D/main.c" -lgcc -o "$W/$n.elf"
  "$T-objcopy" -O ihex "$W/$n.elf" "$W/$n.hex"
  rm -f "$out"
  "$NRFUTIL" nrf5sdk-tools pkg generate "$out" --application "$W/$n.hex" --application-version 0xff \
    --hw-version 52 --sd-req 0xa9,0xb6,0xae --key-file "$KEY" >/dev/null
  "$PY" "$D/rock_dfu_check.py" "$out" "$W/$n.elf" "$KEY"
}

if [ $# = 0 ]; then
  A="$D/../app/src/main/assets"; mkdir -p "$A"
  make_zip 0 "$A/switch_pebble.zip" switch_pebble
  make_zip 1 "$A/switch_espruino.zip" switch_espruino
  for n in pebble espruino; do
    # HOLD pages: only then a switch that was interrupted continues by itself
    [ "$(unzip -p "$A/switch_$n.zip" '*.bin' | wc -c)" -le 8192 ] || { echo "the switcher must fit 8192 bytes"; exit 1; }
  done
else
  SLOT=$1; FW="$(realpath "$2")"; OUT="$(realpath -m "$3")"
  "$PY" - "$FW" "$W/fw.bin" "$W/payload" <<'PY'
import json, struct, sys, zipfile, zlib
z = zipfile.ZipFile(sys.argv[1])
fw = z.read(json.loads(z.read("manifest.json"))["manifest"]["application"]["bin_file"])
assert len(fw) % 4 == 0
c = zlib.compressobj(9, zlib.DEFLATED, -15, 9)
open(sys.argv[2], "wb").write(fw)
packed = c.compress(fw) + c.flush()
open(sys.argv[3], "wb").write(struct.pack("<IIII", len(fw), zlib.crc32(fw), len(packed), zlib.crc32(packed)) + packed)
PY
  gcc -O2 -g -fsanitize=address,undefined -Wall -Wextra -o "$W/test" "$D/test.c" -lz
  pids=(); for part in 0 1 2 3; do ASAN_OPTIONS=detect_leaks=0 "$W/test" "$W/fw.bin" "$W/payload" "$SLOT" $part & pids+=($!); done
  make_zip "$SLOT" "$OUT" switch_store -DPAYLOAD "-DPAYLOAD_FILE=\"$W/payload\""
  A="$D/../app/src/main/assets"; [ "$SLOT" = 0 ] && A="$A/switch_pebble.zip" || A="$A/switch_espruino.zip"
  "$PY" "$D/emulate.py" "$SLOT" "$FW" "$OUT" "$A" & pids+=($!)
  for p in "${pids[@]}"; do wait "$p" || { rm -f "$OUT"; exit 1; }; done
fi
