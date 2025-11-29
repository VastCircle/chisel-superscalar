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

#include <utils.h>
#include <device/map.h>
#include "common.h"

/* UART 16550 Register Definitions */
// 当 DLAB=0 时的寄存器映射
#define UART_RBR    0   // 接收缓冲寄存器 (只读)
#define UART_THR    0   // 发送保持寄存器 (只写)
#define UART_IER    1   // 中断使能寄存器
#define UART_IIR    2   // 中断识别寄存器 (只读)
#define UART_FCR    2   // FIFO控制寄存器 (只写)
#define UART_LCR    3   // 线控制寄存器
#define UART_MCR    4   // 调制解调器控制寄存器
#define UART_LSR    5   // 线状态寄存器
#define UART_MSR    6   // 调制解调器状态寄存器
#define UART_SCR    7   // 临时寄存器

// 当 DLAB=1 时的寄存器映射 (波特率设置)
#define UART_DLL    0   // 除数锁存器低字节
#define UART_DLH    1   // 除数锁存器高字节

/* IER - 中断使能寄存器位定义 */
#define IER_RDA     0x01    // 接收数据可用中断
#define IER_THRE    0x02    // 发送保持寄存器空中断
#define IER_RLS     0x04    // 接收线状态中断
#define IER_MS      0x08    // 调制解调器状态中断

/* IIR - 中断识别寄存器位定义 */
#define IIR_NO_INT  0x01    // 无中断挂起
#define IIR_MS      0x00    // 调制解调器状态中断
#define IIR_THRE    0x02    // 发送保持寄存器空中断
#define IIR_RDA     0x04    // 接收数据可用中断
#define IIR_RLS     0x06    // 接收线状态中断
#define IIR_TIMEOUT 0x0C    // 字符超时中断
#define IIR_FIFO_EN 0xC0    // FIFO使能状态

/* FCR - FIFO控制寄存器位定义 */
#define FCR_ENABLE  0x01    // 使能FIFO
#define FCR_CLR_RX  0x02    // 清除接收FIFO
#define FCR_CLR_TX  0x04    // 清除发送FIFO
#define FCR_DMA_SEL 0x08    // DMA模式选择
#define FCR_TRIGGER_1   0x00    // 1字节触发级别
#define FCR_TRIGGER_4   0x40    // 4字节触发级别
#define FCR_TRIGGER_8   0x80    // 8字节触发级别
#define FCR_TRIGGER_14  0xC0    // 14字节触发级别

/* LCR - 线控制寄存器位定义 */
#define LCR_DLAB    0x80    // 除数锁存器访问位
#define LCR_SBC     0x40    // 设置中断控制
#define LCR_SPAR    0x20    // 粘滞奇偶校验
#define LCR_EPAR    0x10    // 偶校验选择
#define LCR_PARITY  0x08    // 奇偶校验使能
#define LCR_STOP    0x04    // 停止位数量
#define LCR_WLEN5   0x00    // 字长5位
#define LCR_WLEN6   0x01    // 字长6位
#define LCR_WLEN7   0x02    // 字长7位
#define LCR_WLEN8   0x03    // 字长8位

/* LSR - 线状态寄存器位定义 */
#define LSR_DR      0x01    // 数据就绪
#define LSR_OE      0x02    // 溢出错误
#define LSR_PE      0x04    // 奇偶校验错误
#define LSR_FE      0x08    // 帧错误
#define LSR_BI      0x10    // 中断指示
#define LSR_THRE    0x20    // 发送保持寄存器空
#define LSR_TEMT    0x40    // 发送器空
#define LSR_ERROR   0x80    // FIFO中有错误

/* MCR - 调制解调器控制寄存器位定义 */
#define MCR_DTR     0x01    // 数据终端就绪
#define MCR_RTS     0x02    // 请求发送
#define MCR_OUT1    0x04    // 输出1
#define MCR_OUT2    0x08    // 输出2
#define MCR_LOOP    0x10    // 环回模式

/* MSR - 调制解调器状态寄存器位定义 */
#define MSR_DCTS    0x01    // CTS变化
#define MSR_DDSR    0x02    // DSR变化
#define MSR_TERI    0x04    // RI后沿
#define MSR_DDCD    0x08    // DCD变化
#define MSR_CTS     0x10    // 清除发送
#define MSR_DSR     0x20    // 数据设置就绪
#define MSR_RI      0x40    // 振铃指示
#define MSR_DCD     0x80    // 数据载波检测

