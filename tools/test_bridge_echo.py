#!/usr/bin/env python3
"""Compile production bridge_echo.c + rx_guard.c + ptt.c; verifies 1..5000ms range,
rx_guard isolation, anti-loop settle, preemption, and watchdog."""
from pathlib import Path
import os
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
STUBS = r'''
#pragma once
#include <assert.h>
#include <stdbool.h>
#include <stdint.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>
typedef int esp_err_t;
#define ESP_OK 0
#define ESP_ERR_INVALID_ARG 1
#define ESP_ERR_INVALID_STATE 2
#define ESP_FAIL 3
#define NVS_READONLY 0
#define NVS_READWRITE 1
static void test_log(const char *tag,const char *fmt,...){(void)tag;(void)fmt;}
#define ESP_LOGI(...) test_log(__VA_ARGS__)
#define ESP_LOGW(...) test_log(__VA_ARGS__)
#define ESP_LOGE(...) test_log(__VA_ARGS__)
#define portMAX_DELAY 0
#define portMUX_INITIALIZER_UNLOCKED 0
#define taskENTER_CRITICAL(p) ((void)(p))
#define taskEXIT_CRITICAL(p) ((void)(p))
#define portENTER_CRITICAL(p) ((void)(p))
#define portEXIT_CRITICAL(p) ((void)(p))
#define pdMS_TO_TICKS(n) (n)
#define PIN_SA818_PTT 12
typedef int portMUX_TYPE;
typedef int StaticSemaphore_t;
typedef int *SemaphoreHandle_t;
typedef int nvs_handle_t;
static int64_t clock_us = 1000000;
static bool rf_pin;
static esp_err_t save_error;
static unsigned char saved_rg[64], saved_be[64];
static size_t saved_rg_size, saved_be_size;
static int64_t esp_timer_get_time(void) {return clock_us;}
unsigned tx_timeout_seconds(void) {return 180;}
static SemaphoreHandle_t xSemaphoreCreateMutexStatic(StaticSemaphore_t *p){return p;}
static SemaphoreHandle_t xSemaphoreCreateRecursiveMutexStatic(StaticSemaphore_t *p){return p;}
static int xSemaphoreTake(SemaphoreHandle_t p,int t){(void)p;(void)t;return 1;}
static int xSemaphoreGive(SemaphoreHandle_t p){(void)p;return 1;}
static int xSemaphoreTakeRecursive(SemaphoreHandle_t p,int t){return xSemaphoreTake(p,t);}
static int xSemaphoreGiveRecursive(SemaphoreHandle_t p){return xSemaphoreGive(p);}
static void vTaskDelay(int ms){clock_us+=(int64_t)ms*1000;}
static void board_ptt_assert(bool on){rf_pin=on;}
static int gpio_get_level(int pin){(void)pin;return !rf_pin;}
static bool sa818_cfg_tx_ready(void){return true;}
static esp_err_t nvs_open(const char *ns,int mode,nvs_handle_t *h){(void)ns;(void)mode;*h=1;return ESP_OK;}
static esp_err_t nvs_get_blob(nvs_handle_t h,const char *key,void *out,size_t *n){
    (void)h;
    if (!strcmp(key, "rxguard1")) {
        if (!saved_rg_size) return ESP_FAIL;
        memcpy(out, saved_rg, saved_rg_size); *n = saved_rg_size; return ESP_OK;
    }
    if (!strcmp(key, "brecho1")) {
        if (!saved_be_size) return ESP_FAIL;
        memcpy(out, saved_be, saved_be_size); *n = saved_be_size; return ESP_OK;
    }
    return ESP_FAIL;
}
static esp_err_t nvs_set_blob(nvs_handle_t h,const char *key,const void *data,size_t n){
    (void)h;
    if (save_error) return save_error;
    if (!strcmp(key, "rxguard1")) { memcpy(saved_rg, data, n); saved_rg_size = n; return ESP_OK; }
    if (!strcmp(key, "brecho1")) { memcpy(saved_be, data, n); saved_be_size = n; return ESP_OK; }
    return ESP_FAIL;
}
static esp_err_t nvs_commit(nvs_handle_t h){(void)h;return save_error;}
static void nvs_close(nvs_handle_t h){(void)h;}
'''

