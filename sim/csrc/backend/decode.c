/**
 * 指令解码实现 - 参照 NEMU 架构
 */

#include "decode.h"
#include <stdio.h>
#include <string.h>

// 寄存器名称
static const char *regsl[] = {
    "zero", "ra", "sp", "gp", "tp", "t0", "t1", "t2",
    "s0", "s1", "a0", "a1", "a2", "a3", "a4", "a5",
    "a6", "a7", "s2", "s3", "s4", "s5", "s6", "s7",
    "s8", "s9", "s10", "s11", "t3", "t4", "t5", "t6"
};

decoded_inst_t decode_instruction(uint32_t inst) {
    decoded_inst_t dec = {0};
    dec.inst = inst;
    
    // 提取基本字段
    dec.opcode = inst & 0x7F;
    dec.rd = (inst >> 7) & 0x1F;
    dec.rs1 = (inst >> 15) & 0x1F;
    dec.rs2 = (inst >> 20) & 0x1F;
    
    uint32_t funct3 = (inst >> 12) & 0x7;
    uint32_t funct7 = (inst >> 25) & 0x7F;
    
    switch (dec.opcode) {
        case 0x33: // R-type (ADD, SUB, XOR, OR, AND, SLL, SRL, SRA, SLT, SLTU, MUL, DIV, etc.)
            dec.type = INST_TYPE_R;
            dec.is_alu = true;
            // 检查是否是M扩展指令
            if (funct7 == 0x01) {
                dec.is_mul_div = true;
            }
            break;
            
        case 0x13: // I-type (ADDI, XORI, ORI, ANDI, SLLI, SRLI, SRAI, SLTI, SLTIU)
            dec.type = INST_TYPE_I;
            dec.is_alu = true;
            dec.imm = (int32_t)inst >> 20; // 符号扩展
            break;
            
        case 0x1B: // I-type 32-bit (ADDIW, SLLIW, SRLIW, SRAIW)
            dec.type = INST_TYPE_I;
            dec.is_alu = true;
            dec.is_word_op = true;  // 32位操作
            dec.imm = (int32_t)inst >> 20;
            break;
            
        case 0x3B: // R-type 32-bit (ADDW, SUBW, SLLW, SRLW, SRAW, MULW, DIVW, etc.)
            dec.type = INST_TYPE_R;
            dec.is_alu = true;
            dec.is_word_op = true;  // 32位操作
            // 检查是否是M扩展指令
            if (funct7 == 0x01) {
                dec.is_mul_div = true;
            }
            break;
            
        case 0x63: // B-type (BEQ, BNE, BLT, BGE, BLTU, BGEU)
            dec.type = INST_TYPE_B;
            dec.is_branch = true;
            dec.imm = ((int32_t)(inst & 0x80000000) >> 19) |
                     ((inst & 0x80) << 4) |
                     ((inst >> 20) & 0x7e0) |
                     ((inst >> 7) & 0x1e);
            
            switch (funct3) {
                case 0x0: dec.branch_type = BRANCH_BEQ; break;
                case 0x1: dec.branch_type = BRANCH_BNE; break;
                case 0x4: dec.branch_type = BRANCH_BLT; break;
                case 0x5: dec.branch_type = BRANCH_BGE; break;
                case 0x6: dec.branch_type = BRANCH_BLTU; break;
                case 0x7: dec.branch_type = BRANCH_BGEU; break;
                default: dec.branch_type = BRANCH_NONE; break;
            }
            break;
            
        case 0x6F: // J-type (JAL)
            dec.type = INST_TYPE_J;
            dec.is_jump = true;
            dec.imm = ((int32_t)(inst & 0x80000000) >> 11) |
                     (inst & 0xff000) |
                     ((inst >> 9) & 0x800) |
                     ((inst >> 20) & 0x7fe);
            break;
            
        case 0x67: // I-type (JALR)
            dec.type = INST_TYPE_I;
            dec.is_jump = true;
            dec.imm = (int32_t)inst >> 20;
            break;
            
        case 0x37: // U-type (LUI)
        case 0x17: // U-type (AUIPC)
            dec.type = INST_TYPE_U;
            dec.is_alu = true;
            dec.imm = (int32_t)(inst & 0xfffff000);
            break;
            
        case 0x03: // I-type Load (LB, LH, LW, LD, LBU, LHU, LWU)
            dec.type = INST_TYPE_I;
            dec.is_load = true;
            dec.imm = (int32_t)inst >> 20;
            break;
            
        case 0x23: // S-type Store (SB, SH, SW, SD)
            dec.type = INST_TYPE_S;
            dec.is_store = true;
            dec.imm = ((int32_t)(inst & 0xFE000000) >> 20) | ((inst >> 7) & 0x1F);
            break;
            
        case 0x73: // System (ECALL, EBREAK, CSR instructions)
            dec.type = INST_TYPE_I;
            dec.is_system = true;
            dec.imm = (int32_t)inst >> 20;
            break;
            
        default:
            dec.type = INST_TYPE_UNKNOWN;
            break;
    }
    
    return dec;
}

