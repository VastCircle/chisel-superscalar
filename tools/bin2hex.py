#!/usr/bin/env python3
"""
将二进制文件转换为 hex 格式
用于 Verilator 仿真器加载程序
"""

import sys
import struct

def bin2hex(input_file, output_file, add_comments=True):
    """
    将二进制文件转换为 hex 文件
    
    参数:
        input_file: 输入的二进制文件路径
        output_file: 输出的 hex 文件路径
        add_comments: 是否添加地址注释
    """
    try:
        with open(input_file, 'rb') as f:
            data = f.read()
        
        # 确保数据长度是 4 的倍数
        padding = (4 - len(data) % 4) % 4
        if padding > 0:
            data += b'\x00' * padding
            print(f"警告：文件大小不是 4 的倍数，已填充 {padding} 字节")
        
        with open(output_file, 'w') as f:
            if add_comments:
                f.write("# Generated from {}\n".format(input_file))
                f.write("# Total size: {} bytes ({} instructions)\n\n".format(
                    len(data), len(data) // 4))
            
            for i in range(0, len(data), 4):
                # 以小端序读取 32 位整数
                word = struct.unpack('<I', data[i:i+4])[0]
                
                if add_comments and i % 16 == 0:
                    # 每 4 条指令添加地址注释
                    f.write("# Offset: 0x{:08x}\n".format(i))
                
                f.write("{:08x}\n".format(word))
        
        print(f"✓ 转换成功:")
        print(f"  输入: {input_file}")
        print(f"  输出: {output_file}")
        print(f"  大小: {len(data)} 字节 ({len(data)//4} 条指令)")
        
    except FileNotFoundError:
        print(f"错误：找不到文件 {input_file}", file=sys.stderr)
        sys.exit(1)
    except Exception as e:
        print(f"错误：{e}", file=sys.stderr)
        sys.exit(1)

def main():
    if len(sys.argv) < 2:
        print("用法: bin2hex.py <input.bin> [output.hex]")
        print("")
        print("将二进制文件转换为 hex 格式，用于仿真器加载")
        print("")
        print("参数:")
        print("  input.bin   - 输入的二进制文件")
        print("  output.hex  - 输出的 hex 文件（可选，默认为 input.hex）")
        print("")
        print("示例:")
        print("  bin2hex.py program.bin")
        print("  bin2hex.py program.bin program.hex")
        sys.exit(1)
    
    input_file = sys.argv[1]
    
    if len(sys.argv) >= 3:
        output_file = sys.argv[2]
    else:
        # 自动生成输出文件名
        if input_file.endswith('.bin'):
            output_file = input_file[:-4] + '.hex'
        else:
            output_file = input_file + '.hex'
    
    bin2hex(input_file, output_file)

if __name__ == '__main__':
    main()

