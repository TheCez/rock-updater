/* Keeps a packed copy of each system's firmware in the external flash, and installs one from there.
 * store(): copies the packed firmware this image carries into its slot. install(): unpacks a slot into the
 * internal flash, then corrects the bootloader's record of the application (size, CRC), so that it starts.
 * Power lost at any point: the bootloader finds a wrong CRC and stays in DfuTarg, or starts this program
 * again if that is still whole (without a payload it fits HOLD pages, which are replaced last).
 * The includer provides nor_xfer(), tick_ms() (feeds the watchdog), progress(), page_erase(),
 * word_write(), write_protected(), and APP_MEM / SETTINGS_MEM to read internal flash. */
#include <stdint.h>

#define SECTOR 4096u
#define PROG   256u
#define MAGIC  0x57534B52u            /* "RKSW" */
#define APP_START 0x26000u
#define APP_MAX   0xCF000u            /* up to 0xF5000: Espruino's Bluetooth pairings are behind it */
#define SETTINGS  0xFF000u            /* bootloader settings page */

#define HOLD 2u

/* Free space of both systems: behind PebbleOS's assets (0x200000, up to 768 KiB), before its mfg-info (0x3ff000).
 * Packed, the largest firmware that fits the internal flash (APP_MAX) fits here too: PebbleOS packs to 73 %,
 * Espruino to 61 %. First sector: MAGIC and the payload's header, written last; then the packed data. */
struct slot { uint32_t base, size; };
static const struct slot SLOTS[2] = {{0x2C0000, 0xB0000}, {0x370000, 0x8F000}};  /* PebbleOS, Espruino */
/* size and CRC of the firmware, then of its deflate stream, which follows */
struct head { uint32_t size, crc, packed, packed_crc; };

enum { SW_OK, SW_NO_CHIP, SW_BOOTLOADER, SW_PROTECTED, SW_NO_COPY, SW_VERIFY, SW_PAYLOAD };

static void nor_xfer(const uint8_t *tx, int ntx, uint8_t *rx, int nrx);  /* ntx + nrx <= 4 + PROG */
static uint32_t tick_ms(void);
static void progress(uint32_t done, uint32_t total);
static void page_erase(uint32_t addr);
static void word_write(uint32_t addr, uint32_t value);
static int write_protected(uint32_t from, uint32_t to);

static uint32_t buf[SECTOR / 4];

static uint32_t crc32(uint32_t crc, const void *data, uint32_t n) {  /* as zlib and the bootloader; start with 0 */
  static uint32_t t[256];
  const uint8_t *p = data;
  if (!t[1]) for (uint32_t i = 0; i < 256; i++) {
    uint32_t c = i;
    for (int k = 0; k < 8; k++) c = c & 1 ? c >> 1 ^ 0xEDB88320u : c >> 1;
    t[i] = c;
  }
  crc = ~crc;
  while (n--) crc = crc >> 8 ^ t[(crc ^ *p++) & 255];
  return ~crc;
}
static int same(const void *a, const void *b, uint32_t n) {
  const uint8_t *x = a, *y = b;
  while (n--) if (*x++ != *y++) return 0;
  return 1;
}

