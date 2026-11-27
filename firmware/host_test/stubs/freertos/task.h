#pragma once
#include <stdint.h>
#define pdTRUE 1
#define pdFALSE 0
#define pdMS_TO_TICKS(ms) (ms)
typedef void *TaskHandle_t;
extern int hf_notifies;           // task notifications given to the live waiter (host_test/store_host.c)
extern int hf_waits;
static inline int xTaskNotifyGive(TaskHandle_t t) { (void)t; hf_notifies++; return 1; }
static inline uint32_t ulTaskNotifyTake(int clear, uint32_t ticks) { (void)clear; (void)ticks; hf_waits++; return 0; }
static inline void vTaskDelay(uint32_t ticks) { (void)ticks; }
