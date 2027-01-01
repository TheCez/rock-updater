/* Kospet Rock switcher: a small application that the phone sends to DfuTarg. It installs PebbleOS (SLOT 0) or
 * Espruino (SLOT 1) from the copy in the external flash, and starts it: switch.h. With PAYLOAD it carries that
 * firmware, packed, and stores the copy first; that is how an update is sent.
 * Without PAYLOAD it is part of the phone app (app/src/main/assets).
 * Runs from RAM, because it replaces itself. Never writes the SoftDevice, the bootloader's code or UICR.
 * Screen: white bar = progress. Anything wrong: red, N buzzes (N = the code in switch.h), back to DfuTarg;
 * the app then sends the firmware the usual way.
 * Board code from ../kospet_rock_pebble_os/asset_installer (proven on hardware). */
#include <stdint.h>

#define REG(a) (*(volatile uint32_t *)(a))
/* Cortex-M4 */
#define SCB_VTOR   REG(0xE000ED08)
#define SCB_AIRCR  REG(0xE000ED0C)
/* nRF52840 */
#define POWER 0x40000000
#define RADIO 0x40001000
#define SPIM0 0x40003000
#define WDT   0x40010000
#define P0    0x50000000
#define P1    0x50000300
#define GPREGRET REG(POWER + 0x51C)

/* Pins (Rock): LCD SCK P1.13, MOSI P1.12, DC P1.15, CS P0.03, RST P0.02, backlight P0.12 (high = on);
 * motor P0.06 (active low: high = off); P0.07 high = sensor power / HR LED off; BTN1 P0.26 (high = pressed). */
#define PIN_SCK  (32 + 13)
#define PIN_MOSI (32 + 12)
#define PIN_DC   (32 + 15)
#define PIN_CS   3
#define PIN_RST  2
#define PIN_BL   12
#define PIN_MOT  6

static void pin_out(int p, int v) {
  uint32_t b = p < 32 ? P0 : P1; int n = p & 31;
  REG(b + (v ? 0x508 : 0x50C)) = 1u << n;
  REG(b + 0x700 + 4 * n) = 1; /* output, input buffer disconnected */
}
static void pin_set(int p, int v) { uint32_t b = p < 32 ? P0 : P1; REG(b + (v ? 0x508 : 0x50C)) = 1u << (p & 31); }

/* Watchdog: Espruino leaves its WDT running across the DFU reset; the bootloader feeds it, we must too. */
static void wdt_feed(void) {
  if (!(REG(WDT + 0x400) & 1)) return;
  uint32_t en = REG(WDT + 0x508);
  for (int i = 0; i < 8; i++) if (en & (1u << i)) REG(WDT + 0x600 + 4 * i) = 0x6E524635;
}
/* Time base: TIMER1 at 1 MHz. v1/v2 used the DWT cycle counter, which did not count on the watch (the first
   delay never ended: dark screen in v1, motor stuck on until the watchdog reset in v2, hardware 2026-11-16). */
#define TIMER1 0x40009000
static void timer_init(void) {
  REG(TIMER1 + 0x504) = 0; REG(TIMER1 + 0x508) = 3; REG(TIMER1 + 0x510) = 4; /* timer, 32-bit, 16 MHz / 2^4 */
  REG(TIMER1 + 0x000) = 1;
}
static uint32_t now_us(void) { REG(TIMER1 + 0x040) = 1; return REG(TIMER1 + 0x540); }
static void delay_ms(uint32_t ms) {
  uint32_t t = now_us();
  while (now_us() - t < ms * 1000) wdt_feed();
}

/* Haptic stage markers (v2): visible feedback independent of the LCD. Motor P0.06 active low, as Espruino. */
static void buzz(int n, int ms) {
  for (int i = 0; i < n; i++) { pin_set(PIN_MOT, 0); delay_ms(ms); pin_set(PIN_MOT, 1); delay_ms(250); }
}
static void enter_dfu(void) {
  REG(RADIO + 0x010) = 1;          /* TASKS_DISABLE */
  GPREGRET = 1;                    /* & BOOTLOADER_DFU_START(0xB1) != 0: SDK15 nrf_bootloader.c dfu_enter_check */
  SCB_AIRCR = 0x05FA0004;          /* SYSRESETREQ */
  for (;;) {}
}

