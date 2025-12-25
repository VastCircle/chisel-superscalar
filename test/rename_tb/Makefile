# Makefile for Rename Module SystemVerilog Tests
# Author: Claude Code
# Date: 2025-12-06

# Tools
IVERILOG = iverilog
VVP = vvp
GTKWAVE = gtkwave
VERILATOR = verilator

# Test configuration
TEST_NAME = rename_tb
SRC_DIR = .
CASES_DIR = test_cases
LOGS_DIR = logs
COV_DIR = coverage

# Verilog source files
TB_FILES = \
	$(SRC_DIR)/rename_package.sv \
	$(SRC_DIR)/rename_tb.sv \
	$(SRC_DIR)/rename_driver_monitor.sv

# Generated DUT files (will be populated after Verilog generation)
DUT_FILES = \
	../../generated/rename/Rename.v \
	../../generated/rename/submodules/RenameMapTable.v \
	../../generated/rename/submodules/FreeList.v \
	../../generated/rename/submodules/BusyTable.v

# Test case files
TEST_CASES = \
	$(CASES_DIR)/advanced_tests.sv

# Include directories
INC_DIRS = -I../../generated/rename -I../../generated/rename/submodules

# Compilation flags
IVERILOG_FLAGS = -g2012 -Wall $(INC_DIRS)
VERILATOR_FLAGS = --sc --trace

# Output files
SIM_EXEC = $(TEST_NAME).out
WAVE_FILE = $(LOGS_DIR)/$(TEST_NAME).vcd
COV_FILE = $(COV_DIR)/$(TEST_NAME).info

# Default target
.PHONY: all
all: help

# Help message
.PHONY: help
help:
	@echo "Rename Module SystemVerilog Test Makefile"
	@echo ""
	@echo "Usage:"
	@echo "  make gen-verilog    Generate Verilog from Chisel (required first step)"
	@echo "  make compile        Compile testbench with Icarus Verilog"
	@echo "  make run            Run simulation"
	@echo "  make waves          Compile and generate waveforms"
	@echo "  make coverage       Run with coverage"
	@echo "  make verilate       Compile with Verilator"
	@echo "  make clean          Clean generated files"
	@echo "  make distclean      Clean everything including Verilog"

# Generate Verilog from Chisel
.PHONY: gen-verilog
gen-verilog:
	@echo "Generating Verilog from Chisel..."
	mill superscalar.runMain superscalar.backend.rename.GenerateRenameVerilog
	@echo "Verilog generation complete"

# Compile with Icarus Verilog
.PHONY: compile
compile: check-verilog
	@echo "Compiling testbench with Icarus Verilog..."
	@if [ ! -d "$(LOGS_DIR)" ]; then mkdir -p $(LOGS_DIR); fi
	@if [ ! -d "$(COV_DIR)" ]; then mkdir -p $(COV_DIR); fi
	$(IVERILOG) $(IVERILOG_FLAGS) -o $(SIM_EXEC) $(TB_FILES) $(DUT_FILES) $(TEST_CASES)
	@echo "Compilation complete"

# Run simulation
.PHONY: run
run: compile
	@echo "Running simulation..."
	$(VVP) $(SIM_EXEC) -l $(LOGS_DIR)/simulation.log
	@echo "Simulation complete. Log: $(LOGS_DIR)/simulation.log"

# Generate waveforms and open GTKWave
.PHONY: waves
waves: compile
	@echo "Running simulation with waveform dump..."
	$(VVP) $(SIM_EXEC) +dumpfile=$(WAVE_FILE) +dumpvars=1
	@echo "Waveform generated: $(WAVE_FILE)"
	@if command -v $(GTKWAVE) > /dev/null 2>&1; then \
		$(GTKWAVE) $(WAVE_FILE) &; \
	else \
		echo "GTKWave not found. Install with: sudo apt-get install gtkwave"; \
	fi

# Run with coverage
.PHONY: coverage
coverage: compile
	@echo "Running simulation with coverage..."
	$(IVERILOG) $(IVERILOG_FLAGS) -s coverage -o $(SIM_EXEC)_cov $(TB_FILES) $(DUT_FILES)
	$(VVP) $(SIM_EXEC)_cov -l $(LOGS_DIR)/coverage.log
	@echo "Coverage complete. Log: $(LOGS_DIR)/coverage.log"

