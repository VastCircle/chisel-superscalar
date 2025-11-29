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

/* We use the POSIX regex functions to process regular expressions.
 * Type 'man regex' for more information about POSIX regex functions.
 */
#include <regex.h>
#include <memory/paddr.h>


enum {
  TK_NOTYPE = 256,   //空格
  TK_EQ,             //==
  TK_NU,             //number
  TK_NOTEQ,          //n
  TK_AND,
  TK_DEREF,
  TK_NG,
  TK_HNU,//16进制

  /* TODO: Add more token types */

};

static struct rule {
  const char *regex;
  int token_type;
} rules[] = {

  /* TODO: Add more rules.
   * Pay attention to the precedence level of different rules.
   */

  {" +"      , TK_NOTYPE},    // spaces
  {"\\+"     , '+'      },    // plus
  {"-"       , '-'      },    // minus
  {"\\*"     , '*'      },    // times
  {"/"       , '/'      },    // divide
  {"\\("     ,'('       },    // left parenthesis
  {"\\)"     ,')'       },    // right parenthesis
  {"=="      , TK_EQ    },    // equal
  {"0[xX][0-9a-fA-F]+", TK_HNU   },    // hexadecimal 一定要先进行判断
  {"[0-9]+"  , TK_NU    },    // number
  {"!="      , TK_NOTEQ },    // notequal
  {"&&"      , TK_AND   },    // and
  {"\\$\\w+" ,'$'       }     // regval



};

#define NR_REGEX ARRLEN(rules)

static regex_t re[NR_REGEX] = {};  //用于存放编译后的正则表达式

/* Rules are used for many times.
 * Therefore we compile them only once before any usage.
 */
void init_regex() {
  int i;
  char error_msg[128];
  int ret;

  for (i = 0; i < NR_REGEX; i ++) {
    ret = regcomp(&re[i], rules[i].regex, REG_EXTENDED); //编译正则表达式
    if (ret != 0) {
      regerror(ret, &re[i], error_msg, 128);
      panic("regex compilation failed: %s\n%s", error_msg, rules[i].regex);
    }
  }
}

typedef struct token {
  int type;
  char str[32];
} Token;

static Token tokens[65535] __attribute__((used)) = {}; //即使变量没用，也不要进行优化
static int nr_token __attribute__((used))  = 0;

static bool make_token(char *e) {
  int position = 0;
  int i;
  regmatch_t pmatch;

  nr_token = 0;
  memset(tokens,0,sizeof(tokens));

  while (e[position] != '\0') {
    /* Try all rules one by one. */
    for (i = 0; i < NR_REGEX; i ++) {
      if (regexec(&re[i], e + position, 1, &pmatch, 0) == 0 && pmatch.rm_so == 0) {
        char *substr_start = e + position;
        int substr_len = pmatch.rm_eo; //结束位置

#ifdef LOG
        Log("match rules[%d] = \"%s\" at position %d with len %d: %.*s",
            i, rules[i].regex, position, substr_len, substr_len, substr_start);
#endif

        position += substr_len;

        /* TODO: Now a new token is recognized with rules[i]. Add codes
         * to record the token in the array `tokens'. For certain types
         * of tokens, some extra actions should be performed.
         */

        //如果不为空格的话,进行储存
        if (rules[i].token_type != TK_NOTYPE) {
          tokens[nr_token].type = rules[i].token_type;
        }
        else {
          nr_token--; //保证空格不进行储存
        }

        switch (rules[i].token_type) {  //类型
          case( TK_NOTYPE ):      ;break;
          case( '+'       ):      ;break;
          case( '-'       ):      ;break;
          case( '*'       ):      ;break;
          case( '/'       ):      ;break;
          case( '('       ):      ;break;
          case( ')'       ):      ;break;
          case( TK_EQ     ):      ;break;
          case( TK_AND    ):      ;break;
          case( TK_NU     ):strncpy(tokens[nr_token].str,substr_start,substr_len); break;//字符串截取
          case( TK_NOTEQ  ):      ;break;
          case( TK_HNU    ):strncpy(tokens[nr_token].str,substr_start+2,substr_len-2); break;//字符串截取
          case( '$'       ):strncpy(tokens[nr_token].str,substr_start+1,substr_len-1); break;

          default: TODO();
        }
        
        nr_token = (nr_token + 1) % 65535;

        break;
      }
    }

    if (i == NR_REGEX) {
      printf("no match at position %d\n%s\n%*.s^\n", position, e, position, "");
      return false;
    }
  }

  return true;
}


//检查括号是否匹配
static bool check_parentheses(uint32_t p,uint32_t q) {
  int i;
  int num = 0;
  if (tokens[p].type == '(' && tokens[q].type == ')') { //如果存在左右括号
    for (i = p + 1; i < q; i++) {
      if (tokens[i].type == '(') {
        num++;
      }
      else if (tokens[i].type == ')') {
        num--;
      }

      if (num < 0) { //右括号比左括号多
        return false;
      }
    }
    if (num == 0) {
      return true;
    }
    else {
      return false;
    }

  }
  else {
    return false;
  }
}

