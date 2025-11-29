/**
 * 指令执行实现 - 参照 NEMU 架构
 */

#include "exec.h"
#include "cpu.h"
#include "memory.h"
#include <stdio.h>
#include <string.h>

exec_result_t execute_instruction(uint64_t pc, uint32_t inst, bool pred_taken, uint64_t pred_target) {
    exec_result_t result = {0};
    result.success = true;
    result.next_pc = pc + 4;
    result.need_commit = true;
    
    // 解码指令
    decoded_inst_t dec = decode_instruction(inst);
    disasm_instruction(&dec, pc);
    
    // 更新统计
    cpu.stats.inst_count++;
    
    // 执行指令
    if (dec.is_alu || dec.is_mul_div) {
        exec_alu(&dec);
    } else if (dec.is_branch) {
        uint64_t branch_target;
        bool branch_taken = exec_branch(&dec, pc, &branch_target);
        
        result.is_branch = true;
        result.branch_taken = branch_taken;
        result.branch_target = branch_target;
        result.next_pc = branch_taken ? branch_target : (pc + 4);
        
        cpu.stats.branch_count++;
        if (branch_taken) {
            cpu.stats.branch_taken++;
        }
        
        // 验证分支预测
        if (pred_taken == branch_taken) {
            if (!pred_taken || pred_target == branch_target) {
                cpu.stats.branch_pred_correct++;
            } else {
                cpu.stats.branch_pred_wrong++;
                result.need_redirect = true;
                snprintf(result.error_msg, sizeof(result.error_msg), 
                        "分支预测目标错误: 预测=0x%lx 实际=0x%lx", pred_target, branch_target);
            }
        } else {
            cpu.stats.branch_pred_wrong++;
            result.need_redirect = true;
            snprintf(result.error_msg, sizeof(result.error_msg), 
                    "分支预测方向错误: 预测=%s 实际=%s", 
                    pred_taken ? "taken" : "not-taken",
                    branch_taken ? "taken" : "not-taken");
        }
    } else if (dec.is_jump) {
        result.next_pc = exec_jump(&dec, pc);
        result.is_branch = true;
        result.branch_taken = true;
        result.branch_target = result.next_pc;
    } else if (dec.is_load) {
        exec_load(&dec);
    } else if (dec.is_store) {
        exec_store(&dec);
    } else {
        // 未知指令或 NOP
        if (dec.type == INST_TYPE_UNKNOWN && inst != 0x00000013) {
            printf("⚠ 未知指令: 0x%08x at PC 0x%lx\n", inst, pc);
        }
    }
    
    // 确保 x0 总是 0
    cpu.gpr[0]._64 = 0;
    
    return result;
}

