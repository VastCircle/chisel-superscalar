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

#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <time.h>
#include <assert.h>
#include <string.h>

// this should be enough
static char buf[65536] = {};
static char code_buf[65536 + 128] = {}; // a little larger than `buf`
static char *code_format =
"#include <stdio.h>\n"
"int main() { "
"  unsigned result = %s; "
"  printf(\"%%u\", result); "
"  return 0; "
"}";

static uint32_t choose(uint32_t n) {return rand() % n;}

uint32_t buff_index = 0;

static void gen_spaces(void) {
  uint32_t num = choose(5);
  int i = 0;
  for (i = 0;i < num;i++) {
    buf[buff_index++] = ' ';
  }
}


static void gen(char ch) {
  buf[buff_index++] = ch;
}


static void gen_num(void) {
  uint32_t num = choose(100);
  int i = 0;
  gen_spaces();
  i = snprintf(buf+buff_index,10,"%d",num);
  buff_index += i;
  gen_spaces();
}

static void gen_rand_op(void) {
  uint32_t op = choose(4);
  switch (op) {
    case 0 : { buf[buff_index++] = '+';break; }
    case 1 : { buf[buff_index++] = '-';break; }
    case 2 : { buf[buff_index++] = '*';break; }
    case 3 : { buf[buff_index++] = '/';break; }
    default  : assert(0);
  }
}
//
static void gen_rand_expr(uint32_t n) {
  //buf[0] = '\0';
  uint32_t num = choose(3);
  if (n==0) num = n;
  switch (num) {
    case 0: gen_num(); break;
    case 1: gen('('); gen_rand_expr(n-1); gen(')'); break;
    default: gen_rand_expr(n-1); gen_rand_op(); gen_rand_expr(n-1); break;
  }
}

int main(int argc, char *argv[]) {
  int seed = time(0);
  srand(seed);
  int loop = 1;
  if (argc > 1) {
    sscanf(argv[1], "%d", &loop); //获取测试数据量
  }
  int i;
  for (i = 0; i < loop; i ++) {

    buff_index = 0;
    memset(code_buf,0,sizeof(code_buf));
    memset(buf,0,sizeof(buf));

    gen_rand_expr(100);

    sprintf(code_buf, code_format, buf);

    FILE *fp = fopen("/tmp/.code.c", "w");
    assert(fp != NULL);
    fputs(code_buf, fp);
    fclose(fp);

    int ret = system("gcc -O2 -Wall -Werror /tmp/.code.c -o /tmp/.expr");  //编译 .code.c文件
    if (ret != 0) { 
      loop--;
      continue;
    }  //如果运行失败的话，例如出现除0错误，直接继续

    fp = popen("/tmp/.expr", "r");//执行临时文件并返回结果到fp
    assert(fp != NULL);

    int result;
    ret = fscanf(fp, "%d", &result);
    pclose(fp);

    printf("%u %s\n", result, buf);
  }
  return 0;
}
