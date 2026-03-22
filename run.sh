# cd /home/wzy/project/chisel-superscalar && \
# ./build/emu -i workload/test_branch_comprehensive.bin --diff "$REF_SO" --dump-wave-full && \
# gtkwave "$(ls -t build/*.fst | head -1)" wave.gtkw
cd /home/wzy/project/chisel-superscalar && \
./build/emu -i workload/cpu-tests/build/add-riscv32-nemu.bin --diff "$REF_SO" --dump-wave-full --wave-path build/latest.fst && \
gtkwave build/latest.fst wave.gtkw