void exec_alu(decoded_inst_t *dec) {
    uint64_t rs1_val = reg_l(dec->rs1);
    uint64_t rs2_val, result;
    
    if (dec->type == INST_TYPE_R) {
        rs2_val = reg_l(dec->rs2);
    } else {
        rs2_val = (uint64_t)dec->imm;
    }
    
    uint32_t funct3 = (dec->inst >> 12) & 0x7;
    uint32_t funct7 = (dec->inst >> 25) & 0x7F;
    
    switch (dec->opcode) {
        case 0x33: // R-type
            if (funct7 == 0x00) {
                switch (funct3) {
                    case 0x0: result = rs1_val + rs2_val; break; // ADD
                    case 0x1: result = rs1_val << (rs2_val & 0x3F); break; // SLL
                    case 0x2: result = ((int64_t)rs1_val < (int64_t)rs2_val) ? 1 : 0; break; // SLT
                    case 0x3: result = (rs1_val < rs2_val) ? 1 : 0; break; // SLTU
                    case 0x4: result = rs1_val ^ rs2_val; break; // XOR
                    case 0x5: result = rs1_val >> (rs2_val & 0x3F); break; // SRL
                    case 0x6: result = rs1_val | rs2_val; break; // OR
                    case 0x7: result = rs1_val & rs2_val; break; // AND
                    default: result = 0; break;
                }
            } else if (funct7 == 0x20) {
                switch (funct3) {
                    case 0x0: result = rs1_val - rs2_val; break; // SUB
                    case 0x5: result = (int64_t)rs1_val >> (rs2_val & 0x3F); break; // SRA
                    default: result = 0; break;
                }
            } else if (funct7 == 0x01) { // M extension
                exec_mul_div(dec, rs1_val, rs2_val, &result);
            } else {
                result = 0;
            }
            break;
            
        case 0x13: // I-type
            switch (funct3) {
                case 0x0: result = rs1_val + rs2_val; break; // ADDI
                case 0x4: result = rs1_val ^ rs2_val; break; // XORI
                case 0x6: result = rs1_val | rs2_val; break; // ORI
                case 0x7: result = rs1_val & rs2_val; break; // ANDI
                case 0x1: result = rs1_val << (rs2_val & 0x3F); break; // SLLI
                case 0x5: // SRLI/SRAI
                    if ((dec->imm >> 10) & 1) result = (int64_t)rs1_val >> (rs2_val & 0x3F);
                    else result = rs1_val >> (rs2_val & 0x3F);
                    break;
                case 0x2: result = ((int64_t)rs1_val < (int64_t)rs2_val) ? 1 : 0; break; // SLTI
                case 0x3: result = (rs1_val < rs2_val) ? 1 : 0; break; // SLTIU
                default: result = 0; break;
            }
            break;
            
        case 0x1B: // RV64I 32-bit I-type
            switch (funct3) {
                case 0x0: result = (int32_t)(rs1_val + rs2_val); break; // ADDIW
                case 0x1: result = (int32_t)(rs1_val << (rs2_val & 0x1F)); break; // SLLIW
                case 0x5: // SRLIW/SRAIW
                    if ((dec->imm >> 10) & 1) 
                        result = (int32_t)((int32_t)rs1_val >> (rs2_val & 0x1F)); // SRAIW
                    else 
                        result = (int32_t)((uint32_t)rs1_val >> (rs2_val & 0x1F)); // SRLIW
                    break;
                default: result = 0; break;
            }
            break;
            
        case 0x3B: // RV64I 32-bit R-type
            if (funct7 == 0x00) {
                switch (funct3) {
                    case 0x0: result = (int32_t)(rs1_val + rs2_val); break; // ADDW
                    case 0x1: result = (int32_t)(rs1_val << (rs2_val & 0x1F)); break; // SLLW
                    case 0x5: result = (int32_t)((uint32_t)rs1_val >> (rs2_val & 0x1F)); break; // SRLW
                    default: result = 0; break;
                }
            } else if (funct7 == 0x20) {
                switch (funct3) {
                    case 0x0: result = (int32_t)(rs1_val - rs2_val); break; // SUBW
                    case 0x5: result = (int32_t)((int32_t)rs1_val >> (rs2_val & 0x1F)); break; // SRAW
                    default: result = 0; break;
                }
            } else if (funct7 == 0x01) { // M extension 32-bit
                exec_mul_div_w(dec, rs1_val, rs2_val, &result);
            } else {
                result = 0;
            }
            break;
            
        case 0x37: // LUI
            result = (uint64_t)dec->imm;
            break;
            
        case 0x17: // AUIPC
            result = cpu.pc + (uint64_t)dec->imm;
            break;
            
        default:
            result = 0;
            break;
    }
    
    if (dec->rd != 0) {
        reg_l(dec->rd) = result;
    }
}

bool exec_branch(decoded_inst_t *dec, uint64_t pc, uint64_t *target) {
    uint64_t rs1_val = reg_l(dec->rs1);
    uint64_t rs2_val = reg_l(dec->rs2);
    bool taken = false;
    
    switch (dec->branch_type) {
        case BRANCH_BEQ:
            taken = (rs1_val == rs2_val);
            break;
        case BRANCH_BNE:
            taken = (rs1_val != rs2_val);
            break;
        case BRANCH_BLT:
            taken = ((int64_t)rs1_val < (int64_t)rs2_val);
            break;
        case BRANCH_BGE:
            taken = ((int64_t)rs1_val >= (int64_t)rs2_val);
            break;
        case BRANCH_BLTU:
            taken = (rs1_val < rs2_val);
            break;
        case BRANCH_BGEU:
            taken = (rs1_val >= rs2_val);
            break;
        default:
            taken = false;
            break;
    }
    
    *target = pc + dec->imm;
    return taken;
}

uint64_t exec_jump(decoded_inst_t *dec, uint64_t pc) {
    uint64_t target;
    
    if (dec->opcode == 0x6F) { // JAL
        target = pc + dec->imm;
        if (dec->rd != 0) {
            reg_l(dec->rd) = pc + 4; // 保存返回地址
        }
    } else { // JALR
        target = (reg_l(dec->rs1) + dec->imm) & ~1ULL;
        if (dec->rd != 0) {
            reg_l(dec->rd) = pc + 4;
        }
    }
    
    return target;
}

void exec_load(decoded_inst_t *dec) {
    uint64_t addr = reg_l(dec->rs1) + dec->imm;
    uint32_t funct3 = (dec->inst >> 12) & 0x7;
    uint64_t data = 0;
    
    switch (funct3) {
        case 0x0: // LB
            data = (int64_t)(int8_t)memory_read(addr, 1);
            break;
        case 0x1: // LH
            data = (int64_t)(int16_t)memory_read(addr, 2);
            break;
        case 0x2: // LW
            data = (int64_t)(int32_t)memory_read(addr, 4);
            break;
        case 0x3: // LD
            data = memory_read(addr, 8);
            break;
        case 0x4: // LBU
            data = (uint64_t)(uint8_t)memory_read(addr, 1);
            break;
        case 0x5: // LHU
            data = (uint64_t)(uint16_t)memory_read(addr, 2);
            break;
        case 0x6: // LWU
            data = (uint64_t)(uint32_t)memory_read(addr, 4);
            break;
        default:
            data = 0;
            break;
    }
    
    if (dec->rd != 0) {
        reg_l(dec->rd) = data;
    }
}