/* FIFO 大小定义 */
#define FIFO_SIZE   16

/* UART状态结构 */
typedef struct {
    uint8_t regs[8];        // 寄存器数组
    uint16_t divisor;       // 波特率除数
    
    // 接收FIFO
    uint8_t rx_fifo[FIFO_SIZE];
    int rx_fifo_head;
    int rx_fifo_tail;
    int rx_fifo_count;
    
    // 发送FIFO
    uint8_t tx_fifo[FIFO_SIZE];
    int tx_fifo_head;
    int tx_fifo_tail;
    int tx_fifo_count;
    
    bool fifo_enabled;
    uint8_t trigger_level;
    bool interrupt_pending;
    uint8_t interrupt_id;
} uart_state_t;

static uart_state_t uart;
extern uint64_t g_nr_uart_cnt;

/* FIFO操作函数 */
// static bool fifo_is_empty(uint8_t *fifo, int count) {
//     return count == 0;
// }

static bool fifo_is_full(uint8_t *fifo, int count) {
    return count >= FIFO_SIZE;
}

static void fifo_put(uint8_t *fifo, int *head, int *count, uint8_t data) {
    if (*count < FIFO_SIZE) {
        fifo[*head] = data;
        *head = (*head + 1) % FIFO_SIZE;
        (*count)++;
    }
}

static uint8_t fifo_get(uint8_t *fifo, int *tail, int *count) {
    if (*count > 0) {
        uint8_t data = fifo[*tail];
        *tail = (*tail + 1) % FIFO_SIZE;
        (*count)--;
        return data;
    }
    return 0;
}

/* 中断管理 */
static void uart_update_irq(void) {
    uint8_t ier = uart.regs[UART_IER];
    uint8_t iir = IIR_NO_INT;
    
    // 检查接收线状态中断 (最高优先级)
    if ((ier & IER_RLS) && (uart.regs[UART_LSR] & (LSR_OE | LSR_PE | LSR_FE | LSR_BI))) {
        iir = IIR_RLS;
    }
    // 检查接收数据可用中断
    else if ((ier & IER_RDA) && (uart.rx_fifo_count >= uart.trigger_level)) {
        iir = IIR_RDA;
    }
    // 检查字符超时中断
    else if ((ier & IER_RDA) && (uart.rx_fifo_count > 0)) {
        iir = IIR_TIMEOUT;
    }
    // 检查发送保持寄存器空中断
    else if ((ier & IER_THRE) && (uart.regs[UART_LSR] & LSR_THRE)) {
        iir = IIR_THRE;
    }
    // 检查调制解调器状态中断 (最低优先级)
    else if ((ier & IER_MS) && (uart.regs[UART_MSR] & 0x0F)) {
        iir = IIR_MS;
    }
    
    uart.regs[UART_IIR] = iir | (uart.fifo_enabled ? IIR_FIFO_EN : 0);
    uart.interrupt_pending = (iir != IIR_NO_INT);
    
    // 这里可以触发实际的中断信号
    if (uart.interrupt_pending) {
        // TODO: 触发CPU中断
    }
}

/* 串口输出到主机 */
static void uart_putc(char ch) {
    MUXDEF(CONFIG_TARGET_AM, putch(ch), putc(ch, stderr));
}

/* 从主机接收字符 (模拟) */
// static bool uart_getc(char *ch) {
//     // 这里可以实现从主机接收字符的逻辑
//     // 目前返回false表示没有字符可读
//     return false;
// }


