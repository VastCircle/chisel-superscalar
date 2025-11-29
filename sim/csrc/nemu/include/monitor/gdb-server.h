/***************************************************************************************
* Copyright (c) 2014-2022 Zihao Yu, Nanjing University
*
* NEMU is licensed under Mulan PSL v2.
* You can use this software according to the terms and conditions of the Mulan PSL v2.
* You may obtain a copy of Mulan PSL v2 at:
*          http://license.coscl.org.cn/MulanPSL2
*
* THIS SOFTWARE IS PROVIDED ON AN "AS IS" BASIS, WITHOUT WARRANTIES OF ANY KIND,
* EITHER EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO NON-INFRINGEMENT,
* MERCHANTABILITY OR FIT FOR A PARTICULAR PURPOSE.
*
* See the Mulan PSL v2 for more details.
***************************************************************************************/

#ifndef __GDB_SERVER_H__
#define __GDB_SERVER_H__

#include <stdbool.h>

// 初始化GDB服务器
bool init_gdb_server(int port);

// GDB服务器主循环
void gdb_server_mainloop();

// 清理GDB服务器
void cleanup_gdb_server();

// 检查GDB是否启用
bool is_gdb_enabled();

// 断点管理函数声明（需要在sdb中实现）
bool add_breakpoint(vaddr_t addr);
bool del_breakpoint(vaddr_t addr);

#endif
