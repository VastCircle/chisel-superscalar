bootrom_img = bootrom.img

TOOLCHAIN_PREFIX ?= $(shell if command -v riscv64-unknown-elf-gcc >/dev/null 2>&1; then \
	printf '%s' riscv64-unknown-elf-; \
else \
	printf '%s' ../generators/chipyard/.conda-env/riscv-tools/bin/riscv64-unknown-elf-; \
fi)
GCC ?= $(TOOLCHAIN_PREFIX)gcc
OBJCOPY ?= $(TOOLCHAIN_PREFIX)objcopy

all: $(bootrom_img)

%.img: %.bin
	dd if=$< of=$@ bs=128 count=1

%.bin: %.elf
	$(OBJCOPY) -O binary $< $@

%.elf: %.S linker.ld
	$(GCC) -Tlinker.ld $< -nostdlib -static -Wl,--no-gc-sections -o $@

clean:
	rm -f *.elf *.bin *.img