/* ---- external flash ---- */
static void nor_cmd(uint8_t c) { nor_xfer(&c, 1, 0, 0); }
static int nor_idle(uint32_t limit_ms) {
  const uint32_t t = tick_ms();
  for (;;) {
    uint8_t c = 0x05, s = 0xFF;
    nor_xfer(&c, 1, &s, 1);
    if (!(s & 1)) return 1;
    if (tick_ms() - t > limit_ms) return 0;
  }
}
static int nor_wake(void) {
  nor_cmd(0xAB);                                 /* release from deep power-down */
  for (uint32_t t = tick_ms(); tick_ms() - t < 3;) {}
  if (!nor_idle(5000)) return 0;                 /* an erase the last firmware left running */
  nor_cmd(0x66); nor_cmd(0x99);                  /* software reset, as PebbleOS does */
  for (uint32_t t = tick_ms(); tick_ms() - t < 3;) {}
  uint8_t c = 0x9F, id[3] = {0};
  nor_xfer(&c, 1, id, 3);
  return !((id[0] == 0x00 || id[0] == 0xFF) && id[0] == id[1] && id[1] == id[2]);
}
static void nor_addr(uint8_t *c, uint8_t op, uint32_t a) { c[0] = op; c[1] = a >> 16; c[2] = a >> 8; c[3] = a; }
static void nor_read(uint32_t a, void *to, uint32_t n) {
  for (uint32_t o = 0; o < n; o += PROG) {
    uint8_t c[4];
    nor_addr(c, 0x03, a + o);
    nor_xfer(c, 4, (uint8_t *)to + o, n - o < PROG ? n - o : PROG);
  }
}
#ifdef PAYLOAD
static int nor_erase(uint32_t a) {
  uint8_t c[4];
  nor_addr(c, 0x20, a);
  nor_cmd(0x06);
  nor_xfer(c, 4, 0, 0);
  return nor_idle(3000);
}
/* A whole sector, unless it already holds this */
static int nor_sector(uint32_t a, const uint8_t *data) {
  static uint32_t back[SECTOR / 4];
  for (int tries = 0;; tries++) {
    nor_read(a, back, SECTOR);
    if (same(back, data, SECTOR)) return 1;
    if (tries == 3 || !nor_erase(a)) return 0;
    for (uint32_t o = 0; o < SECTOR; o += PROG) {
      uint8_t w[4 + PROG];
      nor_addr(w, 0x02, a + o);
      for (uint32_t i = 0; i < PROG; i++) w[4 + i] = data[o + i];
      nor_cmd(0x06);
      nor_xfer(w, sizeof w, 0, 0);
      if (!nor_idle(100)) return 0;
    }
  }
}
#endif

/* Is there a complete, correct copy? */
static int copy_ok(const struct slot *s, struct head *h) {
  uint32_t magic, crc = 0;
  nor_read(s->base, &magic, 4);
  nor_read(s->base + 4, h, sizeof *h);
  if (magic != MAGIC || h->size < HOLD * SECTOR || h->size % 4 || h->size > APP_MAX || h->packed > s->size - SECTOR) return 0;
  for (uint32_t o = 0; o < h->packed; o += SECTOR) {
    const uint32_t n = h->packed - o < SECTOR ? h->packed - o : SECTOR;
    nor_read(s->base + SECTOR + o, buf, n);
    crc = crc32(crc, buf, n);
  }
  return crc == h->packed_crc;
}

#ifdef PAYLOAD
/* payload: struct head, then the packed firmware */
static int store(int which, const uint8_t *payload) {
  const struct slot *s = &SLOTS[which];
  const struct head *p = (const struct head *)payload;
  struct head h;
  if (!nor_wake()) return SW_NO_CHIP;
  if (p->packed > s->size - SECTOR || crc32(0, p + 1, p->packed) != p->packed_crc) return SW_PAYLOAD;
  if (copy_ok(s, &h) && same(&h, p, sizeof h)) return SW_OK;
  if (!nor_erase(s->base)) return SW_VERIFY;      /* from here on there is no copy, until the header is back */
  for (uint32_t o = 0; o < p->packed; o += SECTOR) {
    for (uint32_t i = 0; i < SECTOR; i++) ((uint8_t *)buf)[i] = o + i < p->packed ? ((const uint8_t *)(p + 1))[o + i] : 0xFF;
    if (!nor_sector(s->base + SECTOR + o, (uint8_t *)buf)) return SW_VERIFY;
    progress(o, 2 * p->packed);
  }
  for (uint32_t i = 0; i < SECTOR / 4; i++) buf[i] = 0xFFFFFFFF;
  buf[0] = MAGIC; buf[1] = p->size; buf[2] = p->crc; buf[3] = p->packed; buf[4] = p->packed_crc;
  return nor_sector(s->base, (uint8_t *)buf) && copy_ok(s, &h) ? SW_OK : SW_VERIFY;
}
#endif

