# Current superscalar on U280 / FireSim

本目录适配仓库根目录当前使用的 superscalar RTL。Chipyard 内原有导出较旧，不能用它的编译结果代表当前 NEMU/Difftest 版本。

## 实测状态（2026-11-23）

| 阶段 | 结果 |
| --- | --- |
| 当前源码独立编译、SoC 展开 | 通过 |
| Golden Gate / U280 RTL 生成 | 通过 |
| FireSim 主机驱动、Verilator metasim 编译 | 通过 |
| UART + HTIF 冒烟测试 | 通过：169090 cycles，进程返回 0 |
| Vivado 综合、布局布线、bitstream | 通过：.bit 43 MiB、.mcs 118 MiB，U280、60 MHz |
| 实际 U280 下载和运行 | 未执行，受部署权限限制 |

通过日志保存在 build/u280-current-generator/logs/smoke-pass-169090.log。其中包含完整 UART 字符串与 *** PASSED ***。UART MMIO 地址曾因 Config 顺序被覆盖；现已修正并加入生成 DTS 校验。

Vivado 最终报告在 fpga/vivado_proj/reports/final_timing_summary.rpt：WNS 0.001 ns、WHS 0.010 ns，0 个 failing endpoints，报告称所有用户时序约束均满足。时序余量很小；实现 DRC 为 0 errors、49 warnings。主 bitstream、MCS 和完整 Vivado 日志均在 build 目录。run-bitstream.log 记录了外层 runner 的收尾语法错误：构建进行时脚本文件被并行编辑；Vivado 与 cfgmem 子流程均已成功完成。当前 bash -n tools/u280/run.sh 已通过。

## 部署到服务器 U280

先确认服务器维护窗口，因为 FireSim 的 U280 infrasetup 会卸载并重新加载全局 XDMA 驱动。虽只给 slot 0 分配一块卡，驱动重载仍会短暂影响另一块卡。构建出的 bitstream 不会自动下载到 FPGA。

已核对本机 FireSim DB 与 lspci 顺序：slot 0 固定为 0000:21:00.0，UID Xilinx/21770433G02LA。部署包生成独立 HWDB/runtime/FPGA DB、主机 driver bundle 和 smoke ELF，不修改旧 Rocket 配置：

    bash tools/u280/deploy.sh package

这会生成独立部署配置和包在 build/u280-current-generator/deploy/，并在 FireSim 的 workloads 目录放两个指向 build/ 的链接。选卡 DB 只包含 21:00.0；脚本会核对本机 PCI 枚举顺序，防止 manager 的 flash slot 和运行 slot 指向不同卡。

在获准使用窗口、并且当前账号可以交互式使用 sudo 后，执行：

    bash tools/u280/deploy.sh infrasetup
    bash tools/u280/deploy.sh runworkload

部署脚本必须由普通用户 wzy 运行，不要用 sudo bash；它会把 ~/.ssh/firesim.pem 加到当前 SSH agent，这是本机 key 的实际位置，FireSim 自带的 ssh-setup 默认查找 ~/firesim.pem。

FireSim 的 manager 通过 Fabric/SSH 并行调用 sudo helper，不能可靠地把密码提示交互传回终端。deploy.sh 先实际运行远程 sudo -n /usr/bin/true，再逐项检查 U280 helper 的授权；预检不通过就立即停止。管理员需按服务器策略只授权所需的 FireSim helper，不能配置 NOPASSWD: ALL。涉及的 helper 是 firesim-remove-xdma-module、firesim-load-xdma-module、firesim-chmod-xdma-perm、firesim-change-pcie-perms，以及 firesim-fpga-util.py（命令行固定到 21:00.0）。前三项会卸载/加载全局 XDMA 或修改所有 /dev/xdma* 权限，因此即使 sudoers 只列出这些命令，也必须先协调整机维护窗口。

infrasetup 会把 firesim.bit 通过 U280 FireSim 管理脚本下载到 slot 0 并设置该卡的 PCI 权限，然后加载主机 driver。它不是写入板卡 flash 的 .mcs 流程；FireSim runtime 使用 .bit 配置 FPGA。脚本已把 Java 临时目录和所有部署包放在当前仓库 build/ 内。

运行后检查 FireSim deploy/results-workload/ 下的 uartlog，应包含 SUPERSCALAR U280 UART PASS。若退出状态非零，先检查 generators/chipyard/sims/firesim/deploy/logs/ 中对应任务日志。服务器已有 root hw_server 监听 3122；不要为这次部署停止或重启它，若 Vivado/JTAG 连接冲突，应由服务器管理员安排维护窗口。

## 构建

从仓库根目录执行，所有新增快照、构建日志、临时文件均放在当前仓库的 build 目录：

    bash tools/u280/run.sh prepare
    bash tools/u280/run.sh rtl
    bash tools/u280/run.sh smoke
    bash tools/u280/run.sh bitstream

- prepare：生成 build/u280-current-generator/src/main/scala 源码快照和 source-manifest.json。只在快照中适配 Difftest imports/兼容 Bundle。
- rtl：编译独立 firechip.jar、展开 SoC、运行 Golden Gate。
- smoke：构建 FireSim Verilator metasim，执行 smoke.elf；同时要求 HTIF 成功退出和 UART 输出包含 SUPERSCALAR U280 UART PASS。失败时检查 smoke-run/console.log。
- bitstream：构建对应主机驱动并运行 Vivado 2021.1，目标 U280、60 MHz、TIMING 策略。此操作只构建，不下载、不重载驱动。
- driver、verilator、replace-rtl 可单独运行对应阶段。

每次构建先校验根目录源码哈希。源码发生变化时，先重新 prepare。不要同时运行会重新生成同一快照/RTL 的多个动作。

日志：build/u280-current-generator/logs/。Vivado 工程：build/u280-current-generator/fpga/vivado_proj/。

run.sh 显式修正旧环境脚本中的 CY_DIR/FS_DIR，并使用 Java 17、12 GiB 堆。构建沿用本仓库已安装的 Chipyard/FireSim 工具链；主项目的 NEMU/Mill 流程不变。

## UART 与 HTIF

目标程序访问 SoC 的 UART MMIO 寄存器，地址为 0x10000000。配置必须优先于 WithFireSimConfigTweaks；runner 会核对生成的 DTS 中只有一个 UART，且地址正确。

UART RTL 的 TX/RX 连接 FireSim UART bridge，经主机与 FPGA 的 FireSim 传输通路送到终端；UART0 主机驱动使用 stdin/stdout。无需物理串口线。UART 字符没有使用 HTIF console syscall。

TSI/FESVR 是独立的程序装载、启动及 HTIF 通路。smoke.S 写 UART 寄存器输出，等发送完成后向 tohost 写入 1，再用 fence 排空 store buffer，发布完成状态。不能直接把 NEMU 专用 trap 指令作为这里的结束协议。

## 运行边界

服务器的两块卡目前使用 XDMA shell。普通用户不能访问 root:root 0600 的 /dev/xdma3_* 和 /dev/xdma4_*，sudo 非交互检查也未通过。此前 FireSim infrasetup 停在 sudo firesim-remove-xdma-module，未完成下载或硬件运行。

FireSim 部署会卸载全局 XDMA 模块，即使只选择一块卡也会影响其他卡。真正部署前需由具有相应权限的人在共享机器协调可用窗口。不要将 metasim 成功或生成 bitstream 描述为已经在板上运行成功。

当前 Tile 的 Chipyard trace 输出仍被绑零，CSR time 的 clint_mtime 源也需要另行确认；本流程首先验证裸机 UART/HTIF，不代表 Linux 已验证。