/* ---- LCD (SPIM0, 8 MHz, as the reference init) ---- */
static uint8_t spibuf[480];
static void spi_tx(const uint8_t *d, int n) {
  while (n > 0) {
    int k = n > (int)sizeof(spibuf) ? (int)sizeof(spibuf) : n;
    for (int i = 0; i < k; i++) spibuf[i] = d[i];
    REG(SPIM0 + 0x544) = (uint32_t)spibuf; REG(SPIM0 + 0x548) = k; REG(SPIM0 + 0x538) = 0;
    REG(SPIM0 + 0x118) = 0; REG(SPIM0 + 0x010) = 1;
    while (!REG(SPIM0 + 0x118)) {}
    d += k; n -= k;
  }
}
static void lcd_cmd(uint8_t c, const uint8_t *d, int n) {
  pin_set(PIN_CS, 0); pin_set(PIN_DC, 0); spi_tx(&c, 1); pin_set(PIN_DC, 1); if (n) spi_tx(d, n); pin_set(PIN_CS, 1);
}
static const uint8_t INIT[] = { /* cmd, delay ms, len, data... ; C16 ST7789 table, RGB565, inverted */
  0x11,120,0, 0x36,0,1,0x00, 0x3a,0,1,0x05, 0xb2,0,5,0x0b,0x0b,0x33,0x00,0x33, 0xb7,0,1,0x11,
  0xbb,0,1,0x35, 0xc0,0,1,0x2c, 0xc2,0,1,0x01, 0xc3,0,1,0x08, 0xc4,0,1,0x20, 0xc6,0,1,0x1f,
  0xd0,0,2,0xa4,0xa1, 0xe0,0,14,0xf0,0x04,0x0a,0x0a,0x08,0x25,0x33,0x27,0x3d,0x38,0x14,0x14,0x25,0x2a,
  0xe1,0,14,0xf0,0x05,0x08,0x07,0x06,0x02,0x26,0x32,0x3d,0x3a,0x16,0x16,0x26,0x2c, 0x21,0,0, 0x13,0,0, 0x29,100,0,
  0,0,255};
static void lcd_init(void) {
  pin_out(PIN_CS, 1); pin_out(PIN_DC, 1); pin_out(PIN_SCK, 0); pin_out(PIN_MOSI, 0);
  REG(SPIM0 + 0x508) = PIN_SCK; REG(SPIM0 + 0x50C) = PIN_MOSI; REG(SPIM0 + 0x510) = 0xFFFFFFFF;
  REG(SPIM0 + 0x524) = 0x80000000; REG(SPIM0 + 0x554) = 0; REG(SPIM0 + 0x500) = 7;
  for (int pass = 0; pass < 2; pass++) { /* reference: the first cold-boot init can leave the panel blank */
    pin_out(PIN_RST, 0); delay_ms(10); pin_set(PIN_RST, 1); delay_ms(120);
    for (const uint8_t *c = INIT; c[2] != 255; c += 3 + c[2]) { lcd_cmd(c[0], c + 3, c[2]); if (c[1]) delay_ms(c[1]); }
  }
}
static void lcd_fill(int x0, int y0, int x1, int y1, uint16_t col) { /* inclusive, visible coords 240x280 */
  uint8_t w[4] = {0, (uint8_t)x0, 0, (uint8_t)x1};
  lcd_cmd(0x2A, w, 4);
  int r0 = y0 + 24, r1 = y1 + 24;
  uint8_t h[4] = {(uint8_t)(r0 >> 8), (uint8_t)r0, (uint8_t)(r1 >> 8), (uint8_t)r1};
  lcd_cmd(0x2B, h, 4);
  static uint8_t row[480];
  int n = (x1 - x0 + 1) * 2;
  for (int i = 0; i < n; i += 2) { row[i] = col >> 8; row[i + 1] = col & 0xFF; }
  uint8_t c = 0x2C;
  pin_set(PIN_CS, 0); pin_set(PIN_DC, 0); spi_tx(&c, 1); pin_set(PIN_DC, 1);
  for (int y = y0; y <= y1; y++) spi_tx(row, n);
  pin_set(PIN_CS, 1);
}
#define RED   0xF800
#define GREEN 0x07E0
#define BLUE  0x001F
#define WHITE 0xFFFF
#define GREY  0x4208


/* ---- external SPI NOR on SPIM1: CS P0.17, SCK P0.19, MOSI P0.20, MISO P0.21, WP P0.22, HOLD P0.23 */
#define SPIM1 0x40004000
#define F_CS 17
static uint8_t ftx[260], frx[260];            /* EasyDMA only reads RAM */
static void nor_xfer(const uint8_t *tx, int ntx, uint8_t *rx, int nrx) {
  for (int i = 0; i < ntx; i++) ftx[i] = tx[i];
  pin_set(F_CS, 0);
  REG(SPIM1 + 0x544) = (uint32_t)ftx; REG(SPIM1 + 0x548) = ntx;
  REG(SPIM1 + 0x534) = (uint32_t)frx; REG(SPIM1 + 0x538) = nrx ? ntx + nrx : 0;
  REG(SPIM1 + 0x118) = 0; REG(SPIM1 + 0x010) = 1;
  while (!REG(SPIM1 + 0x118)) {}
  pin_set(F_CS, 1);
  for (int i = 0; i < nrx; i++) rx[i] = frx[ntx + i];
}
static void fl_init(void) {
  pin_out(F_CS, 1); pin_out(19, 0); pin_out(20, 0); pin_out(22, 1); pin_out(23, 1);
  { int n = 21; REG(P0 + 0x700 + 4 * n) = 0; }               /* MISO input */
  REG(SPIM1 + 0x508) = 19; REG(SPIM1 + 0x50C) = 20; REG(SPIM1 + 0x510) = 21;
  REG(SPIM1 + 0x524) = 0x80000000; REG(SPIM1 + 0x554) = 0; REG(SPIM1 + 0x5C0) = 0xFF; REG(SPIM1 + 0x500) = 7;
}