HARNESS = r'''
#include "rx_guard.c"
#include "ptt.c"
#include "bridge_echo.c"

static void advance_ms(int ms) { clock_us += (int64_t)ms * 1000; }

int main(void) {
    rx_guard_init();
    ptt_init();
    bridge_echo_init();
    rx_guard_context(1, true);
    bridge_echo_context(1, true);

    /* Strict parser & 1..5000 ms bounds */
    const char *bad[] = {"", "2,100,100", "1,0,100", "1,100,0", "1,5001,100", "1,100,5001", "1,-1,100", "1,100", "1,100,100,1"};
    for (unsigned i = 0; i < sizeof(bad)/sizeof(bad[0]); ++i) {
        assert(bridge_echo_configure(1, bad[i]) == ESP_ERR_INVALID_ARG);
    }
    assert(bridge_echo_configure(0, "1,100,100") == ESP_ERR_INVALID_ARG);
    assert(bridge_echo_configure(1, "1,1,5000") == ESP_OK);
    assert(bridge_echo_configure(2, "1,5000,1") == ESP_OK);

    /* Persistence across re-init */
    bridge_echo_init();
    bridge_echo_status_t st;
    bridge_echo_status(&st);
    assert(st.p2p.enabled == 1 && st.p2p.delay_ms == 1 && st.p2p.duration_ms == 5000);
    assert(st.relay.enabled == 1 && st.relay.delay_ms == 5000 && st.relay.duration_ms == 1);

    /* Enable rx_guard (2000ms) simultaneously to prove zero conflict */
    assert(rx_guard_configure(1, "1,2000,7,7") == ESP_OK);
    assert(bridge_echo_configure(1, "1,200,300") == ESP_OK);

    /* Short glitch (<80ms) or non-cos reason must NOT arm echo */
    bridge_echo_on_rx_end(1, 50, "cos");
    assert(!bridge_echo_waiting());
    bridge_echo_on_rx_end(1, 500, "rx_guard");
    assert(!bridge_echo_waiting());

    /* Genuine RF->NET speech ends on cos -> wait 200ms -> key 300ms -> settle 150ms */
    bridge_echo_on_rx_end(1, 400, "cos");
    assert(bridge_echo_waiting() && !rf_pin);
    advance_ms(199); bridge_echo_tick(); ptt_tick();
    assert(bridge_echo_waiting() && !rf_pin);
    advance_ms(1); bridge_echo_tick(); ptt_tick();
    assert(bridge_echo_keyed() && rf_pin && ptt_owner() == PTT_OWNER_ECHO);
    advance_ms(299); bridge_echo_tick(); ptt_tick();
    assert(bridge_echo_keyed() && rf_pin);
    advance_ms(1); bridge_echo_tick(); ptt_tick();
    assert(!rf_pin && !bridge_echo_keyed() && bridge_echo_settling());
    /* CRITICAL: pseudo-echo release must NOT trigger user rx_guard! */
    assert(rx_guard_blocked() == 0);
    /* During 150ms settle, another cos end cannot re-arm echo (anti-loop) */
    bridge_echo_on_rx_end(1, 400, "cos");
    assert(!bridge_echo_waiting() && bridge_echo_settling());
    advance_ms(150); bridge_echo_tick();
    assert(!bridge_echo_settling());

    /* During rx_guard inhibit after network TX, RF end must NOT arm echo */
    assert(ptt_source_key(PTT_OWNER_NETWORK, 1, true));
    assert(rf_pin);
    advance_ms(100);
    ptt_bridge_key(false);
    assert(!rf_pin && rx_guard_blocked() == 7);
    bridge_echo_on_rx_end(1, 400, "cos");
    assert(!bridge_echo_waiting());
    advance_ms(2000);
    assert(rx_guard_blocked() == 0);

    /* Preemption: NETWORK claims PTT while echo is keyed -> echo yields immediately */
    bridge_echo_on_rx_end(1, 400, "cos");
    advance_ms(200); bridge_echo_tick();
    assert(bridge_echo_keyed() && rf_pin && ptt_owner() == PTT_OWNER_ECHO);
    assert(ptt_source_key(PTT_OWNER_NETWORK, 1, true));
    assert(rf_pin && ptt_owner() == PTT_OWNER_NETWORK);
    bridge_echo_tick();
    assert(!bridge_echo_keyed());
    ptt_bridge_key(false);
    assert(!rf_pin && rx_guard_blocked() == 7); /* Real network TX DOES still arm rx_guard! */
    advance_ms(2000);

    /* Hard watchdog test at max 5000ms */
    assert(bridge_echo_configure(1, "1,10,5000") == ESP_OK);
    bridge_echo_on_rx_end(1, 400, "cos");
    advance_ms(10); bridge_echo_tick();
    assert(rf_pin && ptt_echo_keyed());
    advance_ms(5000); ptt_tick();
    assert(!rf_pin && !ptt_echo_keyed() && rx_guard_blocked() == 0);
    bridge_echo_tick();

    puts("PASS: bridge_echo 1..5000ms, rx_guard isolation, settle anti-loop, preemption, watchdog");
    return 0;
}
'''

def main():
    scratch = ROOT / ".tmp"
    scratch.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="bridge-echo-", dir=scratch) as temp:
        directory = Path(temp)
        (directory / "freertos").mkdir()
        for name in ("bridge_echo.c", "bridge_echo.h", "rx_guard.c", "rx_guard.h", "ptt.c", "ptt.h", "tx_timeout.h"):
            shutil.copy2(ROOT / "firmware/main" / name, directory / name)
        (directory / "stubs.h").write_text(STUBS, encoding="utf-8")
        for name in ("esp_err.h", "esp_timer.h", "esp_log.h", "board_hw.h", "sa818_cfg.h", "nvs.h",
                     "freertos/FreeRTOS.h", "freertos/semphr.h", "freertos/task.h"):
            (directory / name).write_text('#include "stubs.h"\n', encoding="utf-8")
        (directory / "test.c").write_text(HARNESS, encoding="utf-8")
        exe = directory / "test.exe"
        env = dict(os.environ, TEMP=temp, TMP=temp, TMPDIR=temp)
        subprocess.run([shutil.which("gcc"), "-std=c11", "-Wall", "-Wextra", "-Werror", "-Wno-unused-variable",
                        "-I", temp, str(directory / "test.c"), "-o", str(exe)], check=True, env=env)
        subprocess.run([str(exe)], check=True, timeout=15)

if __name__ == "__main__":
    main()
