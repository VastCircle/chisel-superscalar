/***************************************************************************************
* CLINT (Core Local Interruptor) implementation for NEMU
* Aligned with Spike implementation
***************************************************************************************/

#include <device/map.h>
#include <utils.h>
#include <isa.h>
#include <sys/time.h>
#include "../local-include/csr.h"

// 添加缺失的CSR定义
#ifndef CSR_TIME
#define CSR_TIME    0xc01
#endif

#ifndef CSR_MIP  
#define CSR_MIP     0x344
#endif

// 批量执行参数 (对齐Spike设计)
#define CLINT_INTERLEAVE           5000   // 每5000条指令进行一次时间推进
#define CLINT_INSNS_PER_RTC_TICK   100    // 每100条指令对应一个RTC时钟周期
#define CLINT_CPU_HZ               1000000000UL  // 1GHz CPU频率

// CLINT标准地址映射
#define CLINT_BASE_ADDR    0x02000000
#define CLINT_SIZE         0x10000

// CLINT寄存器偏移量 (与Spike保持一致)
#define CLINT_MSIP_OFFSET  0x0000    // 机器软件中断
#define CLINT_MTIME_OFFSET 0xBFF8    // 机器时间寄存器
#define CLINT_MTIMECMP_OFFSET 0x4000 // 时间比较寄存器

// 对齐Spike: MIP寄存器位定义
#define MIP_MSIP    (1 << 3)   // Machine Software Interrupt Pending
#define MIP_MTIP    (1 << 7)   // Machine Timer Interrupt Pending

typedef struct {
  uint32_t msip;        // 软件中断挂起位
  uint64_t mtime;       // 当前时间
  uint64_t mtimecmp;    // 时间比较值
  
  // 时间配置参数 (对齐Spike)
  uint64_t freq_hz;     // 时钟频率
  bool real_time;       // 是否使用真实时间
  uint64_t real_time_ref_secs;   // 真实时间基准(秒)
  uint64_t real_time_ref_usecs;  // 真实时间基准(微秒)
} clint_state_t;

static clint_state_t *clint_state = NULL;

// 时间推进函数 (对齐Spike的increment函数)
static void clint_increment(uint64_t inc) {
  if (clint_state->real_time) {
    // 使用真实时间模式
    struct timeval now;
    uint64_t diff_usecs;

    gettimeofday(&now, NULL);
    diff_usecs = ((now.tv_sec - clint_state->real_time_ref_secs) * 1000000) + 
                 (now.tv_usec - clint_state->real_time_ref_usecs);
    clint_state->mtime = diff_usecs * clint_state->freq_hz / 1000000;
  } else {
    // 使用模拟时间模式 - 基于指令周期累加
    clint_state->mtime += inc;
    // if (clint_state->mtime >=0x22200) {
      // printf("mtime %lx int %lx\n", clint_state->mtime, inc);
    // }
  }
}

// 检查是否需要触发时钟中断
static void clint_check_timer_interrupt() {
  if (clint_state->mtime >= clint_state->mtimecmp) {
    // 对齐Spike: 设置MIP寄存器的MTIP位
    word_t mip = cpu.mip;
    mip |= MIP_MTIP;  // 设置MTIP位
    cpu.mip = mip;
    // 触发时钟中断
    extern void dev_raise_intr();
    dev_raise_intr();
  } else {
    // 清除MTIP位
    word_t mip = cpu.mip;
    mip &= ~MIP_MTIP;  // 清除MTIP位
    cpu.mip = mip;
  }
}

static void clint_io_handler(uint32_t offset, int len, bool is_write) {
  // 对齐Spike: 每次访问都推进时间
  if (!is_write) {
    clint_increment(0);  // 读取时推进时间
  }
  
  switch (offset) {
    case CLINT_MSIP_OFFSET:
      if (is_write) {
        clint_state->msip = *(uint32_t*)((uint8_t*)clint_state + offset) & 0x1;
        // 对齐Spike: 设置/清除MSIP位
        word_t mip = cpu.mip;
        if (clint_state->msip) {
          mip |= MIP_MSIP;  // 设置MSIP位
          extern void dev_raise_intr();
          dev_raise_intr();
        } else {
          mip &= ~MIP_MSIP;  // 清除MSIP位
        }
        cpu.mip = mip;  // 更新MIP寄存器
      }
      break;
      
    case CLINT_MTIME_OFFSET:
    case CLINT_MTIME_OFFSET + 4:
      if (!is_write) {
        // 读取mtime - 同步TIME CSR
        cpu.time = clint_state->mtime;  // 更新CPU状态
        
        if (offset == CLINT_MTIME_OFFSET) {
          *(uint32_t*)((uint8_t*)clint_state + offset) = (uint32_t)clint_state->mtime;
        } else {
          *(uint32_t*)((uint8_t*)clint_state + offset) = (uint32_t)(clint_state->mtime >> 32);
        }
      } else {
        // 对齐Spike: 允许写入mtime
        uint32_t *mtime_ptr = (uint32_t*)&clint_state->mtime;
        if (offset == CLINT_MTIME_OFFSET) {
          mtime_ptr[0] = *(uint32_t*)((uint8_t*)clint_state + offset);
        } else {
          mtime_ptr[1] = *(uint32_t*)((uint8_t*)clint_state + offset);
        }
        // 同步TIME CSR
        cpu.time = clint_state->mtime;  // 更新CPU状态
      }
      break;
      
    case CLINT_MTIMECMP_OFFSET:
    case CLINT_MTIMECMP_OFFSET + 4:
      if (is_write) {
        // 更新mtimecmp后检查中断
        if (offset == CLINT_MTIMECMP_OFFSET) {
          clint_state->mtimecmp = (clint_state->mtimecmp & 0xFFFFFFFF00000000ULL) | 
                                  *(uint32_t*)((uint8_t*)clint_state + offset);
        } else {
          clint_state->mtimecmp = (clint_state->mtimecmp & 0x00000000FFFFFFFFULL) | 
                                  ((uint64_t)*(uint32_t*)((uint8_t*)clint_state + offset) << 32);
        }
        // printf("CLINT: mtimecmp set to %lx\n", clint_state->mtimecmp);
        clint_check_timer_interrupt();
      } else {
        // 读取mtimecmp
        if (offset == CLINT_MTIMECMP_OFFSET) {
          *(uint32_t*)((uint8_t*)clint_state + offset) = (uint32_t)clint_state->mtimecmp;
        } else {
          *(uint32_t*)((uint8_t*)clint_state + offset) = (uint32_t)(clint_state->mtimecmp >> 32);
        }
      }
      break;
      
    default:
      // 对齐Spike: 其他地址返回0
      if (!is_write && offset + len <= CLINT_SIZE) {
        memset((uint8_t*)clint_state + offset, 0, len);
      }
      break;
  }
  
  // 对齐Spike: 写入后也推进时间
  if (is_write) {
    clint_increment(0);
    clint_check_timer_interrupt();  // 写入后检查中断状态
  }
}