static uint32_t tick_ms(void) {              /* from the 1 MHz timer, across its 71 min wrap */
  static uint32_t last, ms, rest;
  const uint32_t n = now_us();
  rest += n - last; last = n;
  ms += rest / 1000; rest %= 1000;
  wdt_feed();
  return ms;
}
static void progress(uint32_t done, uint32_t total) {
  lcd_fill(20, 180, 20 + (int)(done / 1024 * 199 / (total / 1024 + 1)), 190, WHITE);
}
#define NVMC 0x4001E000
#define APP_MEM ((const uint8_t *)0x26000)
#define SETTINGS_MEM ((const uint8_t *)0xFF000)
#include "switch.h"

static void nvmc(uint32_t mode) { REG(NVMC + 0x504) = mode; __asm__ volatile("dsb\nisb"); }
static void nvmc_wait(void) { while (!(REG(NVMC + 0x400) & 1)) {} }
static void page_erase(uint32_t addr) { nvmc(2); REG(NVMC + 0x508) = addr; nvmc_wait(); nvmc(0); wdt_feed(); }
static void word_write(uint32_t addr, uint32_t value) { nvmc(1); REG(addr) = value; nvmc_wait(); nvmc(0); }
static int write_protected(uint32_t from, uint32_t to) {       /* ACL, set by the bootloader */
  for (uint32_t r = NVMC + 0x800; r < NVMC + 0x880; r += 16)
    if ((REG(r + 8) & 2) && REG(r) < to && REG(r) + REG(r + 4) > from) return 1;
  return 0;
}

#ifdef PAYLOAD
extern const uint8_t payload[];
__asm__(".section .payload,\"a\"\n.global payload\n.balign 4\npayload:\n"
        ".incbin \"" PAYLOAD_FILE "\"\n.balign 4\n.text\n");
#endif
extern uint32_t _load, _start, _end, _sbss, _ebss, _estack, _image_size;

static void main(void) {
  SCB_VTOR = (uint32_t)&_start;
  REG(NVMC + 0x540) = 0;                          /* no instruction cache: flash changes below */
  timer_init();
  if (!(REG(WDT + 0x400) & 1)) { REG(WDT + 0x50C) = 1; REG(WDT + 0x504) = 15 * 32768; REG(WDT + 0x508) = 1; REG(WDT + 0x000) = 1; }
  wdt_feed();
  pin_out(PIN_MOT, 1);
  lcd_init();
  lcd_fill(0, 0, 239, 279, 0);
  lcd_fill(20, 180, 219, 190, GREY);
  lcd_fill(80, 80, 159, 159, BLUE);
  pin_out(PIN_BL, 1);
  fl_init();
  int r = SW_OK;
#ifdef PAYLOAD
  r = store(SLOT, payload);
#endif
  if (r == SW_OK) r = install(SLOT, (uint32_t)&_image_size);
  lcd_fill(80, 80, 159, 159, r == SW_OK ? GREEN : RED);
  if (r != SW_OK) { buzz(r, 150); enter_dfu(); }
  GPREGRET = 0;
  SCB_AIRCR = 0x05FA0004;
  for (;;) {}
}

/* In flash: copies everything else to RAM. No calls into flash after that. */
__attribute__((section(".boot"), used, noreturn)) void Reset_Handler(void) {
  const uint32_t *s = &_load;
  for (volatile uint32_t *d = &_start; d < &_end;) *d++ = *s++;
  for (volatile uint32_t *d = &_sbss; d < &_ebss;) *d++ = 0;
  void (*volatile go)(void) = main;
  go();
  for (;;) {}
}
static void Fault_Handler(void) { enter_dfu(); }

__attribute__((section(".boot_vector"), used)) static void *const boot_vector[16] = {&_estack, Reset_Handler};
__attribute__((section(".ram_vector"), used)) static void *const ram_vector[64] = {
  &_estack, Reset_Handler, [2 ... 63] = Fault_Handler,
};