/* ---- internal flash ---- */
static int page_program(uint32_t addr, const uint8_t *mem, const uint32_t *data) {
  for (int tries = 0;; tries++) {
    if (same(mem, data, SECTOR)) return 1;
    if (tries == 3) return 0;
    page_erase(addr);
    for (uint32_t i = 0; i < SECTOR / 4; i++) if (data[i] != 0xFFFFFFFF) word_write(addr + 4 * i, data[i]);
    tick_ms();
  }
}

/* ---- inflate (RFC 1951) from the slot into internal flash, page by page ---- */
static struct {
  uint32_t in, left, bits, nbits, out, size, crc;
  int bad;
  uint8_t ahead[PROG];
  uint8_t win[32768] __attribute__((aligned(4)));
} z;
static uint32_t hold[HOLD][SECTOR / 4];
struct huff { uint16_t count[16], sym[288]; };

static uint32_t z_bits(uint32_t n) {
  while (z.nbits < n) {
    if (!z.left--) { z.left = 0; z.bad = 1; return 0; }
    if (z.in % PROG == 0) nor_read(z.in, z.ahead, PROG);
    z.bits |= (uint32_t)z.ahead[z.in++ % PROG] << z.nbits; z.nbits += 8;
  }
  const uint32_t v = z.bits & ((1u << n) - 1);
  z.bits >>= n; z.nbits -= n;
  return v;
}
static void z_flush(void) {                       /* the page that ends at z.out */
  const uint32_t n = (z.out - 1) % SECTOR + 1, from = z.out - n, page = from / SECTOR;
  const uint8_t *p = z.win + from % sizeof z.win;
  uint32_t *to = page < HOLD ? hold[page] : buf;
  z.crc = crc32(z.crc, p, n);
  for (uint32_t i = 0; i < SECTOR; i++) ((uint8_t *)to)[i] = i < n ? p[i] : 0xFF;
  if (page >= HOLD && !page_program(APP_START + from, APP_MEM + from, buf)) z.bad = 1;
  progress(z.size + z.out, 2 * z.size);
}
static void z_put(uint8_t b) {
  if (z.bad || z.out >= z.size) { z.bad = 1; return; }
  z.win[z.out++ % sizeof z.win] = b;
  if (z.out % SECTOR == 0) z_flush();
}
static void z_table(struct huff *h, const uint8_t *len, int n) {
  uint16_t at[16];
  for (int i = 0; i < 16; i++) h->count[i] = 0;
  for (int i = 0; i < n; i++) h->count[len[i]]++;
  at[1] = 0;
  for (int i = 1; i < 15; i++) at[i + 1] = at[i] + h->count[i];
  for (int i = 0; i < n; i++) if (len[i]) h->sym[at[len[i]]++] = i;
}
static int z_sym(const struct huff *h) {
  int code = 0, first = 0, at = 0;
  for (int n = 1; n < 16 && !z.bad; n++) {
    code |= z_bits(1);
    const int c = h->count[n];
    if (code - c < first) return h->sym[at + code - first];
    at += c; first = (first + c) << 1; code <<= 1;
  }
  z.bad = 1;
  return 256;
}
static void z_block(const struct huff *l, const struct huff *d) {
  static const uint16_t LB[] = {3,4,5,6,7,8,9,10,11,13,15,17,19,23,27,31,35,43,51,59,67,83,99,115,131,163,195,227,258};
  static const uint8_t LX[] = {0,0,0,0,0,0,0,0,1,1,1,1,2,2,2,2,3,3,3,3,4,4,4,4,5,5,5,5,0};
  static const uint16_t DB[] = {1,2,3,4,5,7,9,13,17,25,33,49,65,97,129,193,257,385,513,769,1025,1537,2049,3073,4097,6145,8193,12289,16385,24577};
  while (!z.bad) {
    int s = z_sym(l);
    if (s < 256) { z_put(s); continue; }
    if (s == 256) return;
    s -= 257;
    if (s > 28) break;
    uint32_t n = LB[s] + z_bits(LX[s]);
    s = z_sym(d);
    if (s > 29) break;
    const uint32_t back_by = DB[s] + z_bits(s < 4 ? 0 : (s >> 1) - 1);
    if (back_by > z.out) break;
    while (n-- && !z.bad) z_put(z.win[(z.out - back_by) % sizeof z.win]);
  }
  z.bad = 1;
}
static void z_all(void) {
  static struct huff l, d;
  static uint8_t len[320];
  for (uint32_t last = 0; !last && !z.bad;) {
    last = z_bits(1);
    const uint32_t type = z_bits(2);
    if (type == 0) {
      z.bits = z.nbits = 0;                       /* at most the rest of a byte: z_bits reads no further */
      uint32_t n = z_bits(16);
      if ((n ^ z_bits(16)) != 0xFFFF) z.bad = 1;
      while (n-- && !z.bad) z_put(z_bits(8));
    } else if (type == 1) {
      for (int i = 0; i < 288; i++) len[i] = i < 144 ? 8 : i < 256 ? 9 : i < 280 ? 7 : 8;
      z_table(&l, len, 288);
      for (int i = 0; i < 30; i++) len[i] = 5;
      z_table(&d, len, 30);
      z_block(&l, &d);
    } else if (type == 2) {
      static const uint8_t ORDER[] = {16,17,18,0,8,7,9,6,10,5,11,4,12,3,13,2,14,1,15};
      const int nl = z_bits(5) + 257, nd = z_bits(5) + 1, nc = z_bits(4) + 4;
      for (int i = 0; i < 19; i++) len[ORDER[i]] = i < nc ? z_bits(3) : 0;
      z_table(&l, len, 19);
      for (int i = 0; i < nl + nd && !z.bad;) {
        const int s = z_sym(&l);
        if (s < 16) { len[i++] = s; continue; }
        if (s > 18 || (s == 16 && !i)) { z.bad = 1; break; }
        const uint8_t v = s == 16 ? len[i - 1] : 0;
        int n = s == 16 ? 3 + z_bits(2) : s == 17 ? 3 + z_bits(3) : 11 + z_bits(7);
        if (i + n > nl + nd) { z.bad = 1; break; }
        while (n--) len[i++] = v;
      }
      if (nl > 286 || nd > 30) z.bad = 1;
      if (z.bad) return;
      static uint8_t dist[32];
      for (int i = 0; i < nd; i++) dist[i] = len[nl + i];
      z_table(&l, len, nl);
      z_table(&d, dist, nd);
      z_block(&l, &d);
    } else z.bad = 1;
  }
}

