#include "utils.h" 
#include "common.h"
#include "elf.h"
#include "isa.h"
#include "debug.h"
#include "../local-include/csr.h"

#define IRING_BUF_LENGTH   10

char iringbuf[IRING_BUF_LENGTH][100];
int   iringbuf_p = 0;

FILE *trace_fp = NULL;

struct _trace {
  uint32_t addr : 32;
  uint8_t len : 3;
  bool is_write : 1;
  bool is_inst :1;
};

struct trace {
  struct _trace t;
  uint32_t data;
} trace;


void init_trace(const char *trace_file) {
  if (trace_file != NULL) {
    FILE *fp = fopen(trace_file, "wb");
    Assert(fp, "Can not open '%s'", trace_file);
    trace_fp = fp;
  }
  Log("Log is written to %s", trace_file ? trace_file : "stdout");
}

void get_trace_val(vaddr_t addr, int len, word_t data, bool is_write,bool is_inst) {
  trace.t.addr = addr;
  trace.t.len = len;
  trace.t.is_write = is_write;
  trace.t.is_inst = is_inst;
  trace.data = data;
  fwrite(&trace, sizeof(trace), 1, trace_fp);
}


void add_iringbuf(char *log) {

  strcpy(iringbuf[iringbuf_p],log);
  iringbuf_p = (iringbuf_p + 1) % IRING_BUF_LENGTH;

}

void printf_itrace(void) {
  int i;
    for (i = 0;i < IRING_BUF_LENGTH ;i ++) {
      if (i == (iringbuf_p + IRING_BUF_LENGTH - 1) % IRING_BUF_LENGTH ) {
        printf("-->%s\n",iringbuf[i]);
      }
      else 
        printf("%s\n",iringbuf[i]);
    }
}

 /* --------------------------------mtrace ------------------ */
 
// void printf_mtrace(paddr_t addr,int len,word_t data,int wr) {
//   char buff[40];
//   char *p = buff;
//   uint8_t *data_p = (uint8_t *)&data + len - 1;
//   p += snprintf(p,sizeof(buff),FMT_WORD ":", addr);

//   int i;
  
//   for (i = len - 1; i >= 0;i--) {
//     p += snprintf(p, 4, " %02x",(*data_p));
//     data_p--;
//   }
//   int ilen_max = MUXDEF(CONFIG_ISA_x86, 8, 4);
//   int space_len = ilen_max - len;
//   if (space_len < 0) space_len = 0;
//   space_len = space_len * 3 + 1;
//   memset(p,' ', space_len);
//   p += space_len;

//   p += snprintf(p,3," %01d",len);
//   if (wr == 0) {
//     p += snprintf(p, 6, "  Mr");
//   }
//   else  {
//     p += snprintf(p, 6, "  Mw");
//   }
//     *p = '\0';
//     printf("%s\n",buff);

// }

 void printf_mtrace(paddr_t addr,int len,word_t data,int wr) {
   char buff[100];
   char buff_log[100];
   paddr_t addr_al = addr & ~0x03;
   char *p = buff;
   char *log_p = buff_log;
//   uint8_t *data_p = (uint8_t *)&data + len - 1;
   uint8_t *data_p = (uint8_t *)&data;

   //p += snprintf(p,sizeof(buff),FMT_WORD ":", Itrace.pc);
   p += snprintf(p,sizeof(buff),FMT_WORD  "  ", addr_al);
   p += snprintf(p,sizeof(buff),FMT_WORD  "  ", addr);
   log_p += snprintf(log_p,sizeof(buff_log),FMT_WORD  "  ", addr_al);
   log_p += snprintf(log_p,sizeof(buff_log),FMT_WORD  "  ", addr);

   int len_t = len;
   int i;

   for (i = 0;i < 4;i++) {
      if (addr_al >= addr && len_t) {
        len_t--;
        p += snprintf(p, sizeof(buff) - (p - buff), ANSI_FMT(" %02x",ANSI_FG_BLUE),(*data_p));
        log_p += snprintf(log_p, sizeof(buff_log) - (log_p - buff_log)," %02x",(*data_p));
      }

      else  {
        log_p += snprintf(log_p, sizeof(buff_log) - (log_p - buff_log)," %02x",(*data_p));
        p += snprintf(p, sizeof(buff) - (p - buff), " %02x",(*data_p));
      }
      addr_al++;
      data_p++;
   }

   //int ilen_max = MUXDEF(CONFIG_ISA_x86, 8, 4);

   log_p += snprintf(log_p,3," %01d",len);
   p += snprintf(p,3," %01d",len);
   if (wr == 0) {
     p += snprintf(p, sizeof(buff) - (p - buff),ANSI_FMT( "  Mr",ANSI_FG_GREEN));
     log_p += snprintf(log_p, sizeof(buff_log) - (log_p - buff_log),"  Mr");
   }
   else  {
     log_p += snprintf(log_p, sizeof(buff_log) - (log_p - buff_log),"  Mw");
     p += snprintf(p, sizeof(buff) - (p - buff),ANSI_FMT( "  Mw",ANSI_FG_RED));
   }
     *p = '\0';
     *log_p = '\0';

    printf("%s\n",buff);
    log_write("%s\n",buff_log);

 }

