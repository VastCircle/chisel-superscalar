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

#include <isa.h>
#include <cpu/cpu.h>
#include <readline/readline.h>
#include <readline/history.h>
#include <stdlib.h>
#include "sdb.h"

//by wzy
#include "memory/paddr.h"



static int is_batch_mode = false;

void init_regex();
void init_wp_pool();

void expr_test();

/* We use the `readline' library to provide more flexibility to read from stdin. */
static char* rl_gets() {
  static char *line_read = NULL;

  if (line_read) {
    free(line_read);
    line_read = NULL;
  }

  line_read = readline("(nemu) ");

  if (line_read && *line_read) {
    add_history(line_read);
  }

  return line_read;
}

static int cmd_c(char *args) {
  cpu_exec(-1);
  return 0;
}

// q
static int cmd_q(char *args) {
  nemu_state.state = NEMU_QUIT;
  return -1;
}


static int cmd_si(char *args) ;
static int cmd_info(char *args) ;
static int cmd_help(char *args);
static int cmd_x(char *args);
static int cmd_p(char *args);
static int cmd_w(char *args);
static int cmd_d(char *args);

static struct {
  const char *name;
  const char *description;
  int (*handler) (char *);
} cmd_table [] = {
  { "help", "Display information about all supported commands", cmd_help },
  { "c", "Continue the execution of the program", cmd_c },
  { "q", "Exit NEMU", cmd_q },
  { "si","Step program until it reaches a different source line.",cmd_si},
  {"info","Generic command for showing things about the program being debugged",cmd_info},
  {"x","Examine memory: x/FMT ADDRESS.",cmd_x},
  {"p","Print value of expression EXP",cmd_p},
  {"w","Set a watchpoint for EXPRESSION",cmd_w},
  {"d","Delete all or some watchpoints",cmd_d},

  /* TODO: Add more commands */

};

#define NR_CMD ARRLEN(cmd_table)

static int cmd_help(char *args) {
  /* extract the first argument */
  char *arg = strtok(NULL, " ");
  int i;

  if (arg == NULL) {
    /* no argument given */
    for (i = 0; i < NR_CMD; i ++) {
      printf("%s - %s\n", cmd_table[i].name, cmd_table[i].description);
    }
  }
  else {
    for (i = 0; i < NR_CMD; i ++) {
      if (strcmp(arg, cmd_table[i].name) == 0) {
        printf("%s - %s\n", cmd_table[i].name, cmd_table[i].description);
        return 0;
      }
    }
    printf("Unknown command '%s'\n", arg);
  }
  return 0;
}

static int cmd_si(char *args) {
  //get n
  char *arg = strtok(NULL, " ");
  int n;

  if (arg == NULL) {
    n = 1;
  }
  else {
    n = atoi(arg);
  }

  cpu_exec(n);
  return 0;
}

static struct {
  const char *name;
  const char *description;
  void (*handler) (char *);
} info_cmd_table[] = {
  {"r","List of all registers and their contents, for selected stack frame",isa_reg_display},
  {"w","Status of specified watchpoints (all watchpoints if no argument.",info_watchpoint}
};

#define INFO_CMD ARRLEN(info_cmd_table)

static int cmd_info(char *args) {
  char *arg = strtok(NULL, " ");
  int i;
  if (arg == NULL) {

  }
  else {
    for (i = 0; i<INFO_CMD; i++) {
      if (strcmp(arg,info_cmd_table[i].name) == 0) {
        info_cmd_table[i].handler(args);
        break;
      }
    }

  }

  return 0;
}

static int cmd_x(char *args) {

  char *arg1 = strtok(NULL, " ");
  char *arg2 = strtok(NULL, " ");

  int i;
  int n = atoi(arg1);
  word_t ret;
  paddr_t addr_s;
  sscanf(arg2,"0x%08x",&addr_s);


  for (i = 0;i < n;i++) {
    if (i % 4 == 0) {
      printf("0x%08x:    ",addr_s);
    }
    
    ret =  paddr_read(addr_s,4);
    printf("0x%08x   ",ret);
    addr_s += 4;
    if (i % 4 == 3) {
      printf("\n\r");
    }
  }
  return 0;

}

static int cmd_p(char *args) {
  

  bool success = true;
  uint32_t result;
  
  while(*args == ' ') args++; 

  if (*args == '/') {
    result = expr(args+2,&success);
    if (success) {
      switch (*(args+1))
      {
      case 'x':  printf("0x%x\n",result);break;
      case 'd':  printf("%d\n",result);break;
      case 'u':  printf("%u\n",result);break;
      default:   printf("0x%x\n",result);break;
      }
    }
    else {
      assert(0);
    }
  }

  else {
    result = expr(args,&success);
    if (success) {
      printf("%u\n",result);
    }
    else {
      assert(0);
    }
  }
  return 0;
}


static int cmd_w(char *args) {

  add_watchpoint(args);
  
  return 0;
}


static int cmd_d(char *args){ 

  delete_watchpoint(args);

  return 0;
}

void expr_test() {

  char ch1[65536] = {};
  char ch2[65536] = {};
  char ch_result[100] = {};
  char * space_index  = NULL;
  uint32_t   result_ideal = 0;
  bool  success = true;  
  
  word_t result ;

  //打开文件
  const char *input_path = getenv("NEMU_EXPR_TEST_INPUT");
  if (input_path == NULL || *input_path == '\0') input_path = "input";
  FILE *fp = fopen(input_path, "r");
  assert(fp != NULL);

  while (fgets(ch1,sizeof(ch1),fp)) {      //read one line
    memset(ch_result,0,sizeof(ch_result)); //
    ch1[strlen(ch1)-1] = '\0';             // rm \n
    space_index = strchr(ch1,' ');         // find space
    *space_index  = '\0';                  // cut string
    result_ideal = atoi(strncpy(ch_result,ch1,space_index -ch1)); //
    strcpy (ch2,space_index + 1);

    result = expr(ch2,&success);
    if (success) {
      if (result != result_ideal) {
        Log("exr = %s,result_ideal = %u,result = %u,error\n",ch2,result_ideal,result);
        assert(0);
      }
    }

  }

}




void sdb_set_batch_mode() {
  is_batch_mode = true;
}

void sdb_mainloop() {
  if (is_batch_mode) {
    cmd_c(NULL);
    return;
  }


  for (char *str; (str = rl_gets()) != NULL; ) {
    char *str_end = str + strlen(str);

    /* extract the first token as the command */
    char *cmd = strtok(str, " ");
    if (cmd == NULL) { continue; }

    /* treat the remaining string as the arguments,
     * which may need further parsing
     */
    char *args = cmd + strlen(cmd) + 1;  //cmd后面的字符
    if (args >= str_end) {
      args = NULL;
    }

#ifdef CONFIG_DEVICE
    extern void sdl_clear_event_queue();
    sdl_clear_event_queue();
#endif

    int i;
    for (i = 0; i < NR_CMD; i ++) {
      if (strcmp(cmd, cmd_table[i].name) == 0) {
        if (cmd_table[i].handler(args) < 0) { return; }
        break;
      }
    }

    if (i == NR_CMD) { printf("Unknown command '%s'\n", cmd); }
  }
}

void init_sdb() {
  /* Compile the regular expressions. */
  init_regex();

#if 0
  // Expr test
  expr_test();
#endif

  /* Initialize the watchpoint pool. */
  init_wp_pool();
  
  /* Initialize the breakpoint pool. */
  init_bp_pool();
}
