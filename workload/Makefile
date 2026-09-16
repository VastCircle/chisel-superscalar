# Makefile for compiling test assembly programs

# RISC-V toolchain
CROSS_COMPILE ?= riscv64-unknown-elf-
AS = $(CROSS_COMPILE)as
LD = $(CROSS_COMPILE)ld
OBJCOPY = $(CROSS_COMPILE)objcopy
OBJDUMP = $(CROSS_COMPILE)objdump

# Flags
ASFLAGS = -march=rv64i -mabi=lp64
LDFLAGS = -T test.ld

# All test targets
TEST_NAMES = test_add_simple test_add_only test_alu_complex test_alu_parallel test_alu_rename test_load_only test_store_only test_store_load test_store_load_nojump test_store_intensive test_branch_comprehensive test_branch_perf test_branch_with_load test_raw_violation test_raw_aligned test_dcache_writeback timer_interrupt

# Binary targets
BIN_TARGETS = $(addsuffix .bin, $(TEST_NAMES))
# Dump targets
DUMP_TARGETS = $(addsuffix .dump, $(TEST_NAMES))

# Default target - generate both bin and dump files
all: $(BIN_TARGETS) $(DUMP_TARGETS)

# Pattern rules
%.o: %.S
	@echo "Assembling $<..."
	$(AS) $(ASFLAGS) -o $@ $<

%.elf: %.o
	@echo "Linking $<..."
	$(LD) $(LDFLAGS) -o $@ $<

%.bin: %.elf
	@echo "Generating binary $@..."
	$(OBJCOPY) -O binary $< $@
	@echo "Generating disassembly $(basename $@).dump..."
	$(OBJDUMP) -d $< > $(basename $@).dump

%.hex: %.bin
	@echo "Generating hex dump $@..."
	hexdump -v -e '1/4 "%08x\n"' $< > $@

%.dump: %.elf
	@echo "Generating disassembly $@..."
	$(OBJDUMP) -d $< > $@

# Individual test targets (generate all formats)
test_add_simple: test_add_simple.bin test_add_simple.hex test_add_simple.dump
test_add_only: test_add_only.bin test_add_only.hex test_add_only.dump
test_alu_complex: test_alu_complex.bin test_alu_complex.hex test_alu_complex.dump
test_alu_parallel: test_alu_parallel.bin test_alu_parallel.hex test_alu_parallel.dump
test_alu_rename: test_alu_rename.bin test_alu_rename.hex test_alu_rename.dump
test_load_only: test_load_only.bin test_load_only.hex test_load_only.dump
test_store_only: test_store_only.bin test_store_only.hex test_store_only.dump
test_store_load: test_store_load.bin test_store_load.hex test_store_load.dump
test_store_load_nojump: test_store_load_nojump.bin test_store_load_nojump.hex test_store_load_nojump.dump
test_store_intensive: test_store_intensive.bin test_store_intensive.hex test_store_intensive.dump
test_branch_comprehensive: test_branch_comprehensive.bin test_branch_comprehensive.hex test_branch_comprehensive.dump
test_branch_perf: test_branch_perf.bin test_branch_perf.hex test_branch_perf.dump
test_raw_violation: test_raw_violation.bin test_raw_violation.hex test_raw_violation.dump
test_raw_aligned: test_raw_aligned.bin test_raw_aligned.hex test_raw_aligned.dump
test_dcache_writeback: test_dcache_writeback.bin test_dcache_writeback.hex test_dcache_writeback.dump
timer_interrupt: timer_interrupt.bin timer_interrupt.hex timer_interrupt.dump

# Clean all generated files
clean:
	@echo "Cleaning generated files..."
	rm -f *.o *.elf *.bin *.hex *.dump

# Help target
help:
	@echo "Available targets:"
	@echo "  all              - Build all test binaries"
	@echo "  test_<name>      - Build specific test (bin, hex, dump)"
	@echo "  clean            - Remove all generated files"
	@echo ""
	@echo "Available tests:"
	@for test in $(TEST_NAMES); do echo "  - $$test"; done

.PHONY: all clean help $(TEST_NAMES)