// //按内存的形式输出,小端
//  void printf_mtrace(paddr_t addr,int len,word_t data,int wr) {
//    char buff[100];
//    paddr_t addr_al = addr & ~0x03;
//    char *p = buff;
// //   uint8_t *data_p = (uint8_t *)&data + len - 1;
//    uint8_t *data_p = (uint8_t *)&data;

// //   p += snprintf(p,sizeof(buff),FMT_WORD ":", Itrace.pc);
//    p += snprintf(p,sizeof(buff),FMT_WORD, addr_al);
//    int len_t = len;
//    int i;

//    for (i = 0;i < 4;i++) {
//       if (addr_al >= addr && len_t) {
//         len_t--;
//         p += snprintf(p, sizeof(buff) - (p - buff), ANSI_FMT(" %02x",ANSI_FG_BLUE),(*data_p));
//       }

//       else  {
//         p += snprintf(p, sizeof(buff) - (p - buff), " %02x",(*data_p));
//       }
//       addr_al++;
//       data_p++;
//    }

//   //  for (i = 4 - 1; i >= 0;i--) {
//   //    if (len -- && ) 
//   //    p += snprintf(p, 4, " %02x",(*data_p));
//   //    data_p--;
//   //  }

// //   int ilen_max = MUXDEF(CONFIG_ISA_x86, 8, 4);
//   //  int space_len = ilen_max - len;
//   //  if (space_len < 0) space_len = 0;
// //   space_len = space_len * 3 + 1;
//   //  memset(p,' ', space_len);
//   //  p += space_len;

//    p += snprintf(p,3," %01d",len);
//    if (wr == 0) {
//      p += snprintf(p, sizeof(buff) - (p - buff),ANSI_FMT( "  Mr",ANSI_FG_GREEN));
//    }
//    else  {
//      p += snprintf(p, sizeof(buff) - (p - buff),ANSI_FMT( "  Mw",ANSI_FG_RED));
//    }
//      *p = '\0';

//      printf("%s\n",buff);

//  }

/* --------------------------------ftrace ------------------ */

#define MAX_ELF_FILES 4  // 支持最多4个ELF文件

typedef struct {
    Elf32_Sym *syms;
    char *strtab;
    long syms_len;
    vaddr_t base_addr;  // 文件的基地址
    char *name;         // 文件名
    bool active;        // 是否已加载
} elf_info_t;

static elf_info_t elf_files[MAX_ELF_FILES];
static int elf_count = 0;

