u280_makefrag_dir := $(abspath $(dir $(lastword $(MAKEFILE_LIST))))
u280_root := $(abspath $(u280_makefrag_dir)/../../..)
u280_firechip_makefrag := $(u280_root)/generators/chipyard/generators/firechip/chip/src/main/makefrag/firesim
include $(u280_firechip_makefrag)/config.mk
