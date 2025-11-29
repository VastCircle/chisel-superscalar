#include <isa.h>
#include "../local-include/csr.h"

// PMP调试开关
#define PMP_DEBUG_ENABLED 0

#if PMP_DEBUG_ENABLED
#define pmp_debug(fmt, ...) \
    printf("[PMP] " fmt "\n", ##__VA_ARGS__)
#else
#define pmp_debug(fmt, ...) do {} while(0)
#endif

// PMP配置字段定义
#define PMP_R     0x01
#define PMP_W     0x02  
#define PMP_X     0x04
#define PMP_A     0x18
#define PMP_A_OFF 0x00
#define PMP_A_TOR 0x08
#define PMP_A_NA4 0x10
#define PMP_A_NAPOT 0x18
#define PMP_L     0x80

// 获取PMP配置
static uint8_t get_pmp_config(int pmp_idx) {
    if (pmp_idx >= 16) return 0;  // 最多支持16个PMP条目
    
    word_t cfg_reg;
    int cfg_offset;
    
    if (pmp_idx < 4) {
        cfg_reg = csr_read(CSR_PMPCFG0);
        cfg_offset = pmp_idx;
    } else if (pmp_idx < 8) {
        cfg_reg = csr_read(CSR_PMPCFG1);
        cfg_offset = pmp_idx - 4;
    } else if (pmp_idx < 12) {
        cfg_reg = csr_read(CSR_PMPCFG2);
        cfg_offset = pmp_idx - 8;
    } else {
        cfg_reg = csr_read(CSR_PMPCFG3);
        cfg_offset = pmp_idx - 12;
    }
    
    uint8_t cfg = (cfg_reg >> (cfg_offset * 8)) & 0xFF;
    if (PMP_DEBUG_ENABLED && (cfg & PMP_A) != PMP_A_OFF) {
        pmp_debug("  get_pmp_config[%d]: cfg_reg=0x%08x, offset=%d, cfg=0x%02x", 
                  pmp_idx, cfg_reg, cfg_offset, cfg);
    }
    return cfg;
}

// 获取PMP地址
static word_t get_pmp_addr(int pmp_idx) {
    if (pmp_idx >= 16) return 0;
    
    word_t csr_addr = CSR_PMPADDR0 + pmp_idx;
    word_t addr = csr_read(csr_addr);
    if (PMP_DEBUG_ENABLED && addr != 0) {
        pmp_debug("  get_pmp_addr[%d]: addr=0x%08x (phys=0x%08x)", 
                  pmp_idx, addr, addr << 2);
    }
    return addr;
}

// 检查地址是否在PMP区域内
static bool pmp_addr_match(int pmp_idx, word_t pmp_addr_prev, word_t pmp_addr, 
                          paddr_t addr, size_t len, uint8_t cfg) {
    uint8_t addr_mode = cfg & PMP_A;
    paddr_t pmp_addr_phys = pmp_addr << 2;  // PMP地址左移2位得到物理地址
    paddr_t addr_end = addr + len - 1;
    
#if PMP_DEBUG_ENABLED
    const char* mode_name = (addr_mode == PMP_A_OFF) ? "OFF" :
                           (addr_mode == PMP_A_TOR) ? "TOR" :
                           (addr_mode == PMP_A_NA4) ? "NA4" : "NAPOT";
    
    pmp_debug("  PMP[%d] match check: mode=%s, pmp_addr=0x%08x->0x%08x", 
              pmp_idx, mode_name, pmp_addr, pmp_addr_phys);
#endif
    
    switch (addr_mode) {
        case PMP_A_OFF:
            pmp_debug("  PMP[%d]: disabled", pmp_idx);
            return false;  // 禁用
            
        case PMP_A_TOR:
            // Top of Range: [pmp_addr_prev, pmp_addr)
            {
                paddr_t range_start = (pmp_idx == 0) ? 0 : (pmp_addr_prev << 2);
                paddr_t range_end = pmp_addr_phys;
                bool match = (addr >= range_start) && (addr_end <= range_end);
                pmp_debug("  PMP[%d] TOR: [0x%08x, 0x%08x), target=[0x%08x, 0x%08x], match=%s", 
                          pmp_idx, range_start, range_end, addr, addr_end, match ? "YES" : "NO");
                return match;
            }
            
        case PMP_A_NA4:
            // Naturally aligned 4-byte region
            {
                paddr_t range_start = pmp_addr_phys;
                paddr_t range_end = range_start + 4;
                bool match = (addr >= range_start) && (addr_end <= range_end);
                pmp_debug("  PMP[%d] NA4: [0x%08x, 0x%08x), target=[0x%08x, 0x%08x], match=%s", 
                          pmp_idx, range_start, range_end, addr, addr_end, match ? "YES" : "NO");
                return match;
            }
            
        case PMP_A_NAPOT:
            // Naturally aligned power-of-two region
            {
                if ((pmp_addr & (pmp_addr + 1)) == 0) {
                    pmp_debug("  PMP[%d] NAPOT: pmp_addr=0x%08x is a single address, allowing access", 
                              pmp_idx, pmp_addr);
                    return true;

                }
                // 计算NAPOT区域的掩码和基地址
                word_t mask = (pmp_addr ^ (pmp_addr + 1)) >> 1;
                word_t base = pmp_addr & ~mask;
                word_t size_mask = mask + 1;
                paddr_t range_start = base << 2;
                paddr_t range_size = size_mask << 3; 
                paddr_t range_end = range_start + range_size;

                bool match = (addr >= range_start) && (addr_end < range_end);

                pmp_debug("  PMP[%d] NAPOT: pmpaddr=0x%08x, mask=0x%08x, base=0x%08x", 
                          pmp_idx, pmp_addr, mask, base);
                pmp_debug("  PMP[%d] NAPOT: [0x%08x, 0x%08x) size=0x%08x, target=[0x%08x, 0x%08x], match=%s", 
                          pmp_idx, range_start, range_end, range_size, addr, addr_end, match ? "YES" : "NO");
                return match;
            }
    }
    
    pmp_debug("  PMP[%d]: unknown address mode 0x%02x", pmp_idx, addr_mode);
    return false;
}

// PMP权限检查主函数
bool isa_pmp_check_permission(paddr_t addr, size_t len, int access_type) {
#if PMP_DEBUG_ENABLED
    const char* access_name = (access_type == MEM_TYPE_IFETCH) ? "EXEC" :
                             (access_type == MEM_TYPE_READ) ? "READ" : "WRITE";
    const char* priv_name = (cpu.priv == PRIV_M) ? "M" :
                           (cpu.priv == PRIV_S) ? "S" : "U";
#endif
    
    pmp_debug("=== PMP Check Start ===");
    pmp_debug("addr=0x%08x, len=%ld, access=%s, priv=%s", 
              addr, len, access_name, priv_name);
    
    // 特别关注你遇到问题的地址
    if (addr == 0x8001a001) {
        pmp_debug("!!! DEBUGGING TARGET ADDRESS 0x8001a001 !!!");
        pmp_dump_all_configs();
    }
    
    // M态默认允许所有访问（除非有锁定的PMP条目）
    if (cpu.priv == PRIV_M) {
        pmp_debug("M-mode access, checking locked entries...");
        // 检查是否有锁定的PMP条目限制M态访问
        for (int i = 0; i < 16; i++) {
            uint8_t cfg = get_pmp_config(i);
            if ((cfg & PMP_L) == 0) continue;  // 未锁定，跳过
            
            pmp_debug("Checking locked PMP[%d]: cfg=0x%02x", i, cfg);
            
            word_t pmp_addr_prev = (i == 0) ? 0 : get_pmp_addr(i - 1);
            word_t pmp_addr = get_pmp_addr(i);
            
            if (pmp_addr_match(i, pmp_addr_prev, pmp_addr, addr, len, cfg)) {
                // M态被锁定的PMP条目限制，检查权限
                uint8_t required_perm = 0;
                switch (access_type) {
                    case MEM_TYPE_IFETCH: required_perm = PMP_X; break;
                    case MEM_TYPE_READ:   required_perm = PMP_R; break;
                    case MEM_TYPE_WRITE:  required_perm = PMP_W; break;
                }
                bool allowed = (cfg & required_perm) != 0;
                pmp_debug("M-mode locked entry match PMP[%d]: %s", i, allowed ? "ALLOW" : "DENY");
                return allowed;
            }
        }
        pmp_debug("M-mode: no locked entries match, ALLOW");
        return true;  // M态默认允许
    }
    
    // S态和U态必须通过PMP检查
#if PMP_DEBUG_ENABLED
    pmp_debug("%s-mode access, checking all PMP entries...", priv_name);
#else
    pmp_debug("Non-M-mode access, checking all PMP entries...");
#endif
    for (int i = 0; i < 16; i++) {
        uint8_t cfg = get_pmp_config(i);
        if ((cfg & PMP_A) == PMP_A_OFF) {
            pmp_debug("PMP[%d]: disabled (cfg=0x%02x)", i, cfg);
            continue;  // 禁用条目
        }
        
        word_t pmp_addr_prev = (i == 0) ? 0 : get_pmp_addr(i - 1);
        word_t pmp_addr = get_pmp_addr(i);
        
        pmp_debug("PMP[%d]: cfg=0x%02x, addr=0x%08x, prev_addr=0x%08x", 
                  i, cfg, pmp_addr, pmp_addr_prev);
        
        if (pmp_addr_match(i, pmp_addr_prev, pmp_addr, addr, len, cfg)) {
            // 找到匹配的PMP条目，检查权限
            uint8_t required_perm = 0;
            switch (access_type) {
                case MEM_TYPE_IFETCH: required_perm = PMP_X; break;
                case MEM_TYPE_READ:   required_perm = PMP_R; break;
                case MEM_TYPE_WRITE:  required_perm = PMP_W; break;
            }
            bool allowed = (cfg & required_perm) != 0;
            pmp_debug("PMP[%d] MATCH: required_perm=0x%02x, cfg_perm=0x%02x, result=%s", 
                      i, required_perm, cfg & 0x07, allowed ? "ALLOW" : "DENY");
            return allowed;
        } else {
            pmp_debug("PMP[%d]: no match", i);
        }
    }
    
    // 没有匹配的PMP条目 - 关键修复点
    pmp_debug("No PMP entry matched, checking default policy...");
    
    // 如果当前处于M态，默认允许（这是关键！）
    if (cpu.priv == PRIV_M) {
        pmp_debug("M-mode: default ALLOW");
        return true;
    }
    
    // 对于S/U态，需要检查是否有任何配置的PMP条目
    // 如果没有配置任何PMP条目，默认允许
    bool has_any_pmp = false;
    for (int i = 0; i < 16; i++) {
        uint8_t cfg = get_pmp_config(i);
        if ((cfg & PMP_A) != PMP_A_OFF) {
            pmp_debug("Found active PMP[%d] cfg: 0x%02x", i, cfg);
            has_any_pmp = true;
            break;
        }
    }
    
    bool result = !has_any_pmp;
#if PMP_DEBUG_ENABLED
    pmp_debug("%s-mode: %s PMP entries found, default %s", 
              priv_name, has_any_pmp ? "active" : "no", 
              result ? "ALLOW" : "DENY");
#endif
    pmp_debug("=== PMP Check End: %s ===", result ? "ALLOW" : "DENY");
    
    return result;  // 如果没有PMP配置，默认允许
}

// 调试功能：打印所有PMP配置
void pmp_dump_all_configs() {
    if (!PMP_DEBUG_ENABLED) return;
    
    pmp_debug("=== PMP Configuration Dump ===");
    pmp_debug("Current privilege: %s", 
              (cpu.priv == PRIV_M) ? "M" : (cpu.priv == PRIV_S) ? "S" : "U");
    
    for (int i = 0; i < 16; i++) {
        uint8_t cfg = get_pmp_config(i);
        word_t addr = get_pmp_addr(i);
        
        if ((cfg & PMP_A) == PMP_A_OFF && addr == 0) continue; // 跳过未配置的条目
        
#if PMP_DEBUG_ENABLED
        const char* mode = (cfg & PMP_A) == PMP_A_OFF ? "OFF" :
                          (cfg & PMP_A) == PMP_A_TOR ? "TOR" :
                          (cfg & PMP_A) == PMP_A_NA4 ? "NA4" : "NAPOT";
        
        char perms[8] = {0};
        snprintf(perms, sizeof(perms), "%s%s%s%s", 
                (cfg & PMP_R) ? "R" : "-",
                (cfg & PMP_W) ? "W" : "-", 
                (cfg & PMP_X) ? "X" : "-",
                (cfg & PMP_L) ? "L" : "-");
        
        pmp_debug("PMP[%02d]: cfg=0x%02x, addr=0x%08x, mode=%s, perms=%s", 
                  i, cfg, addr, mode, perms);
#endif
        
        // 显示地址范围（仅对TOR和NAPOT）
#if PMP_DEBUG_ENABLED
        if ((cfg & PMP_A) == PMP_A_TOR) {
            word_t prev_addr = (i == 0) ? 0 : get_pmp_addr(i - 1);
            pmp_debug("         Range: [0x%08x, 0x%08x)", 
                      prev_addr << 2, addr << 2);
        } else if ((cfg & PMP_A) == PMP_A_NAPOT && addr != 0) {
            if (addr == 0xffffffff) {
                pmp_debug("         Range: [0x00000000, 0xffffffff] (entire space)");
            } else {
                // 使用正确的NAPOT算法
                word_t size = ~addr & (addr + 1);
                word_t base = addr & ~size;
                paddr_t range_start = base << 2;
                paddr_t range_size = (size + 1) << 2;
                pmp_debug("         Range: [0x%08x, 0x%08x) size=0x%08x", 
                          range_start, range_start + range_size, range_size);
            }
        }
#endif
    }
    pmp_debug("=== End PMP Dump ===");
}

// NAPOT地址计算测试函数
void pmp_test_napot_calculation() {
    pmp_debug("=== NAPOT Calculation Test ===");
    
    struct {
        word_t pmpaddr;
        paddr_t expected_start;
        paddr_t expected_end;
        const char* description;
    } test_cases[] = {
        {0x40003fff, 0x10000000, 0x10004000, "16KB region at 0x10000000"},
        {0x400003ff, 0x10000000, 0x10001000, "4KB region at 0x10000000"},
        {0x4000007f, 0x10000000, 0x10000200, "512B region at 0x10000000"},
        {0x4000000f, 0x10000000, 0x10000040, "64B region at 0x10000000"},
        {0x40000003, 0x10000000, 0x10000010, "16B region at 0x10000000"},
        {0x40000001, 0x10000000, 0x10000008, "8B region at 0x10000000"},
        {0x00000000, 0x00000000, 0x00000004, "4B region at 0x00000000"},
        {0xffffffff, 0x00000000, 0x00000000, "entire address space"}
    };
    
    int num_tests = sizeof(test_cases) / sizeof(test_cases[0]);
    
    for (int i = 0; i < num_tests; i++) {
        word_t pmpaddr = test_cases[i].pmpaddr;
        
        if (pmpaddr == 0xffffffff) {
            pmp_debug("Test %d: %s - pmpaddr=0x%08x -> entire space", 
                      i+1, test_cases[i].description, pmpaddr);
            continue;
        }
        
#if PMP_DEBUG_ENABLED
        word_t size = ~pmpaddr & (pmpaddr + 1);
        word_t base = pmpaddr & ~size;
        paddr_t range_start = base << 2;
        paddr_t range_size = (size + 1) << 2;
        paddr_t range_end = range_start + range_size;
        bool correct = (range_start == test_cases[i].expected_start) && 
                      (range_end == test_cases[i].expected_end);
        
        pmp_debug("Test %d: %s", i+1, test_cases[i].description);
        pmp_debug("  pmpaddr=0x%08x, size=0x%08x, base=0x%08x", 
                  pmpaddr, size, base);
        pmp_debug("  calculated: [0x%08x, 0x%08x), size=0x%08x", 
                  range_start, range_end, range_size);
        pmp_debug("  expected:   [0x%08x, 0x%08x)", 
                  test_cases[i].expected_start, test_cases[i].expected_end);
        pmp_debug("  result: %s", correct ? "PASS" : "FAIL");
        pmp_debug("");
#endif
    }
    
    pmp_debug("=== End NAPOT Test ===");
}