//从左往右找，如果找到了乘法，还得继续往右找，确保右边没有加法
//从右往左找,如果找到了符合要求的就进行替代，替代到最后一定是满足要求的
//找到主运算符
typedef struct op_t {
  uint32_t index;
  uint32_t value;
} op_t;


//找到主运算符
//括号里的排除
//括号外的优先级最低的,越右边的为主运算符
static op_t check_mainop(uint32_t p,uint32_t q) {
  int i;
  int num = 0;
  op_t op;
  int pty = 0;
  int now_pty =   0;
  int now_index = 0;


  for (i = p; i < q;i++) {
    if (tokens[i].type == '(') {
      num++;
      continue;
    }
    else if (tokens[i].type == ')') {
      num--;
      continue;
    }
    else {
      //在括号外
      if (num == 0) {
        //优先级判断 ,从高到低，数字从小到大
        switch(tokens[i].type) {
          case TK_NG   : case TK_DEREF: pty = 2; break;
          case '*'     : case '/'     : pty = 3; break;
          case '+'     : case '-'     : pty = 4; break; 
          case TK_NOTEQ: case TK_EQ   : pty = 7; break;
          case TK_AND  :                pty = 11;break;
          default      :                pty = 0; break;
        }

        if (now_pty <= pty) { //如果现在运算符的优先级高或一致,进行替换
          now_pty = pty;
          now_index = i;
        }
      }
    }
  }
  op.index = now_index;
  op.value = tokens[now_index].type;

  return op;
}


static int eval(uint32_t p,uint32_t q) { 
  op_t op;
  int   val1,val2;
  int   buff;
  bool success = true;
  if (p > q) {
    assert(0);
  }
  else if (p == q) {
    switch(tokens[q].type) {
      case '$'   :  buff = isa_reg_str2val(tokens[q].str,&success); break;
      case TK_NU :  sscanf(tokens[q].str,"%d",&buff); break;
      case TK_HNU:  sscanf(tokens[q].str,"%x",&buff); break;
      default    : assert(0); break;
    }
      if (success) {
        return buff;
      }
      else assert(0);
  }

  else if (check_parentheses(p, q) == true) {//表达式是否被一对匹配的括号包围
    return eval(p + 1, q - 1);
  }

  //read mem
  else if (tokens[p].type  == TK_DEREF) {  //最开头是*
   if (check_parentheses(p + 1,q) == true) {
      return  paddr_read(eval(p + 2, q - 1),4) ;
    }
    else { // *(1+2)+ (1+3) 无需处理  *0x80000000  要处理
      if (p + 1 == q) { //单个数据 
        return paddr_read(eval(p+1, q),4);
      }
      else {
      }
    }
  }
  else if (tokens[p].type == TK_NG) { //最开头是负数
    if (check_parentheses(p + 1,q) == true) {
      return -eval(p + 2,q - 1);
    }
    else {
      if (p + 1 == q) {
        return - eval(p+1,q);
      }
    }
  }

  op = check_mainop(p,q);
  val1 = eval(p, op.index - 1);
  val2 = eval(op.index + 1, q);

  switch (op.value) {
    case '+' : return val1 + val2;
    case '-' : return val1 - val2;
    case '*' : return val1 * val2;
    case '/' : return val1 / val2;
    case TK_EQ: return val1 == val2;
    case TK_NOTEQ: return val1 != val2;
    case TK_AND: return val1 && val2;
    default: assert(0);
  }
    assert(0);
}

word_t expr(char *e, bool *success) {

  int i;

  if (!make_token(e)) { //语法分析
    *success = false;
    return 0;
  }

  *success  = true;

  //开头的符号为负数或者解引用
  if (tokens[0].type == '*') {
    tokens[0].type = TK_DEREF;
  }
  else if (tokens[0].type == '-') {
    tokens[0].type = TK_NG;
  }

  for (i = 1; i < nr_token; i++) {
    //解引用判断
    if (tokens[i].type == '*' && (tokens[i-1].type == '+'      || 
                                  tokens[i-1].type == '-'      ||
                                  tokens[i-1].type == '*'      ||
                                  tokens[i-1].type == '/'      || 
                                  tokens[i-1].type == '('      ||
                                  tokens[i-1].type == TK_EQ    || 
                                  tokens[i-1].type == TK_NOTEQ ||
                                  tokens[i-1].type == TK_AND   ))
      tokens[i].type  = TK_DEREF;
    //负数判断
    else  if (tokens[i].type == '-' && (tokens[i-1].type == '+'      || 
                                        tokens[i-1].type == '-'      ||
                                        tokens[i-1].type == '*'      ||
                                        tokens[i-1].type == '/'      || 
                                        tokens[i-1].type == '('      ||
                                        tokens[i-1].type == TK_EQ    || 
                                        tokens[i-1].type == TK_NOTEQ ||
                                        tokens[i-1].type == TK_AND  ))
      tokens[i].type = TK_NG;
  }

  return (word_t)eval(0,nr_token-1);



  /* TODO: Insert codes to evaluate the expression. */
  TODO();

  return 0;
}
