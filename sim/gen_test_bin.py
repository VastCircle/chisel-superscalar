#!/usr/bin/env python3
"""
生成 RISC-V 测试 bin 文件

用法:
    python3 gen_test_bin.py -o test.bin
    python3 gen_test_bin.py -o test.bin --example loop
"""

import struct
import argparse

# 预定义的测试程序
EXAMPLES = {
    'simple': {
        'desc': '简单算术指令',
        'insts': [
            0x00a00093,  # addi x1, x0, 10
            0x01400113,  # addi x2, x0, 20
            0x002081b3,  # add  x3, x1, x2
            0x40118233,  # sub  x4, x3, x1
        ]
    },
    'branch': {
        'desc': '分支测试',
        'insts': [
            0x00a00093,  # addi x1, x0, 10
            0x01400113,  # addi x2, x0, 20
            0x00208463,  # beq  x1, x2, 8    (not taken)
            0x00100293,  # addi x5, x0, 1
            0x00200313,  # addi x6, x0, 2
            0x00000013,  # nop
        ]
    },
    'loop': {
        'desc': '循环测试',
        'insts': [
            0x00000093,  # addi x1, x0, 0     # counter = 0
            0x00a00113,  # addi x2, x0, 10    # limit = 10
            0x00108093,  # addi x1, x1, 1     # counter++
            0xfe209ee3,  # bne  x1, x2, -4    # if counter != limit, loop
            0x00000013,  # nop
        ]
    },
    'full': {
        'desc': '完整测试（包含各种指令）',
        'insts': [
            # 基本算术
            0x00a00093,  # addi x1, x0, 10
            0x01400113,  # addi x2, x0, 20
            0x002081b3,  # add  x3, x1, x2
            0x40118233,  # sub  x4, x3, x1
            0x0020c2b3,  # xor  x5, x1, x2
            0x0020e333,  # or   x6, x1, x2
            0x0020f3b3,  # and  x7, x1, x2
            0x00209413,  # slli x8, x1, 2
            # 更多指令
            0x00100493,  # addi x9, x0, 1
            0x00200513,  # addi x10, x0, 2
            0x00a48533,  # add  x10, x9, x10
            0x00550593,  # addi x11, x10, 5
            0x40958633,  # sub  x12, x11, x9
            0x00b646b3,  # xor  x13, x12, x11
            0x00a6e733,  # or   x14, x13, x10
            0x00b777b3,  # and  x15, x14, x11
            # 分支指令
            0x00208863,  # beq  x1, x2, 16
            0x00100813,  # addi x16, x0, 1
            0x00200893,  # addi x17, x0, 2
            0x01190933,  # add  x18, x18, x17
            # 分支目标
            0x00300993,  # addi x19, x0, 3
            0x00400a13,  # addi x20, x0, 4
            0x014a0a33,  # add  x20, x20, x20
            0x00500a93,  # addi x21, x0, 5
            # 更多算术
            0x00600b13,  # addi x22, x0, 6
            0x00700b93,  # addi x23, x0, 7
            0x017b0c33,  # add  x24, x22, x23
            0x417b0cb3,  # sub  x25, x22, x23
            0x016bcb33,  # xor  x22, x23, x22
            0x016beb33,  # or   x22, x23, x22
            0x016bfb33,  # and  x22, x23, x22
            0x00a00093,  # addi x1, x0, 10
        ]
    }
}

def generate_bin(instructions, output_file):
    """生成 bin 文件"""
    with open(output_file, 'wb') as f:
        for inst in instructions:
            # RISC-V 使用小端序
            f.write(struct.pack('<I', inst))
    
    print(f"✓ 生成 {output_file}")
    print(f"  指令数: {len(instructions)}")
    print(f"  文件大小: {len(instructions) * 4} 字节")
    
    # 显示前几条指令
    print(f"\n前 {min(8, len(instructions))} 条指令:")
    for i, inst in enumerate(instructions[:8]):
        print(f"  [{i}] 0x{0x80000000 + i*4:08x}: 0x{inst:08x}")

def main():
    parser = argparse.ArgumentParser(description='生成 RISC-V 测试 bin 文件')
    parser.add_argument('-o', '--output', default='test.bin',
                        help='输出文件名 (默认: test.bin)')
    parser.add_argument('--example', choices=list(EXAMPLES.keys()),
                        help='使用预定义的测试程序')
    parser.add_argument('--list-examples', action='store_true',
                        help='列出所有预定义的测试程序')
    parser.add_argument('--custom', type=str,
                        help='自定义指令列表 (逗号分隔的十六进制值)')
    
    args = parser.parse_args()
    
    if args.list_examples:
        print("可用的测试程序:")
        for name, info in EXAMPLES.items():
            print(f"  {name:10s} - {info['desc']} ({len(info['insts'])} 条指令)")
        return
    
    # 确定使用哪个指令集
    if args.custom:
        # 自定义指令
        inst_strs = args.custom.split(',')
        instructions = [int(s.strip(), 16) for s in inst_strs]
        print(f"使用自定义指令 ({len(instructions)} 条)")
    elif args.example:
        # 预定义示例
        example = EXAMPLES[args.example]
        instructions = example['insts']
        print(f"使用示例: {args.example} - {example['desc']}")
    else:
        # 默认使用 full
        example = EXAMPLES['full']
        instructions = example['insts']
        print(f"使用默认示例: full - {example['desc']}")
    
    # 生成文件
    generate_bin(instructions, args.output)

if __name__ == '__main__':
    main()
