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
// #pragma GCC diagnostic ignored "-Wstringop-truncation"
#if defined(__GNUC__) && !defined(__clang__)
#pragma GCC diagnostic ignored "-Wstringop-truncation"
#endif

#include "sdb.h"

#include "isa.h"
extern CPU_state cpu;


#define NR_WP 32

typedef struct watchpoint {
  int NO;
  char  expr[100];
  uint32_t now_result;
  uint32_t pre_result;
  bool     status;
  struct watchpoint *next;

  /* TODO: Add more members if necessary */

} WP;

static WP wp_pool[NR_WP] = {};
static WP *head = NULL, *free_ = NULL;  //head为使用中的监视点，free_为空闲的监视点


//从free_ 链表中返回一个空闲的监视点结构

void init_wp_pool() {
  int i;
  for (i = 0; i < NR_WP; i ++) {
    memset(wp_pool[i].expr,0,sizeof(wp_pool[i].expr));
    wp_pool[i].now_result = 0;
    wp_pool[i].pre_result = 0;
    wp_pool[i].NO = i;
    wp_pool[i].status = false;
    wp_pool[i].next = (i == NR_WP - 1 ? NULL : &wp_pool[i + 1]);  //初始化检测点池链表
  }

  head = NULL;
  free_ = wp_pool;
}

//head链表插入一个数据，free_链表删除一个数据
static WP *new_wp(void) {
  assert(free_); //检查是否有空闲检测点
  WP *buff;

  buff = free_->next;

  free_->next = head; 

  head = free_;

  free_ = buff;

  head->status = true;
  head->now_result = 0;
  head->pre_result = 0;
  memset(head->expr,0,sizeof(head->expr));


  return head;

}

static void free_wp(WP *wp) {

  assert(head != NULL);
  WP *a = head;
  while (a->next != wp) {
    a = a->next;
  }
  a->next = wp->next;

  wp->next = free_;
  free_ = wp;
}

void add_watchpoint(char * args) {
  WP *a = new_wp();
  uint32_t result;
  bool success = true;
  result = expr(args,&success);
  assert(success == true);
  a->pre_result = a->now_result;
  a->now_result = result; 
  strncpy(a->expr,args,strlen(args));
  //a->expr = args;
}

void delete_watchpoint(char *args) {
  int num = atoi(args);
  WP *a = head;
  while (a->NO != num) {
    a = a->next;
  }
  free_wp(a);
}

//对于同一时刻触发两个监测点的情况，按以下代码，应该是响应首先被扫描到的
WP * scan_watchpoint(bool * yes) {
  WP *a = head;
  uint32_t result;
  bool success = true;
  while (a != NULL) {
    result = expr(a->expr,&success);
    assert(success == true);
    a->pre_result = a->now_result;
    a->now_result = result;
    if (a->pre_result != a->now_result) {
      *yes = true;
      return a;
    }
    a = a->next;
  }
  *yes = false;
  return NULL;
}

void watchpoint_test(void) {
  bool yes = false;
  WP * a;
  a = scan_watchpoint(&yes);
  if (yes == true) {
    nemu_state.state = NEMU_STOP;
    printf("Hardware watchpoint %d:%s\n",a->NO,a->expr);
    printf("\n");
    printf("pc : 0x%x\n",cpu.pc); //下一条指令
    printf("Old value = 0x%x\n",a->pre_result);
    printf("New value = 0x%x\n",a->now_result);
  }
}

void info_watchpoint() {
  WP * a = head;
  printf("Num    Type           Disp     Enb    Address        What\n");
  while (a  != NULL) {
    if (a->status == true) {
      printf("%d     hw watchpoint     keep  y               %s\n",a->NO, a->expr);
    }
    else 
      printf("%d     hw watchpoint     keep  n               %s\n",a->NO, a->expr);
    a = a->next;
  }



}


/* TODO: Implement the functionality of watchpoint */

