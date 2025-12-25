# Makefile for compiling RISC-V test programs

# Toolchain
RISCV_PREFIX ?= riscv64-unknown-elf-
AS = $(RISCV_PREFIX)as
LD = $(RISCV_PREFIX)ld
OBJCOPY = $(RISCV_PREFIX)objcopy
OBJDUMP = $(RISCV_PREFIX)objdump

# Flags
ASFLAGS = -march=rv64i -mabi=lp64
LDFLAGS = -Ttext=0x80000000

# Test programs
TESTS = test_basic_ops test_branches test_jumps

# Targets
BINS = $(TESTS:=.bin)
ELFS = $(TESTS:=.elf)
DUMPS = $(TESTS:=.dump)

.PHONY: all clean

all: $(BINS) $(DUMPS)

%.o: %.s
	$(AS) $(ASFLAGS) -o $@ $<

%.elf: %.o
	$(LD) $(LDFLAGS) -o $@ $<

%.bin: %.elf
	$(OBJCOPY) -O binary $< $@

%.dump: %.elf
	$(OBJDUMP) -d $< > $@

clean:
	rm -f *.o *.elf *.bin *.dump

.PRECIOUS: %.o %.elf