// 加载单个ELF文件的符号表
static bool load_elf_symbols(const char *elf_file, elf_info_t *elf_info) {
    FILE *fd;
    Elf32_Ehdr ehdr;
    Elf32_Shdr *shdrs = NULL;
    char *shstrtab = NULL;

    if (elf_file == NULL) {
        Log("No elf file specified");
        return false;
    }

    /* open file */
    fd = fopen(elf_file, "rb");
    if (!fd) {
        Log("Can not open '%s'", elf_file);
        return false;
    }

    /* read elf header */
    if (fread(&ehdr, sizeof(ehdr), 1, fd) == 0) {
        Log("Failed to read ELF header from '%s'", elf_file);
        fclose(fd);
        return false;
    }

    shdrs = (Elf32_Shdr *)malloc(sizeof(Elf32_Shdr) * ehdr.e_shnum);
    if (!shdrs) {
        Log("malloc() failed for section headers");
        fclose(fd);
        return false;
    }

    /* read section table */
    if (fseek(fd, ehdr.e_shoff, SEEK_SET) != 0 || 
        fread(shdrs, sizeof(Elf32_Shdr) * ehdr.e_shnum, 1, fd) == 0) {
        Log("Failed to read section table from '%s'", elf_file);
        free(shdrs);
        fclose(fd);
        return false;
    }

    /* read shstrtab */
    if (fseek(fd, shdrs[ehdr.e_shstrndx].sh_offset, SEEK_SET) != 0) {
        Log("Failed to seek to shstrtab in '%s'", elf_file);
        free(shdrs);
        fclose(fd);
        return false;
    }
    
    shstrtab = (char *)malloc(shdrs[ehdr.e_shstrndx].sh_size);
    if (!shstrtab || fread(shstrtab, shdrs[ehdr.e_shstrndx].sh_size, 1, fd) == 0) {
        Log("Failed to read shstrtab from '%s'", elf_file);
        free(shdrs);
        free(shstrtab);
        fclose(fd);
        return false;
    }

    // 查找符号表和字符串表
    for (int i = 0; i < ehdr.e_shnum; i++) {
        if (shdrs[i].sh_type == SHT_SYMTAB) {
            elf_info->syms_len = shdrs[i].sh_size;
            
            /* read syms */
            elf_info->syms = (Elf32_Sym *)malloc(shdrs[i].sh_size);
            if (!elf_info->syms) {
                Log("malloc() failed for symbols");
                break;
            }
            
            if (fseek(fd, shdrs[i].sh_offset, SEEK_SET) != 0 ||
                fread(elf_info->syms, shdrs[i].sh_size, 1, fd) == 0) {
                Log("Failed to read symbols from '%s'", elf_file);
                free(elf_info->syms);
                elf_info->syms = NULL;
                break;
            }

            // 查找对应的字符串表
            for (int j = 0; j < ehdr.e_shnum; j++) {
                if (shdrs[j].sh_type == SHT_STRTAB && 
                    strncmp(".strtab", shstrtab + shdrs[j].sh_name, 7) == 0) {
                    
                    elf_info->strtab = (char *)malloc(shdrs[j].sh_size);
                    if (!elf_info->strtab) {
                        Log("malloc() failed for string table");
                        break;
                    }
                    
                    if (fseek(fd, shdrs[j].sh_offset, SEEK_SET) != 0 ||
                        fread(elf_info->strtab, shdrs[j].sh_size, 1, fd) == 0) {
                        Log("Failed to read string table from '%s'", elf_file);
                        free(elf_info->strtab);
                        elf_info->strtab = NULL;
                        break;
                    }
                    break;
                }
            }
            break;
        }
    }

    free(shdrs);
    free(shstrtab);
    fclose(fd);

    if (elf_info->syms && elf_info->strtab) {
        // 复制文件名
        elf_info->name = strdup(elf_file);
        elf_info->active = true;
        Log("Successfully loaded symbols from '%s' (%ld symbols)", 
            elf_file, elf_info->syms_len / sizeof(Elf32_Sym));
        return true;
    } else {
        Log("Failed to load complete symbol information from '%s'", elf_file);
        if (elf_info->syms) free(elf_info->syms);
        if (elf_info->strtab) free(elf_info->strtab);
        return false;
    }
}

void init_elf(char *elf_file) {
    if (elf_count >= MAX_ELF_FILES) {
        Log("Maximum number of ELF files (%d) reached", MAX_ELF_FILES);
        return;
    }

    if (load_elf_symbols(elf_file, &elf_files[elf_count])) {
        elf_files[elf_count].base_addr = 0;  // 默认基地址为0
        elf_count++;
    }
}

// 添加新的函数来加载多个ELF文件
void add_elf_file(const char *elf_file, vaddr_t base_addr) {
    if (elf_count >= MAX_ELF_FILES) {
        Log("Maximum number of ELF files (%d) reached", MAX_ELF_FILES);
        return;
    }

    if (load_elf_symbols(elf_file, &elf_files[elf_count])) {
        elf_files[elf_count].base_addr = base_addr;
        elf_count++;
        Log("Added ELF file '%s' with base address 0x%08x", elf_file, base_addr);
    }
}

// 查找包含指定地址的符号
static bool find_symbol_by_addr(vaddr_t addr, Elf32_Sym **sym, char **name, elf_info_t **elf_info) {
    for (int file_idx = 0; file_idx < elf_count; file_idx++) {
        if (!elf_files[file_idx].active) continue;
        
        elf_info_t *elf = &elf_files[file_idx];
        int sym_count = elf->syms_len / sizeof(Elf32_Sym);
        
        for (int i = 0; i < sym_count; i++) {
            if (ELF32_ST_TYPE(elf->syms[i].st_info) == STT_FUNC) {
                vaddr_t func_start = elf->syms[i].st_value + elf->base_addr;
                vaddr_t func_end = func_start + elf->syms[i].st_size;
                
                if (addr >= func_start && addr < func_end) {
                    *sym = &elf->syms[i];
                    *name = elf->strtab + elf->syms[i].st_name;
                    *elf_info = elf;
                    return true;
                }
            }
        }
    }
    return false;
}

void free_ftrace(void) {
    for (int i = 0; i < elf_count; i++) {
        if (elf_files[i].active) {
            free(elf_files[i].syms);
            free(elf_files[i].strtab);
            free(elf_files[i].name);
            elf_files[i].active = false;
        }
    }
    elf_count = 0;
}


typedef struct pc_buff {
  vaddr_t pc;    //现在的pc值
  vaddr_t snpc;  //静态的下一条pc值
  vaddr_t dnpc;  //动态的下一条pc值
}pc_buff_t;