# Compile with Verilator (alternative)
.PHONY: verilate
verilate: check-verilog
	@echo "Compiling with Verilator..."
	$(VERILATOR) $(VERILATOR_FLAGS) -Wall --Mdir obj_v \
		--cc $(SRC_DIR)/rename_tb.sv $(DUT_FILES) \
		--exe $(SRC_DIR)/rename_tb_main.cpp
	@echo "Verilator compilation complete"

# Check if Verilog files exist
.PHONY: check-verilog
check-verilog:
	@if [ ! -f "../../generated/rename/Rename.v" ]; then \
		echo "Error: Verilog files not found. Run 'make gen-verilog' first."; \
		exit 1; \
	fi

# Clean simulation files
.PHONY: clean
clean:
	@echo "Cleaning simulation files..."
	rm -f $(SIM_EXEC) $(SIM_EXEC)_cov $(WAVE_FILE) $(LOGS_DIR)/*.log
	rm -rf obj_v
	@echo "Simulation files cleaned"

# Clean everything including generated Verilog
.PHONY: distclean
distclean: clean
	@echo "Cleaning all generated files..."
	rm -rf ../../generated/rename
	@echo "All files cleaned"

# Quick test (generate + compile + run)
.PHONY: test
test: gen-verilog compile run
	@echo "Test complete"

# Show what tests would be run
.PHONY: dry-run
dry-run:
	@echo "Dry run - would execute:"
	@echo "  Source files: $(TB_FILES)"
	@echo "  DUT files: $(DUT_FILES)"
	@echo "  Test cases: $(TEST_CASES)"
	@echo "  Executable: $(SIM_EXEC)"
	@echo "  Waveform: $(WAVE_FILE)"

# Show file status
.PHONY: status
status:
	@echo "File Status:"
	@echo "==========="
	@for file in $(TB_FILES); do \
		if [ -f $$file ]; then \
			echo "✓ $$file"; \
		else \
			echo "✗ $$file (missing)"; \
		fi; \
	done
	@echo ""
	@echo "Generated Files:"
	@for file in $(DUT_FILES); do \
		if [ -f $$file ]; then \
			echo "✓ $$file"; \
		else \
			echo "✗ $$file (missing - run gen-verilog)"; \
		fi; \
	done

# Verilator simulation helper
$(SRC_DIR)/rename_tb_main.cpp:
	@echo "#include \"Vrename_tb.h\"" > $(SRC_DIR)/rename_tb_main.cpp
	@echo "#include \"verilated.h\"" >> $(SRC_DIR)/rename_tb_main.cpp
	@echo "#include <iostream>" >> $(SRC_DIR)/rename_tb_main.cpp
	@echo "int main(int argc, char** argv) {" >> $(SRC_DIR)/rename_tb_main.cpp
	@echo "    Verilated::commandArgs(argc, argv);" >> $(SRC_DIR)/rename_tb_main.cpp
	@echo "    Vrename_tb* tb = new Vrename_tb;" >> $(SRC_DIR)/rename_tb_main.cpp
	@echo "    tb->eval();" >> $(SRC_DIR)/rename_tb_main.cpp
	@echo "    delete tb;" >> $(SRC_DIR)/rename_tb_main.cpp
	@echo "    return 0;" >> $(SRC_DIR)/rename_tb_main.cpp
	@echo "}" >> $(SRC_DIR)/rename_tb_main.cpp

# Continuous integration target
.PHONY: ci
ci: test
	@echo "CI tests passed"

# Debug target - show variables
.PHONY: debug
debug:
	@echo "Variables:"
	@echo "  IVERILOG = $(IVERILOG)"
	@echo "  VVP = $(VVP)"
	@echo "  TEST_NAME = $(TEST_NAME)"
	@echo "  SRC_DIR = $(SRC_DIR)"
	@echo "  LOGS_DIR = $(LOGS_DIR)"
	@echo "  TB_FILES = $(TB_FILES)"
	@echo "  DUT_FILES = $(DUT_FILES)"
