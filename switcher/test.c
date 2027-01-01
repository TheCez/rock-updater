/* Host test: store() and install() against simulated external and internal flash, with the bootloader's
 * own check after a power cut at many points. 
 * Usage: test <firmware.bin> <payload> <slot> <part 0..3>: the parts are independent, run them side by side */
#include <assert.h>
#include <setjmp.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
/* zlib's own CRC and inflate judge ours */
#define crc32 zlib_crc32_unused
#include <zlib.h>
#undef crc32
#define PAYLOAD
static uint8_t chip[0x800000], chip0[0x800000], flash[0x100000];
#define APP_MEM (flash + 0x26000)
#define SETTINGS_MEM (flash + 0xFF000)
#include "switch.h"
#define SUM(p, n) ((uint32_t)crc32_z(0, (const uint8_t *)(p), n))

static uint32_t ms, busy_until;
static long ops, cut;                 /* power is lost at this write or erase */
static int wel, asleep, dead, locked, bad_words;
static jmp_buf off;
static uint32_t tick_ms(void) { return ms++; }
static void progress(uint32_t d, uint32_t t) { assert(d <= t); }
static int op(void) { return ++ops == cut; }
static int allowed(uint32_t a, uint32_t n) {
  for (int i = 0; i < 2; i++) if (a >= SLOTS[i].base && a + n <= SLOTS[i].base + SLOTS[i].size) return 1;
  return 0;
}
static void nor_xfer(const uint8_t *tx, int ntx, uint8_t *rx, int nrx) {
  assert(ntx + nrx <= 4 + (int)PROG);
  if (dead) { if (nrx) memset(rx, 0xFF, nrx); return; }
  if (tx[0] == 0xAB) { asleep = 0; return; }
  assert(!asleep);
  const int busy = ms < busy_until;
  const uint32_t a = ntx >= 4 ? (uint32_t)tx[1] << 16 | tx[2] << 8 | tx[3] : 0;
  switch (tx[0]) {
    case 0x05: rx[0] = busy | wel << 1; break;
    case 0x06: assert(!busy); wel = 1; break;
    case 0x66: case 0x99: assert(!busy); break;
    case 0x9F: rx[0] = 0x0B; rx[1] = 0x40; rx[2] = 0x17; break;
    case 0x03: assert(!busy); memcpy(rx, chip + a, nrx); break;
    case 0x20:
      assert(!busy && wel && a % SECTOR == 0 && allowed(a, SECTOR));
      if (op()) { memset(chip + a, 0xA5, 99); longjmp(off, 1); }
      memset(chip + a, 0xFF, SECTOR); wel = 0; busy_until = ms + 50; break;
    case 0x02:
      assert(!busy && wel && a % PROG == 0 && allowed(a, PROG));
      for (int i = 4; i < ntx; i++) chip[a + i - 4] &= tx[i];
      if (op()) { chip[a + 9] = 0; longjmp(off, 1); }
      wel = 0; busy_until = ms + 1; break;
    default: assert(!"unexpected command");
  }
}
static void page_erase(uint32_t a) {
  assert(a % SECTOR == 0 && ((a >= 0x26000 && a < 0xF5000) || a == 0xFF000));
  if (op()) { memset(flash + a, 0xFF, 1000); longjmp(off, 1); }
  memset(flash + a, 0xFF, SECTOR);
}
static void word_write(uint32_t a, uint32_t v) {
  assert(a % 4 == 0 && ((a >= 0x26000 && a < 0xF5000) || (a >= 0xFF000 && a < 0x100000)));
  assert(*(uint32_t *)(flash + a) == 0xFFFFFFFF);
  *(uint32_t *)(flash + a) &= bad_words && bad_words-- ? v & 0xFFFF : v;
  if (op()) longjmp(off, 1);
}
static int write_protected(uint32_t from, uint32_t to) { return locked && from <= 0xFF000 && to > 0xFF000; }