//输出call的节点是在下一条指令为call指令输出
//输出ret类似,也是在下一条指令
void printf_ftrace(vaddr_t pc) {
  static int space_length = 1;
  static int pc_buff_p = 0;
  static pc_buff_t pc_buff[12];

  Elf32_Sym *call_sym = NULL, *ret_sym = NULL;
  char *call_name = NULL, *ret_name = NULL;
  elf_info_t *call_elf = NULL, *ret_elf = NULL;

  // 检查下一条指令地址是否是函数入口（call检测）
  if (find_symbol_by_addr(cpu.pc, &call_sym, &call_name, &call_elf)) {
    // 确保这是函数的开始地址
    if (cpu.pc == call_sym->st_value + call_elf->base_addr) {
      // 保存返回地址信息
      pc_buff[pc_buff_p].snpc = pc + 4; // 保存下一条指令
      pc_buff[pc_buff_p].dnpc = cpu.pc; // 保存跳转目标
      pc_buff[pc_buff_p].pc = pc;       // 保存当前指令
      pc_buff_p = (pc_buff_p + 1) % 12;

      printf(FMT_WORD ":", pc);
      log_write(FMT_WORD ":", pc);
      for (int x = 0; x < space_length; x++) {
        printf(" ");
        log_write(" ");
      }

      space_length += 1;
      printf("call [%s@0x%8x] (%s)\n", call_name, cpu.pc, call_elf->name);
      log_write("call [%s@0x%8x] (%s)\n", call_name, cpu.pc, call_elf->name);
    }
  }

  // 检查是否是函数返回（ret检测）
  if (find_symbol_by_addr(pc, &ret_sym, &ret_name, &ret_elf)) {
    vaddr_t func_start = ret_sym->st_value + ret_elf->base_addr;
    vaddr_t func_end = func_start + ret_sym->st_size;
    
    // 当前指令在函数内，下一条指令不在函数内
    if (pc >= func_start && pc < func_end && 
        (cpu.pc < func_start || cpu.pc >= func_end)) {
      
      // 检查是否有保存的返回地址
      bool is_return = false;
      int return_index = -1;
      
      for (int x = pc_buff_p - 1; x >= 0; x--) {
        if (pc_buff[x].snpc == cpu.pc) {
          is_return = true;
          return_index = x;
          break;
        }
      }
      
      if (is_return) {
        // 处理可能的多层返回（尾调用等）
        do {
          // 查找当前返回的函数
          Elf32_Sym *current_ret_sym = NULL;
          char *current_ret_name = NULL;
          elf_info_t *current_ret_elf = NULL;
          
          if (find_symbol_by_addr(pc_buff[pc_buff_p - 1].dnpc, 
                                 &current_ret_sym, &current_ret_name, &current_ret_elf)) {
            pc_buff_p--;
            printf(FMT_WORD ":", pc);
            log_write(FMT_WORD ":", pc);
            for (int a = 0; a < space_length; a++) {
              printf(" ");
              log_write(" ");
            }
            space_length -= 1;
            printf("ret [%s] (%s)\n", current_ret_name, current_ret_elf->name);
            log_write("ret [%s] (%s)\n", current_ret_name, current_ret_elf->name);
          } else {
            // 如果找不到符号，至少要减少空格层次
            pc_buff_p--;
            space_length -= 1;
            break;
          }
        } while (pc_buff_p > return_index);
      }
    }
  }
}

#ifdef CONFIG_DTRACE
void dtrace_init() {
}


// 设备过滤器配置
typedef struct {
    const char* region_name;
    bool enabled;
} dtrace_filter_t;

static dtrace_filter_t dtrace_filters[] = {
    {"CLINT", true},
    {"PLIC", true},
    {"UART", false},
    {"VGA", false},
    {"KEYBOARD", false},
    {"RTC", true},
    {"TIMER", true},
    {"SD", false},
    {"SPI", false},
    {"DRAM", false},
    {"Unknown", false},
    {NULL, false}  // 结束标记
};

// 检查是否应该trace该设备
static bool should_trace_device(const char* region) {
    for (int i = 0; dtrace_filters[i].region_name != NULL; i++) {
        if (strcmp(region, dtrace_filters[i].region_name) == 0) {
            return dtrace_filters[i].enabled;
        }
    }
    return false;  // 默认不trace未知设备
}

// // 设置设备trace状态
// void dtrace_set_device(const char* device, bool enabled) {
//     for (int i = 0; dtrace_filters[i].region_name != NULL; i++) {
//         if (strcmp(device, dtrace_filters[i].region_name) == 0) {
//             dtrace_filters[i].enabled = enabled;
//             printf("DTRACE: %s %s\n", device, enabled ? "enabled" : "disabled");
//             return;
//         }
//     }
//     printf("DTRACE: Unknown device '%s'\n", device);
// }

// 显示当前过滤器状态
void dtrace_show_filters(void) {
    printf("DTRACE Device Filters:\n");
    for (int i = 0; dtrace_filters[i].region_name != NULL; i++) {
        printf("  %-10s: %s\n", dtrace_filters[i].region_name, 
               dtrace_filters[i].enabled ? "ON" : "OFF");
    }
}