void disasm_instruction(decoded_inst_t *dec, uint64_t pc) {
    uint32_t inst = dec->inst;
    uint32_t opcode = dec->opcode;
    uint32_t funct3 = (inst >> 12) & 0x7;
    uint32_t funct7 = (inst >> 25) & 0x7F;
    
    switch (opcode) {
        case 0x33: // R-type
            if (funct7 == 0x00) {
                switch (funct3) {
                    case 0x0: snprintf(dec->disasm, sizeof(dec->disasm), "add %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x1: snprintf(dec->disasm, sizeof(dec->disasm), "sll %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x2: snprintf(dec->disasm, sizeof(dec->disasm), "slt %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x3: snprintf(dec->disasm, sizeof(dec->disasm), "sltu %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x4: snprintf(dec->disasm, sizeof(dec->disasm), "xor %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x5: snprintf(dec->disasm, sizeof(dec->disasm), "srl %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x6: snprintf(dec->disasm, sizeof(dec->disasm), "or %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x7: snprintf(dec->disasm, sizeof(dec->disasm), "and %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    default: snprintf(dec->disasm, sizeof(dec->disasm), "unknown_r"); break;
                }
            } else if (funct7 == 0x20) {
                switch (funct3) {
                    case 0x0: snprintf(dec->disasm, sizeof(dec->disasm), "sub %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x5: snprintf(dec->disasm, sizeof(dec->disasm), "sra %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    default: snprintf(dec->disasm, sizeof(dec->disasm), "unknown_r"); break;
                }
            } else if (funct7 == 0x01) { // M extension
                switch (funct3) {
                    case 0x0: snprintf(dec->disasm, sizeof(dec->disasm), "mul %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x1: snprintf(dec->disasm, sizeof(dec->disasm), "mulh %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x2: snprintf(dec->disasm, sizeof(dec->disasm), "mulhsu %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x3: snprintf(dec->disasm, sizeof(dec->disasm), "mulhu %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x4: snprintf(dec->disasm, sizeof(dec->disasm), "div %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x5: snprintf(dec->disasm, sizeof(dec->disasm), "divu %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x6: snprintf(dec->disasm, sizeof(dec->disasm), "rem %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x7: snprintf(dec->disasm, sizeof(dec->disasm), "remu %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    default: snprintf(dec->disasm, sizeof(dec->disasm), "unknown_m"); break;
                }
            } else {
                snprintf(dec->disasm, sizeof(dec->disasm), "unknown_r");
            }
            break;
            
        case 0x13: // I-type
            switch (funct3) {
                case 0x0: snprintf(dec->disasm, sizeof(dec->disasm), "addi %s, %s, %d", regsl[dec->rd], regsl[dec->rs1], dec->imm); break;
                case 0x1: snprintf(dec->disasm, sizeof(dec->disasm), "slli %s, %s, %d", regsl[dec->rd], regsl[dec->rs1], dec->imm & 0x3F); break;
                case 0x2: snprintf(dec->disasm, sizeof(dec->disasm), "slti %s, %s, %d", regsl[dec->rd], regsl[dec->rs1], dec->imm); break;
                case 0x3: snprintf(dec->disasm, sizeof(dec->disasm), "sltiu %s, %s, %d", regsl[dec->rd], regsl[dec->rs1], dec->imm); break;
                case 0x4: snprintf(dec->disasm, sizeof(dec->disasm), "xori %s, %s, %d", regsl[dec->rd], regsl[dec->rs1], dec->imm); break;
                case 0x5: 
                    if ((dec->imm >> 10) & 1) 
                        snprintf(dec->disasm, sizeof(dec->disasm), "srai %s, %s, %d", regsl[dec->rd], regsl[dec->rs1], dec->imm & 0x3F);
                    else 
                        snprintf(dec->disasm, sizeof(dec->disasm), "srli %s, %s, %d", regsl[dec->rd], regsl[dec->rs1], dec->imm & 0x3F);
                    break;
                case 0x6: snprintf(dec->disasm, sizeof(dec->disasm), "ori %s, %s, %d", regsl[dec->rd], regsl[dec->rs1], dec->imm); break;
                case 0x7: snprintf(dec->disasm, sizeof(dec->disasm), "andi %s, %s, %d", regsl[dec->rd], regsl[dec->rs1], dec->imm); break;
                default: snprintf(dec->disasm, sizeof(dec->disasm), "unknown_i"); break;
            }
            break;
            
        case 0x63: // B-type
            switch (dec->branch_type) {
                case BRANCH_BEQ: snprintf(dec->disasm, sizeof(dec->disasm), "beq %s, %s, 0x%lx", regsl[dec->rs1], regsl[dec->rs2], pc + dec->imm); break;
                case BRANCH_BNE: snprintf(dec->disasm, sizeof(dec->disasm), "bne %s, %s, 0x%lx", regsl[dec->rs1], regsl[dec->rs2], pc + dec->imm); break;
                case BRANCH_BLT: snprintf(dec->disasm, sizeof(dec->disasm), "blt %s, %s, 0x%lx", regsl[dec->rs1], regsl[dec->rs2], pc + dec->imm); break;
                case BRANCH_BGE: snprintf(dec->disasm, sizeof(dec->disasm), "bge %s, %s, 0x%lx", regsl[dec->rs1], regsl[dec->rs2], pc + dec->imm); break;
                case BRANCH_BLTU: snprintf(dec->disasm, sizeof(dec->disasm), "bltu %s, %s, 0x%lx", regsl[dec->rs1], regsl[dec->rs2], pc + dec->imm); break;
                case BRANCH_BGEU: snprintf(dec->disasm, sizeof(dec->disasm), "bgeu %s, %s, 0x%lx", regsl[dec->rs1], regsl[dec->rs2], pc + dec->imm); break;
                default: snprintf(dec->disasm, sizeof(dec->disasm), "unknown_b"); break;
            }
            break;
            
        case 0x6F: // JAL
            snprintf(dec->disasm, sizeof(dec->disasm), "jal %s, 0x%lx", regsl[dec->rd], pc + dec->imm);
            break;
            
        case 0x67: // JALR
            snprintf(dec->disasm, sizeof(dec->disasm), "jalr %s, %s, %d", regsl[dec->rd], regsl[dec->rs1], dec->imm);
            break;
            
        case 0x37: // LUI
            snprintf(dec->disasm, sizeof(dec->disasm), "lui %s, 0x%x", regsl[dec->rd], (uint32_t)(dec->imm >> 12));
            break;
            
        case 0x17: // AUIPC
            snprintf(dec->disasm, sizeof(dec->disasm), "auipc %s, 0x%x", regsl[dec->rd], (uint32_t)(dec->imm >> 12));
            break;
            
        case 0x1B: // RV64I 32-bit I-type
            switch (funct3) {
                case 0x0: snprintf(dec->disasm, sizeof(dec->disasm), "addiw %s, %s, %d", regsl[dec->rd], regsl[dec->rs1], dec->imm); break;
                case 0x1: snprintf(dec->disasm, sizeof(dec->disasm), "slliw %s, %s, %d", regsl[dec->rd], regsl[dec->rs1], dec->imm & 0x1F); break;
                case 0x5:
                    if ((dec->imm >> 10) & 1)
                        snprintf(dec->disasm, sizeof(dec->disasm), "sraiw %s, %s, %d", regsl[dec->rd], regsl[dec->rs1], dec->imm & 0x1F);
                    else
                        snprintf(dec->disasm, sizeof(dec->disasm), "srliw %s, %s, %d", regsl[dec->rd], regsl[dec->rs1], dec->imm & 0x1F);
                    break;
                default: snprintf(dec->disasm, sizeof(dec->disasm), "unknown_iw"); break;
            }
            break;
            
        case 0x3B: // RV64I 32-bit R-type
            if (funct7 == 0x00) {
                switch (funct3) {
                    case 0x0: snprintf(dec->disasm, sizeof(dec->disasm), "addw %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x1: snprintf(dec->disasm, sizeof(dec->disasm), "sllw %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x5: snprintf(dec->disasm, sizeof(dec->disasm), "srlw %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    default: snprintf(dec->disasm, sizeof(dec->disasm), "unknown_rw"); break;
                }
            } else if (funct7 == 0x20) {
                switch (funct3) {
                    case 0x0: snprintf(dec->disasm, sizeof(dec->disasm), "subw %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x5: snprintf(dec->disasm, sizeof(dec->disasm), "sraw %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    default: snprintf(dec->disasm, sizeof(dec->disasm), "unknown_rw"); break;
                }
            } else if (funct7 == 0x01) { // M extension 32-bit
                switch (funct3) {
                    case 0x0: snprintf(dec->disasm, sizeof(dec->disasm), "mulw %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x4: snprintf(dec->disasm, sizeof(dec->disasm), "divw %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x5: snprintf(dec->disasm, sizeof(dec->disasm), "divuw %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x6: snprintf(dec->disasm, sizeof(dec->disasm), "remw %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    case 0x7: snprintf(dec->disasm, sizeof(dec->disasm), "remuw %s, %s, %s", regsl[dec->rd], regsl[dec->rs1], regsl[dec->rs2]); break;
                    default: snprintf(dec->disasm, sizeof(dec->disasm), "unknown_mw"); break;
                }
            } else {
                snprintf(dec->disasm, sizeof(dec->disasm), "unknown_rw");
            }
            break;
            
        case 0x03: // Load instructions
            switch (funct3) {
                case 0x0: snprintf(dec->disasm, sizeof(dec->disasm), "lb %s, %d(%s)", regsl[dec->rd], dec->imm, regsl[dec->rs1]); break;
                case 0x1: snprintf(dec->disasm, sizeof(dec->disasm), "lh %s, %d(%s)", regsl[dec->rd], dec->imm, regsl[dec->rs1]); break;
                case 0x2: snprintf(dec->disasm, sizeof(dec->disasm), "lw %s, %d(%s)", regsl[dec->rd], dec->imm, regsl[dec->rs1]); break;
                case 0x3: snprintf(dec->disasm, sizeof(dec->disasm), "ld %s, %d(%s)", regsl[dec->rd], dec->imm, regsl[dec->rs1]); break;
                case 0x4: snprintf(dec->disasm, sizeof(dec->disasm), "lbu %s, %d(%s)", regsl[dec->rd], dec->imm, regsl[dec->rs1]); break;
                case 0x5: snprintf(dec->disasm, sizeof(dec->disasm), "lhu %s, %d(%s)", regsl[dec->rd], dec->imm, regsl[dec->rs1]); break;
                case 0x6: snprintf(dec->disasm, sizeof(dec->disasm), "lwu %s, %d(%s)", regsl[dec->rd], dec->imm, regsl[dec->rs1]); break;
                default: snprintf(dec->disasm, sizeof(dec->disasm), "unknown_load"); break;
            }
            break;
            
        case 0x23: // Store instructions
            switch (funct3) {
                case 0x0: snprintf(dec->disasm, sizeof(dec->disasm), "sb %s, %d(%s)", regsl[dec->rs2], dec->imm, regsl[dec->rs1]); break;
                case 0x1: snprintf(dec->disasm, sizeof(dec->disasm), "sh %s, %d(%s)", regsl[dec->rs2], dec->imm, regsl[dec->rs1]); break;
                case 0x2: snprintf(dec->disasm, sizeof(dec->disasm), "sw %s, %d(%s)", regsl[dec->rs2], dec->imm, regsl[dec->rs1]); break;
                case 0x3: snprintf(dec->disasm, sizeof(dec->disasm), "sd %s, %d(%s)", regsl[dec->rs2], dec->imm, regsl[dec->rs1]); break;
                default: snprintf(dec->disasm, sizeof(dec->disasm), "unknown_store"); break;
            }
            break;
            
        default:
            snprintf(dec->disasm, sizeof(dec->disasm), "unknown(0x%08x)", inst);
            break;
    }
}