void init_clint() {
  clint_state = (clint_state_t *)new_space(CLINT_SIZE);
  
  // 初始化CLINT状态 (对齐Spike)
  clint_state->msip = 0;
  clint_state->mtime = 0;
  clint_state->mtimecmp = 0x0; // 设置为最大值，避免立即中断
  
  // 时间配置参数 (对齐Spike的默认配置)
  // Spike: CPU_HZ / INSNS_PER_RTC_TICK = 1GHz / 100 = 10MHz
  clint_state->freq_hz = CLINT_CPU_HZ / CLINT_INSNS_PER_RTC_TICK;  // 10MHz RTC频率
  clint_state->real_time = false;   // 默认使用模拟时间，与Spike保持一致
  
  // 初始化真实时间基准
  struct timeval base;
  gettimeofday(&base, NULL);
  clint_state->real_time_ref_secs = base.tv_sec;
  clint_state->real_time_ref_usecs = base.tv_usec;
  
  // 初始时间推进
  clint_increment(0);
  
  add_mmio_map("clint", CLINT_BASE_ADDR, clint_state, CLINT_SIZE, clint_io_handler);
  
  Log("CLINT initialized at [" FMT_PADDR ", " FMT_PADDR "] freq=%luHz realtime=%s", 
      CLINT_BASE_ADDR, CLINT_BASE_ADDR + CLINT_SIZE - 1, 
      clint_state->freq_hz, clint_state->real_time ? "true" : "false");
}

// 对齐Spike的批量时间推进机制
void clint_update() {
  if (clint_state) {
    // 对齐Spike: 使用批量推进策略
    // 每CLINT_INTERLEAVE条指令推进CLINT_INTERLEAVE/CLINT_INSNS_PER_RTC_TICK个RTC tick
    static uint64_t inst_count = 0;
    inst_count++;
    // printf("inst_countt = %lu\n", inst_count);
    
    // 每CLINT_INTERLEAVE条指令推进一次时间
    if (inst_count >= CLINT_INTERLEAVE) {
      uint64_t rtc_ticks = CLINT_INTERLEAVE / CLINT_INSNS_PER_RTC_TICK;  // 50个tick
      clint_increment(rtc_ticks);
      
      // 同步TIME CSR
      cpu.time = clint_state->mtime;
      
      inst_count = 0;
      clint_check_timer_interrupt();
    }
  }
}

// Spike风格的tick函数 (用于精确对齐)
void clint_tick(uint64_t rtc_ticks) {
  if (clint_state) {
    clint_increment(rtc_ticks);
    
    // 对齐Spike: 同步TIME CSR
    cpu.time = clint_state->mtime;
    
    // 对齐Spike: 检查并设置/清除MTIP位
    clint_check_timer_interrupt();
  }
}

// 设置CLINT为真实时间模式 (用于调试或特殊需求)
void clint_set_real_time(bool enable) {
  if (clint_state) {
    clint_state->real_time = enable;
    if (enable) {
      // 重新设置真实时间基准
      struct timeval base;
      gettimeofday(&base, NULL);
      clint_state->real_time_ref_secs = base.tv_sec;
      clint_state->real_time_ref_usecs = base.tv_usec;
    }
    Log("CLINT real-time mode %s", enable ? "enabled" : "disabled");
  }
}

// 设置CLINT时钟频率
void clint_set_freq(uint64_t freq_hz) {
  if (clint_state) {
    clint_state->freq_hz = freq_hz;
    Log("CLINT frequency set to %luHz", freq_hz);
  }
}

// 批量时间推进接口 (对齐Spike的sim_t::step逻辑)
void clint_step_batch(uint64_t instruction_count) {
  // 按照Spike的逻辑：每CLINT_INSNS_PER_RTC_TICK条指令推进一个时钟周期
  uint64_t rtc_ticks = instruction_count / CLINT_INSNS_PER_RTC_TICK;
  if (rtc_ticks > 0) {
    clint_increment(rtc_ticks);
    clint_check_timer_interrupt();
    
    // 更新TIME CSR
    cpu.time = clint_state->mtime;  // 更新CPU状态
  }
}
