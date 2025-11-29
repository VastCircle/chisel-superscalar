#ifndef __PLIC_H__
#define __PLIC_H__

#include <common.h>

// PLIC 初始化
void init_plic();

// 中断管理
void plic_raise_interrupt(int irq_id);
void plic_clear_interrupt(int irq_id);
bool plic_is_interrupt_pending(int irq_id);

// 优先级管理
uint32_t plic_get_priority(int irq_id);
void plic_set_priority(int irq_id, uint32_t priority);

// 调试功能
void plic_dump_state();

// 中断源定义
#define PLIC_UART0_IRQ    10
#define PLIC_UART1_IRQ    11
#define PLIC_SPI_IRQ      12
#define PLIC_GPIO_IRQ     13
#define PLIC_TIMER_IRQ    14
#define PLIC_DMA_IRQ      15

#endif