/* ---- the bootloader: nrf_dfu_settings_init() and nrf_dfu_app_is_valid() of SDK 15 */
static void sent(const uint8_t *image, uint32_t n) {
  uint32_t *s = (uint32_t *)SETTINGS_MEM;
  memcpy(APP_MEM, image, n); memset(APP_MEM + n, 0xFF, 0xCF000 - n);
  for (int i = 0; i < 1024; i++) s[i] = i < 0x17 ? 0 : rand();
  s[1] = 1; s[6] = n; s[7] = SUM(image, n); s[8] = 1; s[13] = 0x26000;
  s[0] = SUM(s + 1, 0x58);
}
static int starts(const uint8_t *image, uint32_t n) {
  const uint32_t *s = (uint32_t *)SETTINGS_MEM;
  return s[0] == SUM(s + 1, 0x58) && s[8] == 1 && s[6] && s[6] <= 0xD2000 &&
         s[7] == SUM(APP_MEM, s[6]) && s[6] == n && !memcmp(APP_MEM, image, n);
}

static uint8_t load[0x100000] __attribute__((aligned(4))), tool[HOLD * SECTOR], image[0xD0000], fw[0xD0000];
static uint32_t nload, nfw;
static int which;
static int boot(const uint8_t *img, uint32_t n, int with_payload) {  /* -1: power lost */
  asleep = 1; wel = 0; busy_until = ms; z.out = 0;
  if (setjmp(off)) return -1;
  int r = with_payload ? store(which, load) : SW_OK;
  (void)img;
  return r ? r : install(which, n);
}
static void fresh(const uint8_t *img, uint32_t n) {
  for (uint32_t i = 0; i < sizeof chip; i += 4) *(uint32_t *)(chip + i) = rand();
  memcpy(chip0, chip, sizeof chip);
  sent(img, n); ops = cut = 0; dead = locked = bad_words = 0;
}
static void untouched(void) {
  const uint32_t a = SLOTS[which].base, b = a + SLOTS[which].size;
  assert(!memcmp(chip, chip0, a) && !memcmp(chip + b, chip0 + b, sizeof chip - b));
}
int main(int argc, char **argv) {
  assert(argc == 5);
  const int part = atoi(argv[4]);
  srand(1 + part);
  FILE *f = fopen(argv[1], "rb"); assert(f); nfw = fread(fw, 1, sizeof fw, f); fclose(f);
  f = fopen(argv[2], "rb"); assert(f); nload = fread(load, 1, sizeof load, f); fclose(f);
  which = atoi(argv[3]);
  for (uint32_t i = 0; i < sizeof tool; i++) tool[i] = rand();
  const uint32_t nimage = nload + 6000;            /* the program with its payload */
  for (uint32_t i = 0; i < nimage; i++) image[i] = rand();

  fresh(image, nimage);
  assert(boot(image, nimage, 1) == SW_OK && starts(fw, nfw)); untouched();
  const long all = ops;
  sent(tool, sizeof tool); ops = 0;
  assert(boot(tool, sizeof tool, 0) == SW_OK && starts(fw, nfw));
  const long quick = ops;
  static uint8_t stored[sizeof chip]; memcpy(stored, chip, sizeof chip);

  /* again with the same firmware: nothing is written to the external flash */
  sent(image, nimage); ops = 0;
  assert(boot(image, nimage, 1) == SW_OK && starts(fw, nfw) && !memcmp(stored, chip, sizeof chip));

  /* Power cuts during a switch: either the program starts again and finishes, or DfuTarg */
  int resumed = 0, dfu = 0;
  if (part < 2) for (int i = part; i < 300; i += 2) {
    sent(tool, sizeof tool); ops = 0;
    cut = i < 40 ? 1 + i : i < 100 ? quick - (i - 40) : i < 200 ? quick - 23 - 50 - rand() % 2200 : 1 + rand() % quick;
    assert(boot(tool, sizeof tool, 0) == -1);
    cut = 0;
    if (starts(tool, sizeof tool)) { resumed++; assert(boot(tool, sizeof tool, 0) == SW_OK && starts(fw, nfw)); }
    else if (!starts(fw, nfw)) {
      dfu++;                                       /* the phone sends it again */
      sent(tool, sizeof tool); assert(boot(tool, sizeof tool, 0) == SW_OK && starts(fw, nfw));
    }
    assert(!memcmp(stored, chip, sizeof chip));
  }
  assert(part > 1 || (resumed > 50 && dfu > 10));

  /* Power cuts while storing and installing */
  if (part == 2) for (int i = 0; i < 60; i++) {
    fresh(image, nimage); cut = i < 20 ? 1 + i : 1 + rand() % all;
    assert(boot(image, nimage, 1) == -1);
    cut = 0;
    sent(tool, sizeof tool);                       /* a switch now: the whole copy, or none */
    const int r = boot(tool, sizeof tool, 0);
    assert(r == SW_OK ? starts(fw, nfw) : r == SW_NO_COPY && starts(tool, sizeof tool));
    sent(image, nimage);
    assert(boot(image, nimage, 1) == SW_OK && starts(fw, nfw)); untouched();
  }

  if (part != 3) goto end;
  /* Refusals: internal flash must not change */
#define REFUSES(code, change) do { \
    fresh(tool, sizeof tool); memcpy(chip, stored, sizeof chip); change; \
    static uint8_t was[sizeof flash]; memcpy(was, flash, sizeof flash); \
    assert(boot(tool, sizeof tool, 0) == code && !memcmp(was, flash, sizeof flash)); } while (0)
  REFUSES(SW_NO_COPY, memset(chip + SLOTS[which].base, 0xFF, SECTOR));
  REFUSES(SW_NO_COPY, chip[SLOTS[which].base + SECTOR + 77777] ^= 1);
  REFUSES(SW_NO_COPY, ((uint32_t *)(chip + SLOTS[which].base))[3] = 0xFFFFFFFC);
  REFUSES(SW_NO_CHIP, dead = 1);
  REFUSES(SW_PROTECTED, locked = 1);
  REFUSES(SW_BOOTLOADER, SETTINGS_MEM[20] ^= 1);
  REFUSES(SW_BOOTLOADER, APP_MEM[100] ^= 1);
  /* Words that didn't program are written again */
  fresh(tool, sizeof tool); memcpy(chip, stored, sizeof chip); bad_words = 3;
  assert(boot(tool, sizeof tool, 0) == SW_OK && starts(fw, nfw));
  fresh(tool, sizeof tool); memcpy(chip, stored, sizeof chip); bad_words = 1 << 30;
  assert(boot(tool, sizeof tool, 0) == SW_VERIFY && starts(tool, sizeof tool));
  /* A damaged payload never becomes a copy; a damaged stream never starts, even if its CRC were right */
  struct head h;
  for (int i = 0; i < 40; i++) {
    const uint32_t at = 16 + rand() % (nload - 16);
    fresh(image, nimage); load[at] ^= 1 << i % 8;
    assert(boot(image, nimage, 1) == SW_PAYLOAD && starts(image, nimage) && !copy_ok(&SLOTS[which], &h));
    ((struct head *)load)->packed_crc = SUM(load + 16, nload - 16);
    const int r = boot(image, nimage, 1);          /* the unused bits after the end of the stream may differ */
    assert(r == SW_OK ? starts(fw, nfw) : r == SW_VERIFY && !starts(fw, nfw));
    load[at] ^= 1 << i % 8; ((struct head *)load)->packed_crc = SUM(load + 16, nload - 16);
  }
end:
  printf("switcher OK (slot %d, part %d, %u bytes; power cuts: %d resumed, %d back to DfuTarg)\n", which, part, nfw, resumed, dfu);
}
