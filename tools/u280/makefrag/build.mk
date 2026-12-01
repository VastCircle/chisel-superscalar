# run.sh has already assembled and elaborated the current-source target.
# Use its explicit FIRRTL/annotation paths, avoiding FireSim's old export hook.
TARGET_COPY_TO_MIDAS_SCALA_DIRS := $(addprefix $(chipyard_dir)/generators/firechip/,bridgeinterfaces goldengateimplementations)
EXTRA_VERILATOR_FLAGS = --assert