typedef struct {
    paddr_t addr;
    int len;
    word_t data;
    const char *name;
    int wr;
    vaddr_t pc;           // 触发访问的指令PC
    word_t priv;          // 当前特权级
    bool is_mmio;         // 是否为MMIO访问
    bool is_cached;       // 是否为缓存访问
    const char *region;   // 内存区域描述
} dtrace_info_t;

// 获取内存区域k描述
static const char* get_memory_region(paddr_t addr) {
    if (addr >= 0x02000000 && addr < 0x10000000) {
        return "CLINT";
    }
    else if (addr >= 0x10000000 && addr < 0x12000000) {
        return "UART";
    }
    else {
      return  "Unknown";
    }

    // } else if (addr >= 0x30000000 && addr < 0x40000000) {
    //     return "ChipLink";
    // } else if (addr >= 0x80000000 && addr < 0x88000000) {
    //     return "DRAM";
    // } else if (addr >= 0xa0000000 && addr < 0xa0010000) {
    //     return "UART";
    // } else if (addr >= 0xa0001000 && addr < 0xa0002000) {
    //     return "VGA";
    // } else if (addr >= 0xa0003000 && addr < 0xa0004000) {
    //     return "KEYBOARD";
    // } else if (addr >= 0xa0004000 && addr < 0xa0005000) {
    //     return "RTC";
    // } else if (addr >= 0xa0005000 && addr < 0xa0006000) {
    //     return "TIMER";
    // } else if (addr >= 0xa1000000 && addr < 0xa2000000) {
    //     return "SD";
    // } else if (addr >= 0xa3000000 && addr < 0xa4000000) {
    //     return "SPI";
    // } else {
    //     return "Unknown";
    // }
}

// 检查是否为MMIO访问
static bool is_mmio_access(paddr_t addr) {
    return strcmp(get_memory_region(addr), "DRAM") != 0 && 
           strcmp(get_memory_region(addr), "Unknown") != 0;
}

// 格式化数据显示
static void format_data_bytes(char *buf, size_t buf_size, word_t data, int len, paddr_t addr) {
    char *p = buf;
    paddr_t addr_al = addr & ~0x03;  // 4字节对齐地址
    uint8_t *data_p = (uint8_t *)&data;
    
    // 显示4字节对齐的数据，突出显示实际访问的字节
    p += snprintf(p, buf_size - (p - buf), "[");
    
    for (int i = 0; i < 4; i++) {
        if (addr_al + i >= addr && addr_al + i < addr + len) {
            // 高亮显示实际访问的字节
            p += snprintf(p, buf_size - (p - buf), 
                         ANSI_FMT("%02x", ANSI_FG_YELLOW), data_p[i]);
        } else {
            // 普通显示其他字节
            p += snprintf(p, buf_size - (p - buf), "%02x", data_p[i]);
        }
        
        if (i < 3) {
            p += snprintf(p, buf_size - (p - buf), " ");
        }
    }
    
    p += snprintf(p, buf_size - (p - buf), "]");
}

// 获取访问类型描述
static const char* get_access_type_desc(int len, bool is_write) {
    if (is_write) {
        switch(len) {
            case 1: return "STORE.B";
            case 2: return "STORE.H";
            case 4: return "STORE.W";
            case 8: return "STORE.D";
            default: return "STORE";
        }
    } else {
        switch(len) {
            case 1: return "LOAD.B";
            case 2: return "LOAD.H";
            case 4: return "LOAD.W";
            case 8: return "LOAD.D";
            default: return "LOAD";
        }
    }
}

// 获取特权级描述
static const char* get_priv_desc(word_t priv) {
    switch(priv) {
        case PRIV_M: return "M";
        case PRIV_S: return "S";
        case PRIV_U: return "U";
        default: return "?";
    }
}

