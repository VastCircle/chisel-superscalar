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

#include "sdb.h"
#include <cpu/cpu.h>

#define NR_BP 32

typedef struct breakpoint {
  int NO;
  vaddr_t addr;
  bool enabled;
  struct breakpoint *next;
} BP;

static BP bp_pool[NR_BP] = {};
static BP *head = NULL;
static BP *free_bp = NULL;

void init_bp_pool() {
  int i;
  for (i = 0; i < NR_BP; i ++) {
    bp_pool[i].NO = i;
    bp_pool[i].next = (i == NR_BP - 1 ? NULL : &bp_pool[i + 1]);
    bp_pool[i].enabled = false;
  }

  head = NULL;
  free_bp = bp_pool;
}

static BP* new_bp() {
  BP *bp = free_bp;
  if (bp == NULL) {
    Log("No more breakpoints available");
    return NULL;
  }

  free_bp = free_bp->next;
  bp->next = NULL;
  return bp;
}

static void free_bp_node(BP *bp) {
  bp->next = free_bp;
  bp->enabled = false;
  free_bp = bp;
}

bool add_breakpoint(vaddr_t addr) {
  BP *bp = new_bp();
  if (bp == NULL) {
    return false;
  }

  bp->addr = addr;
  bp->enabled = true;
  bp->next = head;
  head = bp;

  Log("Breakpoint %d set at 0x%08x", bp->NO, addr);
  return true;
}

bool del_breakpoint(vaddr_t addr) {
  BP *bp = head;
  BP *prev = NULL;

  while (bp != NULL) {
    if (bp->addr == addr && bp->enabled) {
      if (prev == NULL) {
        head = bp->next;
      } else {
        prev->next = bp->next;
      }
      
      Log("Breakpoint %d at 0x%08x deleted", bp->NO, addr);
      free_bp_node(bp);
      return true;
    }
    prev = bp;
    bp = bp->next;
  }

  Log("No breakpoint found at 0x%08x", addr);
  return false;
}

bool check_breakpoint(vaddr_t addr) {
  BP *bp = head;
  while (bp != NULL) {
    if (bp->addr == addr && bp->enabled) {
      Log("Hit breakpoint %d at 0x%08x", bp->NO, addr);
      return true;
    }
    bp = bp->next;
  }
  return false;
}

void list_breakpoints() {
  BP *bp = head;
  if (bp == NULL) {
    printf("No breakpoints set.\n");
    return;
  }

  printf("Num     Type           Disp Enb Address\n");
  while (bp != NULL) {
    printf("%-8d breakpoint     keep %s  0x%08x\n", 
           bp->NO, bp->enabled ? "y" : "n", bp->addr);
    bp = bp->next;
  }
}