/* 寄存器读操作 */
static uint8_t uart_read_reg(uint32_t offset) {
    uint8_t result = 0;
    
    switch (offset) {
        case UART_RBR: // 接收缓冲寄存器
            if (uart.regs[UART_LCR] & LCR_DLAB) {
                // DLAB=1: 读取除数锁存器低字节
                result = uart.divisor & 0xFF;
            } else {
                // DLAB=0: 读取接收FIFO
                if (uart.fifo_enabled) {
                    result = fifo_get(uart.rx_fifo, &uart.rx_fifo_tail, &uart.rx_fifo_count);
                    if (uart.rx_fifo_count == 0) {
                        uart.regs[UART_LSR] &= ~LSR_DR;
                    }
                } else {
                    result = uart.regs[UART_RBR];
                    uart.regs[UART_LSR] &= ~LSR_DR;
                }
                uart_update_irq();
            }
            break;
            
        case UART_IER: // 中断使能寄存器
            if (uart.regs[UART_LCR] & LCR_DLAB) {
                // DLAB=1: 读取除数锁存器高字节
                result = (uart.divisor >> 8) & 0xFF;
            } else {
                result = uart.regs[UART_IER] & 0x0F;
            }
            break;
            
        case UART_IIR: // 中断识别寄存器
            result = uart.regs[UART_IIR];
            // 读取后清除THRE中断
            if ((result & 0x0F) == IIR_THRE) {
                uart.regs[UART_LSR] &= ~LSR_THRE;
                uart_update_irq();
            }
            break;
            
        case UART_LCR: // 线控制寄存器
            result = uart.regs[UART_LCR];
            break;
            
        case UART_MCR: // 调制解调器控制寄存器
            result = uart.regs[UART_MCR];
            break;
            
        case UART_LSR: // 线状态寄存器
            result = uart.regs[UART_LSR];
            // 读取后清除错误位
            uart.regs[UART_LSR] &= ~(LSR_OE | LSR_PE | LSR_FE | LSR_BI);
            uart_update_irq();
            break;
            
        case UART_MSR: // 调制解调器状态寄存器
            result = uart.regs[UART_MSR];
            // 读取后清除变化位
            uart.regs[UART_MSR] &= ~(MSR_DCTS | MSR_DDSR | MSR_TERI | MSR_DDCD);
            uart_update_irq();
            break;
            
        case UART_SCR: // 临时寄存器
            result = uart.regs[UART_SCR];
            break;
            
        default:
            panic("UART: invalid read offset %d", offset);
    }
    
    return result;
}

/* 寄存器写操作 */
static void uart_write_reg(uint32_t offset, uint8_t data) {
    switch (offset) {
        case UART_THR: // 发送保持寄存器
            if (uart.regs[UART_LCR] & LCR_DLAB) {
                // DLAB=1: 设置除数锁存器低字节
                uart.divisor = (uart.divisor & 0xFF00) | data;
            } else {
                // DLAB=0: 发送数据
                if (uart.fifo_enabled) {
                    if (!fifo_is_full(uart.tx_fifo, uart.tx_fifo_count)) {
                        fifo_put(uart.tx_fifo, &uart.tx_fifo_head, &uart.tx_fifo_count, data);
                        uart.regs[UART_LSR] &= ~(LSR_THRE | LSR_TEMT);
                        // 立即发送字符
                        uart_putc(data);
                        uart.tx_fifo_count--;
                        uart.regs[UART_LSR] |= (LSR_THRE | LSR_TEMT);
                    }
                } else {
                    uart.regs[UART_THR] = data;
                    uart_putc(data);
                    uart.regs[UART_LSR] |= (LSR_THRE | LSR_TEMT);
                }
                uart_update_irq();
            }
            break;
            
        case UART_IER: // 中断使能寄存器
            if (uart.regs[UART_LCR] & LCR_DLAB) {
                // DLAB=1: 设置除数锁存器高字节
                uart.divisor = (uart.divisor & 0x00FF) | (data << 8);
            } else {
                uart.regs[UART_IER] = data & 0x0F;
                uart_update_irq();
            }
            break;
            
        case UART_FCR: // FIFO控制寄存器
            if (data & FCR_ENABLE) {
                uart.fifo_enabled = true;
                // 设置触发级别
                switch (data & 0xC0) {
                    case FCR_TRIGGER_1:  uart.trigger_level = 1; break;
                    case FCR_TRIGGER_4:  uart.trigger_level = 4; break;
                    case FCR_TRIGGER_8:  uart.trigger_level = 8; break;
                    case FCR_TRIGGER_14: uart.trigger_level = 14; break;
                }
            } else {
                uart.fifo_enabled = false;
                uart.trigger_level = 1;
            }
            
            if (data & FCR_CLR_RX) {
                uart.rx_fifo_head = uart.rx_fifo_tail = uart.rx_fifo_count = 0;
                uart.regs[UART_LSR] &= ~LSR_DR;
            }
            
            if (data & FCR_CLR_TX) {
                uart.tx_fifo_head = uart.tx_fifo_tail = uart.tx_fifo_count = 0;
                uart.regs[UART_LSR] |= (LSR_THRE | LSR_TEMT);
            }
            
            uart_update_irq();
            break;
            
        case UART_LCR: // 线控制寄存器
            uart.regs[UART_LCR] = data;
            break;
            
        case UART_MCR: // 调制解调器控制寄存器
            uart.regs[UART_MCR] = data;
            
            // 环回模式处理
            if (data & MCR_LOOP) {
                // 在环回模式下，输出信号连接到输入
                uint8_t msr = uart.regs[UART_MSR] & 0xF0;
                if (data & MCR_DTR) msr |= MSR_DSR;
                if (data & MCR_RTS) msr |= MSR_CTS;
                if (data & MCR_OUT1) msr |= MSR_RI;
                if (data & MCR_OUT2) msr |= MSR_DCD;
                uart.regs[UART_MSR] = msr;
            }
            break;
            
        case UART_SCR: // 临时寄存器
            uart.regs[UART_SCR] = data;
            break;
            
        default:
            panic("UART: invalid write offset %d", offset);
    }
}