void printf_dtrace(paddr_t addr, int len, word_t data, const char *name, int wr) {
    char buff[512];
    char data_str[64];
    char *p = buff;
    const char *region = get_memory_region(addr);
    if (!should_trace_device(region)) {
        // 如果不需要trace该设备，直接返回
        return;
    }
    
    // 填充dtrace信息结构
    dtrace_info_t info = {
        .addr = addr,
        .len = len,
        .data = data,
        .name = name ? name : "Unknown",
        .wr = wr,
        .pc = cpu.pc,
        .priv = cpu.priv,
        .is_mmio = is_mmio_access(addr),
        .region = get_memory_region(addr)
    };

    
    // 格式化数据字节
    format_data_bytes(data_str, sizeof(data_str), data, len, addr);
    
    // 构建输出字符串
    p += snprintf(p, sizeof(buff) - (p - buff), 
                 "[" ANSI_FMT("DTRACE", ANSI_FG_CYAN) "] ");
    
    // 时间戳和PC
    p += snprintf(p, sizeof(buff) - (p - buff), 
                 "[%08x] PC=" FMT_WORD " ", 
                 (uint32_t)cpu.instret, info.pc);
    
    // 特权级
    p += snprintf(p, sizeof(buff) - (p - buff), 
                 "PRIV=%s ", get_priv_desc(info.priv));
    
    // 设备名称和区域
    if (info.is_mmio) {
        p += snprintf(p, sizeof(buff) - (p - buff), 
                     ANSI_FMT("%-12s", ANSI_FG_MAGENTA), info.name);
        p += snprintf(p, sizeof(buff) - (p - buff), 
                     " (" ANSI_FMT("%-8s", ANSI_FG_BLUE) ") ", info.region);
    } else {
        p += snprintf(p, sizeof(buff) - (p - buff), 
                     "%-12s (%-8s) ", info.name, info.region);
    }
    
    // 访问类型
    const char* access_desc = get_access_type_desc(len, wr);
    if (wr) {
        p += snprintf(p, sizeof(buff) - (p - buff), 
                     ANSI_FMT("%-8s", ANSI_FG_RED), access_desc);
    } else {
        p += snprintf(p, sizeof(buff) - (p - buff), 
                     ANSI_FMT("%-8s", ANSI_FG_GREEN), access_desc);
    }
    
    // 地址信息
    paddr_t addr_al = addr & ~0x03;
    p += snprintf(p, sizeof(buff) - (p - buff), 
                 " @" FMT_WORD, addr);
    
    // 如果不是4字节对齐，显示对齐地址
    if (addr != addr_al) {
        p += snprintf(p, sizeof(buff) - (p - buff), 
                     " (align:" FMT_WORD ")", addr_al);
    }
    
    // 数据内容
    p += snprintf(p, sizeof(buff) - (p - buff), " %s", data_str);
    
    // 数据值（十进制和十六进制）
    if (len <= 4) {
        uint32_t masked_data = data & ((1ULL << (len * 8)) - 1);
        p += snprintf(p, sizeof(buff) - (p - buff), 
                     " = 0x%0*x (%u)", len * 2, masked_data, masked_data);
    }
    
    // 特殊MMIO寄存器解析
    if (info.is_mmio) {
        p += snprintf(p, sizeof(buff) - (p - buff), "\n");
        p += snprintf(p, sizeof(buff) - (p - buff), 
                     "    " ANSI_FMT("MMIO Info:", ANSI_FG_YELLOW));
        
        // 根据地址范围提供更详细的信息
        if (strstr(info.region, "UART") != NULL) {
            switch(addr & 0xFFF) {
                case 0x00: p += snprintf(p, sizeof(buff) - (p - buff), " UART_DATA"); break;
                case 0x04: p += snprintf(p, sizeof(buff) - (p - buff), " UART_STATUS"); break;
                case 0x08: p += snprintf(p, sizeof(buff) - (p - buff), " UART_CTRL"); break;
                default: p += snprintf(p, sizeof(buff) - (p - buff), " UART_REG[0x%x]", addr & 0xFFF); break;
            }
        } else if (strstr(info.region, "VGA") != NULL) {
            p += snprintf(p, sizeof(buff) - (p - buff), " VGA_MEM[0x%x]", addr & 0xFFF);
        } else if (strstr(info.region, "TIMER") != NULL) {
            switch(addr & 0xFFF) {
                case 0x00: p += snprintf(p, sizeof(buff) - (p - buff), " TIMER_VALUE"); break;
                case 0x04: p += snprintf(p, sizeof(buff) - (p - buff), " TIMER_CTRL"); break;
                default: p += snprintf(p, sizeof(buff) - (p - buff), " TIMER_REG[0x%x]", addr & 0xFFF); break;
            }
        } else {
            p += snprintf(p, sizeof(buff) - (p - buff), " REG[0x%x]", addr & 0xFFF);
        }
        
        // 显示访问模式
        if (cpu.priv != PRIV_M && info.is_mmio) {
            p += snprintf(p, sizeof(buff) - (p - buff), 
                         " " ANSI_FMT("(Non-M mode MMIO)", ANSI_FG_RED));
        }
    }
    
    printf("%s\n", buff);
    
    // 同时写入日志文件（去除ANSI颜色代码）
    char log_buff[512];
    char *log_p = log_buff;
    
    log_p += snprintf(log_p, sizeof(log_buff) - (log_p - log_buff), 
                     "[DTRACE] [%08x] PC=" FMT_WORD " PRIV=%s %-12s (%-8s) %-8s @" FMT_WORD " %s",
                     (uint32_t)cpu.instret, info.pc, get_priv_desc(info.priv),
                     info.name, info.region, access_desc, addr, data_str);
    
    if (len <= 4) {
        uint32_t masked_data = data & ((1ULL << (len * 8)) - 1);
        log_p += snprintf(log_p, sizeof(log_buff) - (log_p - log_buff), 
                         " = 0x%0*x (%u)", len * 2, masked_data, masked_data);
    }
    
    log_write("%s\n", log_buff);
}