void exec_store(decoded_inst_t *dec) {
    uint64_t addr = reg_l(dec->rs1) + dec->imm;
    uint64_t data = reg_l(dec->rs2);
    uint32_t funct3 = (dec->inst >> 12) & 0x7;
    
    switch (funct3) {
        case 0x0: // SB
            memory_write(addr, data & 0xFF, 1);
            break;
        case 0x1: // SH
            memory_write(addr, data & 0xFFFF, 2);
            break;
        case 0x2: // SW
            memory_write(addr, data & 0xFFFFFFFF, 4);
            break;
        case 0x3: // SD
            memory_write(addr, data, 8);
            break;
        default:
            break;
    }
}

// M扩展乘除法指令执行（64位）
void exec_mul_div(decoded_inst_t *dec, uint64_t rs1_val, uint64_t rs2_val, uint64_t *result) {
    uint32_t funct3 = (dec->inst >> 12) & 0x7;
    
    switch (funct3) {
        case 0x0: // MUL
            *result = rs1_val * rs2_val;
            break;
        case 0x1: // MULH
            *result = ((__int128_t)(int64_t)rs1_val * (__int128_t)(int64_t)rs2_val) >> 64;
            break;
        case 0x2: // MULHSU
            *result = ((__int128_t)(int64_t)rs1_val * (__uint128_t)rs2_val) >> 64;
            break;
        case 0x3: // MULHU
            *result = ((__uint128_t)rs1_val * (__uint128_t)rs2_val) >> 64;
            break;
        case 0x4: // DIV
            if (rs2_val == 0) {
                *result = -1ULL; // 除零结果
            } else if (rs1_val == (1ULL << 63) && rs2_val == -1ULL) {
                *result = rs1_val; // 溢出情况
            } else {
                *result = (int64_t)rs1_val / (int64_t)rs2_val;
            }
            break;
        case 0x5: // DIVU
            if (rs2_val == 0) {
                *result = -1ULL; // 除零结果
            } else {
                *result = rs1_val / rs2_val;
            }
            break;
        case 0x6: // REM
            if (rs2_val == 0) {
                *result = rs1_val; // 除零结果
            } else if (rs1_val == (1ULL << 63) && rs2_val == -1ULL) {
                *result = 0; // 溢出情况
            } else {
                *result = (int64_t)rs1_val % (int64_t)rs2_val;
            }
            break;
        case 0x7: // REMU
            if (rs2_val == 0) {
                *result = rs1_val; // 除零结果
            } else {
                *result = rs1_val % rs2_val;
            }
            break;
        default:
            *result = 0;
            break;
    }
}

// M扩展乘除法指令执行（32位）
void exec_mul_div_w(decoded_inst_t *dec, uint64_t rs1_val, uint64_t rs2_val, uint64_t *result) {
    uint32_t funct3 = (dec->inst >> 12) & 0x7;
    int32_t rs1_32 = (int32_t)rs1_val;
    int32_t rs2_32 = (int32_t)rs2_val;
    uint32_t rs1_u32 = (uint32_t)rs1_val;
    uint32_t rs2_u32 = (uint32_t)rs2_val;
    
    switch (funct3) {
        case 0x0: // MULW
            *result = (int32_t)(rs1_32 * rs2_32);
            break;
        case 0x4: // DIVW
            if (rs2_32 == 0) {
                *result = (int32_t)(-1); // 除零结果
            } else if (rs1_32 == INT32_MIN && rs2_32 == -1) {
                *result = (int32_t)rs1_32; // 溢出情况
            } else {
                *result = (int32_t)(rs1_32 / rs2_32);
            }
            break;
        case 0x5: // DIVUW
            if (rs2_u32 == 0) {
                *result = (int32_t)(-1); // 除零结果
            } else {
                *result = (int32_t)(rs1_u32 / rs2_u32);
            }
            break;
        case 0x6: // REMW
            if (rs2_32 == 0) {
                *result = (int32_t)rs1_32; // 除零结果
            } else if (rs1_32 == INT32_MIN && rs2_32 == -1) {
                *result = 0; // 溢出情况
            } else {
                *result = (int32_t)(rs1_32 % rs2_32);
            }
            break;
        case 0x7: // REMUW
            if (rs2_u32 == 0) {
                *result = (int32_t)rs1_32; // 除零结果
            } else {
                *result = (int32_t)(rs1_u32 % rs2_u32);
            }
            break;
        default:
            *result = 0;
            break;
    }
}