/* Words of nrf_dfu_settings_t (SDK 15): 0 CRC of bytes 4..0x5b, 6 size, 7 CRC and 8 state of the application */
#define SET_BYTES 0x58u
static int install(int which, uint32_t own_size_max) {
  const struct slot *s = &SLOTS[which];
  const uint32_t *set = (const uint32_t *)SETTINGS_MEM;
  struct head h;
  if (!nor_wake()) return SW_NO_CHIP;
  /* The record must be exactly what we think it is: it has to describe this very program. */
  if (set[0] != crc32(0, set + 1, SET_BYTES) || set[8] != 1 || set[6] == 0 || set[6] > own_size_max + 4 ||
      set[7] != crc32(0, APP_MEM, set[6])) return SW_BOOTLOADER;
  if (write_protected(APP_START, APP_START + APP_MAX) || write_protected(SETTINGS, SETTINGS + SECTOR)) return SW_PROTECTED;
  if (!copy_ok(s, &h)) return SW_NO_COPY;

  z.in = s->base + SECTOR; z.left = h.packed; z.size = h.size;
  z.bits = z.nbits = z.out = z.crc = z.bad = 0;
  z_all();
  if (!z.bad && z.out % SECTOR) z_flush();
  if (z.bad || z.out != h.size || z.crc != h.crc) return SW_VERIFY;
  for (uint32_t p = HOLD; p--;) if (!page_program(APP_START + p * SECTOR, APP_MEM + p * SECTOR, hold[p])) return SW_VERIFY;
  if (crc32(0, APP_MEM, h.size) != h.crc) return SW_VERIFY;
  for (uint32_t k = 0; k < SECTOR / 4; k++) buf[k] = set[k];
  buf[6] = h.size; buf[7] = h.crc;
  buf[0] = crc32(0, buf + 1, SET_BYTES);
  return page_program(SETTINGS, SETTINGS_MEM, buf) ? SW_OK : SW_VERIFY;
}
