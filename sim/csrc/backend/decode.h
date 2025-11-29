/**
 * 指令解码定义 - 参照 NEMU 架构
 */

#ifndef __DECODE_H__
#define __DECODE_H__

#include <stdint.h>
#include <stdbool.h>

#ifdef __cplusplus
extern "C" {
#endif

// 指令类型
typedef enum {
    INST_TYPE_R,
    INST_TYPE_I,
    INST_TYPE_S,
    INST_TYPE_B,
    INST_TYPE_U,
    INST_TYPE_J,
    INST_TYPE_UNKNOWN
} inst_type_t;

// 分支类型
typedef enum {
    BRANCH_BEQ,
    BRANCH_BNE,
    BRANCH_BLT,
    BRANCH_BGE,
    BRANCH_BLTU,
    BRANCH_BGEU,
    BRANCH_NONE
} branch_type_t;

// 解码后的指令
typedef struct {
    uint32_t inst;          // 原始指令
    inst_type_t type;       // 指令类型
    uint32_t opcode;        // 操作码
    uint32_t rd, rs1, rs2;  // 寄存器索引
    int32_t imm;            // 立即数
    
    // 指令分类标志
    bool is_alu;
    bool is_branch;
    bool is_jump;
    bool is_load;
    bool is_store;
    bool is_system;
    bool is_mul_div;    // M扩展乘除法指令
    bool is_word_op;    // 32位操作（RV64I中的W指令）
    
    branch_type_t branch_type;
    
    // 用于调试的字符串
    char disasm[64];
} decoded_inst_t;

// 函数声明
decoded_inst_t decode_instruction(uint32_t inst);
void disasm_instruction(decoded_inst_t *dec, uint64_t pc);

#ifdef __cplusplus
}
#endif

#endif