/* IO处理函数 */
static void uart_io_handler(uint32_t offset, int len, bool is_write) {
    assert(len == 1);
    assert(offset < 8);
    
    if (is_write) {
        uart_write_reg(offset, *(uint8_t*)&uart.regs[offset]);
    } else {
        *(uint8_t*)&uart.regs[offset] = uart_read_reg(offset);
    }
    
    g_nr_uart_cnt++;
}

/* 初始化函数 */
void init_uart() {
    // 清零UART状态
    memset(&uart, 0, sizeof(uart));
    
    // 初始化寄存器默认值
    uart.regs[UART_IER] = 0x00;
    uart.regs[UART_IIR] = IIR_NO_INT;
    uart.regs[UART_LCR] = LCR_WLEN8;  // 8位数据位
    uart.regs[UART_MCR] = 0x00;
    uart.regs[UART_LSR] = LSR_THRE | LSR_TEMT;  // 发送器就绪
    uart.regs[UART_MSR] = MSR_DSR | MSR_CTS | MSR_DCD;  // 调制解调器信号
    uart.regs[UART_SCR] = 0x00;
    
    // 初始化FIFO
    uart.fifo_enabled = false;
    uart.trigger_level = 1;
    uart.divisor = 12;  // 默认波特率除数 (9600 baud @ 1.8432MHz)
    
    // 映射IO空间
#ifdef CONFIG_HAS_PORT_IO
    add_pio_map("uart", CONFIG_UART_PORT, uart.regs, 8, uart_io_handler);
    Log("UART 16550 initialized at port 0x%x", CONFIG_UART_PORT);
#else
    add_mmio_map("uart", CONFIG_UART_MMIO, uart.regs, 8, uart_io_handler);
    Log("UART 16550 initialized at mmio 0x%x", CONFIG_UART_MMIO);
#endif

}

/* 模拟接收数据 (可在定时器中调用) */
void uart_receive_data(uint8_t data) {
    if (uart.fifo_enabled) {
        if (!fifo_is_full(uart.rx_fifo, uart.rx_fifo_count)) {
            fifo_put(uart.rx_fifo, &uart.rx_fifo_head, &uart.rx_fifo_count, data);
            uart.regs[UART_LSR] |= LSR_DR;
            uart_update_irq();
        } else {
            uart.regs[UART_LSR] |= LSR_OE;  // 溢出错误
            uart_update_irq();
        }
    } else {
        if (!(uart.regs[UART_LSR] & LSR_DR)) {
            uart.regs[UART_RBR] = data;
            uart.regs[UART_LSR] |= LSR_DR;
            uart_update_irq();
        } else {
            uart.regs[UART_LSR] |= LSR_OE;  // 溢出错误
            uart_update_irq();
        }
    }
}

/* 获取中断状态 (供CPU查询) */
bool uart_irq_pending(void) {
    return uart.interrupt_pending;
}

/* 调试函数 */
void uart_debug_print(void) {
    printf("UART Debug Info:\n");
    printf("  DLAB: %d, Divisor: %d\n", 
           !!(uart.regs[UART_LCR] & LCR_DLAB), uart.divisor);
    printf("  FIFO: %s, Trigger: %d\n", 
           uart.fifo_enabled ? "enabled" : "disabled", uart.trigger_level);
    printf("  RX FIFO: %d/%d\n", uart.rx_fifo_count, FIFO_SIZE);
    printf("  TX FIFO: %d/%d\n", uart.tx_fifo_count, FIFO_SIZE);
    printf("  Registers:\n");
    for (int i = 0; i < 8; i++) {
        printf("    [%d]: 0x%02X\n", i, uart.regs[i]);
    }
}