// 新增：统计DTRACE信息的函数
static struct {
    uint64_t total_accesses;
    uint64_t read_accesses;
    uint64_t write_accesses;
    uint64_t mmio_accesses;
    uint64_t dram_accesses;
    uint64_t byte_accesses;
    uint64_t halfword_accesses;
    uint64_t word_accesses;
} dtrace_stats = {0};

void dtrace_update_stats(paddr_t addr, int len, int wr) {
    dtrace_stats.total_accesses++;
    
    if (wr) {
        dtrace_stats.write_accesses++;
    } else {
        dtrace_stats.read_accesses++;
    }
    
    if (is_mmio_access(addr)) {
        dtrace_stats.mmio_accesses++;
    } else if (strcmp(get_memory_region(addr), "DRAM") == 0) {
        dtrace_stats.dram_accesses++;
    }
    
    switch(len) {
        case 1: dtrace_stats.byte_accesses++; break;
        case 2: dtrace_stats.halfword_accesses++; break;
        case 4: dtrace_stats.word_accesses++; break;
    }
}

void print_dtrace_stats(void) {
    printf("\n" ANSI_FMT("=== DTRACE Statistics ===", ANSI_FG_CYAN) "\n");
    printf("Total memory accesses: %lu\n", dtrace_stats.total_accesses);
    printf("  Read:  %lu (%.1f%%)\n", dtrace_stats.read_accesses, 
           100.0 * dtrace_stats.read_accesses / dtrace_stats.total_accesses);
    printf("  Write: %lu (%.1f%%)\n", dtrace_stats.write_accesses,
           100.0 * dtrace_stats.write_accesses / dtrace_stats.total_accesses);
    printf("MMIO accesses: %lu (%.1f%%)\n", dtrace_stats.mmio_accesses,
           100.0 * dtrace_stats.mmio_accesses / dtrace_stats.total_accesses);
    printf("DRAM accesses: %lu (%.1f%%)\n", dtrace_stats.dram_accesses,
           100.0 * dtrace_stats.dram_accesses / dtrace_stats.total_accesses);
    printf("Access sizes:\n");
    printf("  Byte:     %lu (%.1f%%)\n", dtrace_stats.byte_accesses,
           100.0 * dtrace_stats.byte_accesses / dtrace_stats.total_accesses);
    printf("  Halfword: %lu (%.1f%%)\n", dtrace_stats.halfword_accesses,
           100.0 * dtrace_stats.halfword_accesses / dtrace_stats.total_accesses);
    printf("  Word:     %lu (%.1f%%)\n", dtrace_stats.word_accesses,
           100.0 * dtrace_stats.word_accesses / dtrace_stats.total_accesses);
    printf("\n");
}

#endif

#ifdef CONFIG_ETRACE

typedef struct {
    word_t exception_no;      // 异常号
    vaddr_t exception_pc;     // 异常发生的PC
    vaddr_t handler_pc;       // 异常处理程序PC
    word_t old_priv;          // 异常前的特权级
    word_t new_priv;          // 异常后的特权级
    word_t old_status;        // 异常前的status寄存器
    word_t new_status;        // 异常后的status寄存器
    word_t tval;              // 异常相关的trap value
    bool is_interrupt;        // 是否为中断
    bool is_delegated;        // 是否被委托给S态
    bool is_return;           // 是否为异常返回
    word_t return_pc;         // 返回的PC地址
} etrace_info_t;

static etrace_info_t etrace_info;

// 设置异常进入信息
void etrace_set_exception_entry(word_t exception_no, vaddr_t exception_pc, 
                                word_t old_priv, word_t old_status, bool is_delegated) {
    etrace_info.exception_no = exception_no;
    etrace_info.exception_pc = exception_pc;
    etrace_info.old_priv = old_priv;
    etrace_info.old_status = old_status;
    etrace_info.is_interrupt = (exception_no & 0x80000000) != 0;
    etrace_info.is_delegated = is_delegated;
    etrace_info.is_return = false;
    
    // 记录异常后的状态
    etrace_info.new_priv = cpu.priv;
    etrace_info.new_status = is_delegated ? csr_read(CSR_MSTATUS) : csr_read(CSR_MSTATUS);
    etrace_info.handler_pc = is_delegated ? csr_read(CSR_STVEC) : csr_read(CSR_MTVEC);
    etrace_info.tval = is_delegated ? csr_read(CSR_STVAL) : csr_read(CSR_MTVAL);
}

// 设置异常返回信息
void etrace_set_exception_return(vaddr_t return_pc, word_t old_priv, word_t old_status) {
    etrace_info.is_return = true;
    etrace_info.return_pc = return_pc;
    etrace_info.old_priv = old_priv;
    etrace_info.old_status = old_status;
    etrace_info.new_priv = cpu.priv;
    etrace_info.new_status = csr_read(CSR_MSTATUS);
}

