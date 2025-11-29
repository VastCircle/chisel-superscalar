#!/usr/bin/env python3
"""
生成包含大量分支指令的测试程序
用于测试分支预测器性能
"""

import struct

def generate_branch_heavy_program():
    """
    生成一个包含多种分支模式的测试程序：
    1. 总是跳转的分支
    2. 总是不跳转的分支
    3. 交替跳转的分支
    4. 嵌套分支
    5. 循环中的分支
    """
    
    instructions = []
    
    # ========== 初始化寄存器 ==========
    instructions.extend([
        0x00000093,  # 0x00: addi x1, x0, 0      # x1 = 0 (counter)
        0x00a00113,  # 0x04: addi x2, x0, 10     # x2 = 10
        0x01400193,  # 0x08: addi x3, x0, 20     # x3 = 20
        0x00100213,  # 0x0c: addi x4, x0, 1      # x4 = 1
        0x00200293,  # 0x10: addi x5, x0, 2      # x5 = 2
    ])
    
    # ========== 测试1: 总是跳转的分支 (Always Taken) ==========
    # 地址: 0x14
    instructions.extend([
        0x00000313,  # 0x14: addi x6, x0, 0      # x6 = 0
        0x00000393,  # 0x18: addi x7, x0, 0      # x7 = 0
        0x00638463,  # 0x1c: beq x7, x6, 8       # always taken -> 0x24
        0x00100413,  # 0x20: addi x8, x0, 1      # 不应该执行
        # 跳转目标 0x24:
        0x00200413,  # 0x24: addi x8, x0, 2      # x8 = 2 (应该执行)
    ])
    
    # ========== 测试2: 总是不跳转的分支 (Always Not Taken) ==========
    # 地址: 0x28
    instructions.extend([
        0x00100493,  # 0x28: addi x9, x0, 1      # x9 = 1
        0x00200513,  # 0x2c: addi x10, x0, 2     # x10 = 2
        0x00a48463,  # 0x30: beq x9, x10, 8      # never taken
        0x00300593,  # 0x34: addi x11, x0, 3     # x11 = 3 (应该执行)
        0x00400613,  # 0x38: addi x12, x0, 4     # x12 = 4
    ])
    
    # ========== 测试3: 条件分支链 (Branch Chain) ==========
    # 地址: 0x3c
    instructions.extend([
        0x00500693,  # 0x3c: addi x13, x0, 5     # x13 = 5
        0x00500713,  # 0x40: addi x14, x0, 5     # x14 = 5
        0x00e68463,  # 0x44: beq x13, x14, 8     # taken -> 0x4c
        0x00100793,  # 0x48: addi x15, x0, 1     # 不执行
        # 0x4c:
        0x00600793,  # 0x4c: addi x15, x0, 6     # x15 = 6
        0x00700813,  # 0x50: addi x16, x0, 7     # x16 = 7
        0x00f80463,  # 0x54: beq x16, x15, 8     # not taken
        0x00800893,  # 0x58: addi x17, x0, 8     # x17 = 8 (执行)
    ])
    
    # ========== 测试4: 后向分支 (Backward Branch - 简单循环) ==========
    # 地址: 0x5c
    instructions.extend([
        0x00000913,  # 0x5c: addi x18, x0, 0     # x18 = 0 (loop counter)
        0x00300993,  # 0x60: addi x19, x0, 3     # x19 = 3 (loop limit)
        # loop_start (0x64):
        0x00190913,  # 0x64: addi x18, x18, 1    # x18++
        0xff392ee3,  # 0x68: bne x18, x19, -4    # if x18 != 3, goto 0x64
    ])
    
    # ========== 测试5: 嵌套分支 (Nested Branches) ==========
    # 地址: 0x6c
    instructions.extend([
        0x00a00a13,  # 0x6c: addi x20, x0, 10    # x20 = 10
        0x00a00a93,  # 0x70: addi x21, x0, 10    # x21 = 10
        0x015a0663,  # 0x74: beq x20, x21, 12    # taken -> 0x80
        0x00100b13,  # 0x78: addi x22, x0, 1     # 不执行
        0x0080006f,  # 0x7c: jal x0, 8           # 不执行
        # 外层分支目标 (0x80):
        0x00500b13,  # 0x80: addi x22, x0, 5     # x22 = 5
        0x00500b93,  # 0x84: addi x23, x0, 5     # x23 = 5
        0x017b0463,  # 0x88: beq x22, x23, 8     # taken -> 0x90 (内层分支)
        0x00100c13,  # 0x8c: addi x24, x0, 1     # 不执行
        # 内层分支目标 (0x90):
        0x00600c13,  # 0x90: addi x24, x0, 6     # x24 = 6
    ])
    
    # ========== 测试6: 多路分支 (Multiple Branches) ==========
    # 地址: 0x94
    instructions.extend([
        0x00100c93,  # 0x94: addi x25, x0, 1     # x25 = 1
        0x00100d13,  # 0x98: addi x26, x0, 1     # x26 = 1
        0x01ac8463,  # 0x9c: beq x25, x26, 8     # taken -> 0xa4
        0x0040006f,  # 0xa0: jal x0, 4           # 不执行
        # 分支1目标 (0xa4):
        0x00200d93,  # 0xa4: addi x27, x0, 2     # x27 = 2
        0x00200e13,  # 0xa8: addi x28, x0, 2     # x28 = 2
        0x01cd8463,  # 0xac: beq x27, x28, 8     # taken -> 0xb4
        0x0040006f,  # 0xb0: jal x0, 4           # 不执行
        # 分支2目标 (0xb4):
        0x00300e93,  # 0xb4: addi x29, x0, 3     # x29 = 3
    ])
    
    # ========== 测试7: BNE 分支 ==========
    # 地址: 0xb8
    instructions.extend([
        0x00a00f13,  # 0xb8: addi x30, x0, 10    # x30 = 10
        0x01400f93,  # 0xbc: addi x31, x0, 20    # x31 = 20
        0x01ff1463,  # 0xc0: bne x30, x31, 8     # taken -> 0xc8
        0x00100093,  # 0xc4: addi x1, x0, 1      # 不执行
        # 0xc8:
        0x00200093,  # 0xc8: addi x1, x0, 2      # x1 = 2
    ])
    
    # ========== 测试8: 大循环 (Bigger Loop) ==========
    # 地址: 0xcc
    instructions.extend([
        0x00000113,  # 0xcc: addi x2, x0, 0      # x2 = 0 (counter)
        0x00500193,  # 0xd0: addi x3, x0, 5      # x3 = 5 (limit)
        # big_loop_start (0xd4):
        0x00110113,  # 0xd4: addi x2, x2, 1      # x2++
        0x00210213,  # 0xd8: addi x4, x2, 2      # x4 = x2 + 2
        0x00310293,  # 0xdc: addi x5, x2, 3      # x5 = x2 + 3
        0xfe311ce3,  # 0xe0: bne x2, x3, -8      # if x2 != 5, goto 0xd4
    ])
    
    # ========== 测试9: 前向条件跳转链 ==========
    # 地址: 0xe4
    instructions.extend([
        0x00100313,  # 0xe4: addi x6, x0, 1      # x6 = 1
        0x00200393,  # 0xe8: addi x7, x0, 2      # x7 = 2
        0x00730463,  # 0xec: beq x6, x7, 8       # not taken
        0x00300413,  # 0xf0: addi x8, x0, 3      # x8 = 3 (执行)
        0x00400493,  # 0xf4: addi x9, x0, 4      # x9 = 4
        0x00848463,  # 0xf8: beq x9, x8, 8       # not taken
        0x00500513,  # 0xfc: addi x10, x0, 5     # x10 = 5 (执行)
    ])
    
    # ========== 测试10: 无条件跳转 + 条件分支混合 ==========
    # 地址: 0x100
    instructions.extend([
        0x0100006f,  # 0x100: jal x0, 16         # jump to 0x110
        0x00100593,  # 0x104: addi x11, x0, 1    # 不执行
        0x00200613,  # 0x108: addi x12, x0, 2    # 不执行
        0x00300693,  # 0x10c: addi x13, x0, 3    # 不执行
        # 0x110:
        0x00a00713,  # 0x110: addi x14, x0, 10   # x14 = 10
        0x00a00793,  # 0x114: addi x15, x0, 10   # x15 = 10
        0x00f70463,  # 0x118: beq x14, x15, 8    # taken -> 0x120
        0x00100813,  # 0x11c: addi x16, x0, 1    # 不执行
        # 0x120:
        0x00b00813,  # 0x120: addi x16, x0, 11   # x16 = 11
    ])
    
    # ========== 结束: 无限循环 ==========
    # 地址: 0x124
    instructions.extend([
        0x00000013,  # 0x124: nop
        0x00000013,  # 0x128: nop
        0xffdff06f,  # 0x12c: jal x0, -4         # jump to 0x128 (infinite loop)
    ])
    
    return instructions

