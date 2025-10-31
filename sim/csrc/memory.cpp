#include "memory.h"
#include <fstream>
#include <iostream>

bool Memory::load_image(const char *filename, uint64_t addr) {
    std::ifstream file(filename, std::ios::binary | std::ios::ate);
    if (!file.is_open()) {
        std::cerr << "无法打开镜像文件: " << filename << std::endl;
        return false;
    }
    
    std::streamsize size = file.tellg();
    file.seekg(0, std::ios::beg);
    
    if (addr + size > MEM_SIZE) {
        std::cerr << "镜像文件过大，无法加载" << std::endl;
        return false;
    }
    
    if (!file.read((char*)(mem + addr), size)) {
        std::cerr << "读取镜像文件失败" << std::endl;
        return false;
    }
    
    std::cout << "成功加载镜像文件 " << filename << std::endl;
    std::cout << "大小: " << size << " 字节" << std::endl;
    std::cout << "加载地址: 0x" << std::hex << addr << std::dec << std::endl;
    
    return true;
}

