/**
 * 指令执行定义 - 参照 NEMU 架构
 */

#ifndef __EXEC_H__
#define __EXEC_H__

#include "decode.h"
#include <stdint.h>
#include <stdbool.h>

#ifdef __cplusplus
extern "C" {
#endif

// 执行结果
typedef struct {
    bool success;
    uint64_t next_pc;
    bool is_branch;
    bool branch_taken;
    uint64_t branch_target;
    bool need_redirect;
    bool need_commit;
    char error_msg[256];
} exec_result_t;

// 函数声明
exec_result_t execute_instruction(uint64_t pc, uint32_t inst, bool pred_taken, uint64_t pred_target);
void exec_alu(decoded_inst_t *dec);
bool exec_branch(decoded_inst_t *dec, uint64_t pc, uint64_t *target);
uint64_t exec_jump(decoded_inst_t *dec, uint64_t pc);
void exec_load(decoded_inst_t *dec);
void exec_store(decoded_inst_t *dec);
void exec_mul_div(decoded_inst_t *dec, uint64_t rs1_val, uint64_t rs2_val, uint64_t *result);
void exec_mul_div_w(decoded_inst_t *dec, uint64_t rs1_val, uint64_t rs2_val, uint64_t *result);

#ifdef __cplusplus
}
#endif

#endif