def main():
    instructions = generate_branch_heavy_program()
    
    # 写入 bin 文件
    output_file = 'branch_heavy.bin'
    with open(output_file, 'wb') as f:
        for inst in instructions:
            f.write(struct.pack('<I', inst))
    
    print(f"✓ 生成 {output_file}")
    print(f"  总指令数: {len(instructions)}")
    print(f"  文件大小: {len(instructions) * 4} 字节")
    
    # 统计分支指令
    branch_count = 0
    for inst in instructions:
        opcode = inst & 0x7F
        if opcode == 0x63:  # Branch instructions
            branch_count += 1
        elif opcode == 0x6F:  # JAL
            branch_count += 1
    
    print(f"  分支指令数: {branch_count}")
    print(f"  分支比例: {branch_count/len(instructions)*100:.1f}%")
    
    # 显示前几条指令
    print(f"\n前 16 条指令:")
    for i, inst in enumerate(instructions[:16]):
        addr = 0x80000000 + i * 4
        print(f"  [{i:2d}] 0x{addr:08x}: 0x{inst:08x}")
    
    print("\n分支测试包含:")
    print("  1. 总是跳转的分支 (Always Taken)")
    print("  2. 总是不跳转的分支 (Always Not Taken)")
    print("  3. 条件分支链 (Branch Chain)")
    print("  4. 后向分支/循环 (Backward Branch)")
    print("  5. 嵌套分支 (Nested Branches)")
    print("  6. 多路分支 (Multiple Branches)")
    print("  7. BNE 分支")
    print("  8. 大循环")
    print("  9. 前向条件跳转链")
    print("  10. 无条件跳转 + 条件分支混合")

if __name__ == '__main__':
    main()
