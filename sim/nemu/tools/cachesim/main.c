#include "common.h"
#include <time.h>
#include <unistd.h>


uint16_t block_width  = 0;
uint16_t block_num_bits = 0;
uint16_t replace_algorim = 0;
uint16_t grounp_num_bits = 0;
uint16_t origin_type = 0;

uint32_t cpu_read(uintptr_t addr, int len,bool is_inst);
void cpu_write(uintptr_t addr, int len, uint32_t data);
uint32_t cpu_uncache_read(uintptr_t addr, int len);
void cpu_uncache_write(uintptr_t addr, int len, uint32_t data);

char *log_file = "./cachesim-log.txt";


void init_mem(void);
void init_cache(void);
void init_log(const char *log_file);
void display_statistic(void);

static uint32_t seed;
static char *tracefile;

static void init_rand(uint32_t seed) {
  //printf("random seed = %u\n", seed);
  srand(seed);
}

static inline uint32_t choose(uint32_t n) { return rand() % n; }

struct _trace {
  uint32_t addr : 32;
  uint8_t len : 3;
  bool is_write : 1;
  bool is_inst : 1;
};

struct trace {
  struct _trace t;
  uint32_t data;
};

static void trace_exec(struct trace *t, bool is_check) {
  if (t->t.is_write) {
    cpu_write(t->t.addr, t->t.len, t->data);
    if (is_check) {
      cpu_uncache_write(t->t.addr, t->t.len, t->data);
    }
  }
  else {
    uint32_t ret = cpu_read(t->t.addr, t->t.len,t->t.is_inst);
    if (is_check) {
      uint32_t ret_uncache = cpu_uncache_read(t->t.addr, t->t.len);
      //if (ret != ret_uncache)
//      log_write("addr = %x, ret = %x, ret_uncache = %x\r\n", t->t.addr, ret, ret_uncache);
      assert(ret == ret_uncache);
    }
  }
}

static void random_trace(void) {
   const int choose_len[] = {1, 2, 4};
   struct trace t;

   int i;
   for (i = 0; i < 1000000; i ++) {
     t.t.len = choose_len[ choose(sizeof(choose_len) / sizeof(choose_len[0])) ] ;
     t.t.addr = choose(MEM_SIZE) & ~(t.t.len - 1);
     t.t.is_write = choose(2);
     if (t.t.is_write) t.data = rand();

     trace_exec(&t, true);
   }
}

static void check_diff(void) {
  uintptr_t addr = 0;
  for (addr = 0; addr < MEM_SIZE; addr += 4) {
    uint32_t ret = cpu_read(addr, 4,0);
    uint32_t ret_uncache = cpu_uncache_read(addr, 4);
    //if (ret != ret_uncache)
    //log_write("addr = %lx, ret = %x, ret_uncache = %x\r\n", addr, ret, ret_uncache);
    assert(ret == ret_uncache);
  }
}

static void parse_args(int argc, char *argv[]) {
  int o;
  bool has_seed = false;
  char *p;
  while ( (o = getopt(argc, argv, "-r:a:w:n:g:o:")) != -1) {
    switch (o) {
      case 'r': seed = strtol(optarg, &p, 0);
                if (!(*optarg != '\0' && *p =='\0')) {
                  printf("invalid seed\n");
                }
                else {
                  has_seed = true;
                }
                break;
      case 1:
                if (tracefile != NULL) printf("too much argument '%s', ignored\n", optarg);
                else tracefile = optarg;
                break;
      case 'w': 
                block_width = strtol(optarg, &p, 0);
                break;
      case 'n': 
                block_num_bits = strtol(optarg, &p, 0);
                break;
      case 'a': 
                replace_algorim = strtol(optarg, &p, 0);
                break;
      case 'g': 
                grounp_num_bits = strtol(optarg, &p, 0);
                break;
      case 'o': 
                origin_type = strtol(optarg, &p, 0);
                break;
      default:
                printf("Usage: %s [-r seed] [-t trace_file]\n", argv[0]);
                assert(0);
    }
  }
  //0x6a26a9
  // 0110 1010 0010 0110 1010 1001

  if (!has_seed) {
    seed = time(0);
  }
  if (block_width == 0) {
    block_width = 2;
  }
  if (block_num_bits == 0) {
    block_num_bits = 4;
  }
  if (replace_algorim == 0) {
    replace_algorim = 0;
  }
  if (grounp_num_bits == 0) {
    grounp_num_bits = 2;
  }
}

void replay_trace(void) {
  if (tracefile == NULL) {
    random_trace();
    check_diff();
    printf("Random test pass!\n");
    return;
  }

  char cmd[80];
  sprintf(cmd, "bzcat %s", tracefile);
  FILE *fp = popen(cmd, "r");
  assert(fp);

  struct trace t;
  while (fread(&t, sizeof(t), 1, fp) == 1) {
    trace_exec(&t, true);
  }

  pclose(fp);
}

void debug() {
    // uintptr_t addr = 0x123450;
    // cpu_write(addr, 4, 0x123456);
    // cpu_uncache_write(addr, 4, 0x123456);
    // uint32_t ret_uncache = cpu_uncache_read(addr, 4);
    // uint32_t a = cpu_read(addr, 4);
    // // log_write("a = %x\r\n",a);
    // // log_write("ret_uncache = %x\r\n",ret_uncache);
    // assert(a == ret_uncache);

}

int main(int argc, char *argv[]) {
  parse_args(argc, argv);
  init_log(log_file);
  init_rand(seed);
  init_mem();
  init_cache();
  //debug();
  replay_trace();

  display_statistic();

  return 0;
}
