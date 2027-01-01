/* App window under the installed bootloader, up to the three pages Espruino keeps its pairings in.
   Code and constants run from RAM. The first 8 bytes of RAM stay free for the MBR. */
MEMORY {
  FLASH (rx)  : ORIGIN = 0x00026000, LENGTH = 0xCF000
  RAM   (rwx) : ORIGIN = 0x20000200, LENGTH = 0x3FE00
}
_estack = ORIGIN(RAM) + LENGTH(RAM);
SECTIONS {
  .boot : { KEEP(*(.boot_vector)) *(.boot) . = ALIGN(4); } > FLASH
  .run : { _start = .; KEEP(*(.ram_vector)) *(.text*) *(.rodata*) *(.data*) . = ALIGN(4); _end = .; } > RAM AT > FLASH
  _load = LOADADDR(.run);
  .payload : { *(.payload) . = ALIGN(4); } > FLASH
  .bss (NOLOAD) : { _sbss = .; *(.bss*) *(COMMON) . = ALIGN(4); _ebss = .; } > RAM
  _image_size = SIZEOF(.boot) + SIZEOF(.run) + SIZEOF(.payload) + 64;
  /DISCARD/ : { *(.ARM.exidx*) }
}