const char* get_exception_name(word_t cause);

void printf_etrace(bool is_ret) {
    char buff[512];
    char *p = buff;
    
    // 使用指令计数作为时间戳
    p += snprintf(p, sizeof(buff) - (p - buff), "[%08x] ", (uint32_t)cpu.instret);
    
    if (is_ret) {
        // 异常返回
        const char* mode_str = (etrace_info.old_priv == PRIV_M) ? "M" : "S";
        const char* return_mode = (etrace_info.new_priv == PRIV_M) ? "M" : 
                                 (etrace_info.new_priv == PRIV_S) ? "S" : "U";
        
        p += snprintf(p, sizeof(buff) - (p - buff), 
                     ANSI_FMT("%sRET", ANSI_FG_RED) ": %s-mode exception return\n", 
                     mode_str, mode_str);
        p += snprintf(p, sizeof(buff) - (p - buff), 
                     "  Return to: PC=" FMT_WORD " PRIV=%s\n", 
                     etrace_info.return_pc, return_mode);
        p += snprintf(p, sizeof(buff) - (p - buff), 
                     "  Last cause: %s (0x%x)\n", 
                     get_exception_name(etrace_info.exception_no), etrace_info.exception_no);
        p += snprintf(p, sizeof(buff) - (p - buff), 
                     "  Status: 0x%08x -> 0x%08x\n", 
                     etrace_info.old_status, etrace_info.new_status);
    } else {
        // 异常进入
        const char* mode_str = etrace_info.is_delegated ? "S" : "M";
        const char* trap_type = etrace_info.is_interrupt ? "Interrupt" : "Exception";
        const char* from_mode = (etrace_info.old_priv == PRIV_M) ? "M" : 
                               (etrace_info.old_priv == PRIV_S) ? "S" : "U";
        
        p += snprintf(p, sizeof(buff) - (p - buff), 
                     ANSI_FMT("%s-TRAP", ANSI_FG_GREEN) ": %s %s to %s-mode\n",
                     mode_str, trap_type, 
                     etrace_info.is_delegated ? "delegated" : "", mode_str);
        p += snprintf(p, sizeof(buff) - (p - buff), 
                     "  From: PC=" FMT_WORD " PRIV=%s\n", 
                     etrace_info.exception_pc, from_mode);
        p += snprintf(p, sizeof(buff) - (p - buff), 
                     "  To: PC=" FMT_WORD " (%svec)\n", 
                     etrace_info.handler_pc, mode_str);
        p += snprintf(p, sizeof(buff) - (p - buff), 
                     "  Cause: %s (0x%x)\n", 
                     get_exception_name(etrace_info.exception_no), etrace_info.exception_no);
        
        if (etrace_info.tval != 0) {
            p += snprintf(p, sizeof(buff) - (p - buff), 
                         "  Tval: " FMT_WORD "\n", etrace_info.tval);
        }
        
        p += snprintf(p, sizeof(buff) - (p - buff), 
                     "  Status: 0x%08x -> 0x%08x\n", 
                     etrace_info.old_status, etrace_info.new_status);
        
        if (etrace_info.is_delegated) {
            word_t medeleg = csr_read(CSR_MEDELEG);
            word_t exception_code = etrace_info.exception_no & 0x7FFFFFFF;
            p += snprintf(p, sizeof(buff) - (p - buff), 
                         "  Delegation: medeleg[%d]=1 (0x%08x)\n", 
                         exception_code, medeleg);
        }
    }
    
    printf("%s", buff);
}

// 异常名称解析函数
const char* get_exception_name(word_t cause) {
    bool is_interrupt = (cause & 0x80000000) != 0;
    word_t code = cause & 0x7FFFFFFF;
    
    if (is_interrupt) {
        switch(code) {
            case 1: return "S-mode software interrupt";
            case 3: return "M-mode software interrupt";
            case 5: return "S-mode timer interrupt";
            case 7: return "M-mode timer interrupt";
            case 9: return "S-mode external interrupt";
            case 11: return "M-mode external interrupt";
            default: return "Unknown interrupt";
        }
    } else {
        switch(code) {
            case 0: return "Instruction address misaligned";
            case 1: return "Instruction access fault";
            case 2: return "Illegal instruction";
            case 3: return "Breakpoint";
            case 4: return "Load address misaligned";
            case 5: return "Load access fault";
            case 6: return "Store/AMO address misaligned";
            case 7: return "Store/AMO access fault";
            case 8: return "Environment call from U-mode";
            case 9: return "Environment call from S-mode";
            case 11: return "Environment call from M-mode";
            case 12: return "Instruction page fault";
            case 13: return "Load page fault";
            case 15: return "Store/AMO page fault";
            default: return "Unknown exception";
        }
    }
}

#endif