#!/usr/bin/env python3
"""Compile production bridge_echo.c + rx_guard.c + ptt.c; verifies 1..5000ms range,
rx_guard isolation, anti-loop settle, preemption, and watchdog."""
from pathlib import Path
import os
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]

# Other bridge harnesses run with the factory-default echo setting (disabled).
ECHO_DISABLED = r'''
#include "bridge_echo.h"
void bridge_echo_init(void) {}
void bridge_echo_context(uint8_t mode, bool active) { (void)mode; (void)active; }
int64_t observed_cos_off_us;
uint32_t observed_cos_rx_ms;
uint8_t observed_cos_guard_outputs;
void bridge_echo_on_rx_end(uint8_t mode, uint32_t ms, const char *reason,
                           int64_t cos_off_us, uint32_t voice_generation, uint8_t cos_guard_outputs) {
    (void)mode; (void)reason; (void)voice_generation;
    observed_cos_off_us = cos_off_us;
    observed_cos_rx_ms = ms;
    observed_cos_guard_outputs = cos_guard_outputs;
}
void bridge_echo_cancel(void) {}
bool bridge_echo_waiting(void) { return false; }
bool bridge_echo_settling(void) { return false; }
'''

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
static inline void test_log(const char *tag,const char *fmt,...){(void)tag;(void)fmt;}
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
extern int64_t clock_us;
extern bool rf_pin;
static inline int64_t esp_timer_get_time(void) {return clock_us;}
static inline SemaphoreHandle_t xSemaphoreCreateMutexStatic(StaticSemaphore_t *p){return p;}
static inline SemaphoreHandle_t xSemaphoreCreateRecursiveMutexStatic(StaticSemaphore_t *p){return p;}
static inline int xSemaphoreTake(SemaphoreHandle_t p,int t){(void)p;(void)t;return 1;}
static inline int xSemaphoreGive(SemaphoreHandle_t p){(void)p;return 1;}
int xSemaphoreTakeRecursive(SemaphoreHandle_t p,int t);
int xSemaphoreGiveRecursive(SemaphoreHandle_t p);
static inline void vTaskDelay(int ms){clock_us+=(int64_t)ms*1000;}
void board_ptt_assert(bool on);
bool voice_rf_carrier_present(void);
bool voice_network_busy(void);
static inline int gpio_get_level(int pin){(void)pin;return !rf_pin;}
static inline bool sa818_cfg_tx_ready(void){return true;}
static inline esp_err_t nvs_open(const char *ns,int mode,nvs_handle_t *h){(void)ns;(void)mode;*h=1;return ESP_OK;}
esp_err_t nvs_get_blob(nvs_handle_t h,const char *key,void *out,size_t *n);
esp_err_t nvs_set_blob(nvs_handle_t h,const char *key,const void *data,size_t n);
static inline esp_err_t nvs_commit(nvs_handle_t h){(void)h;return ESP_OK;}
static inline void nvs_close(nvs_handle_t h){(void)h;}
'''

HARNESS = r'''
#include "stubs.h"
#include "rx_guard.h"
#include "bridge_echo.h"
#include "ptt.h"
#include <errno.h>
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>

int64_t clock_us = 1000000;
bool rf_pin;
static unsigned char saved_rg[64], saved_be[64];
static size_t saved_rg_size, saved_be_size;
static esp_err_t save_error;
static _Thread_local unsigned ptt_depth;
unsigned tx_timeout_seconds(void) {return 180;}
esp_err_t nvs_get_blob(nvs_handle_t h,const char *key,void *out,size_t *n){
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
esp_err_t nvs_set_blob(nvs_handle_t h,const char *key,const void *data,size_t n){
    (void)h;
    assert(ptt_depth == 0);
    if (save_error) { return save_error; }
    if (!strcmp(key, "rxguard1")) { memcpy(saved_rg, data, n); saved_rg_size = n; return ESP_OK; }
    if (!strcmp(key, "brecho1")) { memcpy(saved_be, data, n); saved_be_size = n; return ESP_OK; }
    return ESP_FAIL;
}
static void advance_ms(int ms) { clock_us += (int64_t)ms * 1000; }
static bool carrier_present, network_busy;
bool voice_rf_carrier_present(void) { return carrier_present; }
bool voice_network_busy(void) { return network_busy; }

static void end_rx(uint8_t mode, uint32_t ms, const char *reason) {
    bridge_echo_on_rx_end(mode, ms, reason, clock_us, ptt_voice_generation(NULL, NULL), 0);
}

/* A second thread attempts cancellation just before the echo requests the
 * pad. Resume the tick only once cancellation has finished or actually
 * blocked on the PTT control mutex. This covers either ordering without sleeps. */
static pthread_mutex_t ptt_mutex = PTHREAD_MUTEX_INITIALIZER;
static void (*cancel_action)(void);
static atomic_bool begin_cancel, cancel_blocked, cancel_returned;
int xSemaphoreTakeRecursive(SemaphoreHandle_t p,int t) {
    (void)p; (void)t;
    if (ptt_depth++ == 0) {
        int err = pthread_mutex_trylock(&ptt_mutex);
        if (err == EBUSY) {
            atomic_store(&cancel_blocked, true);
            err = pthread_mutex_lock(&ptt_mutex);
        }
        assert(err == 0);
    }
    return 1;
}
int xSemaphoreGiveRecursive(SemaphoreHandle_t p) {
    (void)p; assert(ptt_depth);
    if (--ptt_depth == 0) { assert(pthread_mutex_unlock(&ptt_mutex) == 0); }
    return 1;
}
void board_ptt_assert(bool on) {
    assert(!on || !atomic_load(&cancel_returned));
    rf_pin = on;
}
bool scheduled_echo_key(bool on, uint32_t ms) {
    if (on && cancel_action) {
        atomic_store(&begin_cancel, true);
        while (!atomic_load(&cancel_blocked) && !atomic_load(&cancel_returned)) { sched_yield(); }
    }
    return ptt_echo_key(on, ms);
}
static void *cancel_task(void *unused) {
    (void)unused;
    while (!atomic_load(&begin_cancel)) { sched_yield(); }
    cancel_action();
    atomic_store(&cancel_returned, true);
    return NULL;
}
static void disable_echo(void) { assert(bridge_echo_configure(1, "0,10,300") == ESP_OK); }
static void stop_bridge(void) { bridge_echo_context(1, false); }
static void check_cancel(void (*cancel)(void)) {
    bridge_echo_context(1, true);
    assert(bridge_echo_configure(1, "1,10,300") == ESP_OK);
    end_rx(1, 400, "cos");
    assert(bridge_echo_waiting());
    advance_ms(10);
    cancel_action = cancel;
    atomic_store(&begin_cancel, false);
    atomic_store(&cancel_blocked, false);
    pthread_t thread;
    assert(pthread_create(&thread, NULL, cancel_task, NULL) == 0);
    bridge_echo_tick();
    assert(pthread_join(thread, NULL) == 0);
    cancel_action = NULL;
    assert(atomic_load(&cancel_returned) && !rf_pin && !ptt_echo_keyed());
    advance_ms(500);
    bridge_echo_tick();
    assert(!rf_pin && !bridge_echo_keyed() && !bridge_echo_waiting());
    atomic_store(&cancel_returned, false);

    /* Cancellation wins outright before a later overdue tick. */
    bridge_echo_context(1, true);
    assert(bridge_echo_configure(1, "1,10,300") == ESP_OK);
    end_rx(1, 400, "cos");
    assert(bridge_echo_waiting());
    cancel();
    atomic_store(&cancel_returned, true);
    advance_ms(500);
    bridge_echo_tick();
    assert(!rf_pin && !bridge_echo_keyed() && !bridge_echo_waiting());
    atomic_store(&cancel_returned, false);
}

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
    end_rx(1, 50, "cos");
    assert(!bridge_echo_waiting());
    end_rx(1, 500, "rx_guard");
    assert(!bridge_echo_waiting());

    /* Genuine RF->NET speech ends on cos -> wait 200ms -> key 300ms -> settle 150ms */
    end_rx(1, 400, "cos");
    assert(bridge_echo_waiting() && !rf_pin);
    save_error = ESP_FAIL;
    assert(bridge_echo_configure(1, "0,200,300") == ESP_FAIL);
    save_error = ESP_OK;
    assert(bridge_echo_waiting()); /* Failed to persist disable; it was never committed. */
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
    end_rx(1, 400, "cos");
    assert(!bridge_echo_waiting() && bridge_echo_settling());
    advance_ms(150); bridge_echo_tick();
    assert(!bridge_echo_settling());

    /* During rx_guard inhibit after network TX, RF end must NOT arm echo */
    assert(ptt_source_key(PTT_OWNER_NETWORK, 1, true));
    assert(rf_pin);
    advance_ms(100);
    ptt_bridge_key(false);
    assert(!rf_pin && rx_guard_blocked() == 7);
    end_rx(1, 400, "cos");
    assert(!bridge_echo_waiting());
    advance_ms(2000);
    assert(rx_guard_blocked() == 0);

    /* Preemption: NETWORK claims PTT while echo is keyed -> echo yields immediately */
    end_rx(1, 400, "cos");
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
    end_rx(1, 400, "cos");
    advance_ms(10); bridge_echo_tick();
    assert(rf_pin && ptt_echo_keyed());
    advance_ms(5000); ptt_tick();
    assert(!rf_pin && !ptt_echo_keyed() && rx_guard_blocked() == 0);
    bridge_echo_tick();
    advance_ms(150); bridge_echo_tick();

    /* Tail time counts toward the delay. Edits do not change an armed shot. */
    rx_guard_context(2, true);
    bridge_echo_context(2, true);
    assert(bridge_echo_configure(2, "1,1200,1500") == ESP_OK);
    int64_t cos_off = clock_us - 400000;
    bridge_echo_on_rx_end(2, 400, "cos", cos_off, ptt_voice_generation(NULL, NULL), 0);
    assert(bridge_echo_deadline_us() == cos_off + 1200000);
    bridge_echo_config_t committed;
    assert(bridge_echo_configure_readback(2, "1,100,300", &committed) == ESP_OK);
    assert(committed.enabled && committed.delay_ms == 100 && committed.duration_ms == 300);
    advance_ms(799); bridge_echo_tick(); assert(!rf_pin);
    advance_ms(1); bridge_echo_tick(); assert(rf_pin);
    advance_ms(1499); ptt_tick(); assert(rf_pin);
    advance_ms(1); ptt_tick();
    assert(!rf_pin && bridge_echo_settling()); /* Before bridge_echo_tick catches up. */
    bridge_echo_tick();
    bridge_echo_status(&st);
    assert(st.last.cos_off_us == cos_off && st.last.rfnet_end_us == cos_off + 400000);
    assert(st.last.target_us == cos_off + 1200000 && st.last.rf_on_us == st.last.target_us);
    assert(st.last.rf_off_us == st.last.rf_on_us + 1500000 && st.last.reason == BRIDGE_ECHO_EVENT_COMPLETED);
    advance_ms(150); bridge_echo_tick();

    /* Tail longer than the delay starts at completion, without extra delay. */
    cos_off = clock_us - 250000;
    bridge_echo_on_rx_end(2, 400, "cos", cos_off, ptt_voice_generation(NULL, NULL), 0);
    assert(bridge_echo_deadline_us() == clock_us);
    bridge_echo_tick(); assert(rf_pin);
    advance_ms(300); ptt_tick(); bridge_echo_tick();
    advance_ms(150); bridge_echo_tick();

    /* Whole real transmission inside WAITING invalidates this shot, even if
     * its source is filtered or the guard is disabled. */
    assert(rx_guard_configure(2, "1,2000,4,7") == ESP_OK);
    assert(bridge_echo_configure(2, "1,1000,300") == ESP_OK);
    end_rx(2, 400, "cos");
    advance_ms(100); assert(ptt_source_key(PTT_OWNER_NETWORK, 1, true));
    advance_ms(100); ptt_bridge_key(false); assert(!rf_pin && !rx_guard_blocked());
    advance_ms(800); bridge_echo_tick();
    bridge_echo_status(&st);
    assert(!rf_pin && st.last.reason == BRIDGE_ECHO_EVENT_VOICE_BUSY);

    /* A real over inside COS-to-tail-drain also invalidates the shot. */
    cos_off = clock_us;
    const uint32_t old_generation = ptt_voice_generation(NULL, NULL);
    assert(ptt_claim(PTT_OWNER_SDR, 19));
    ptt_release(PTT_OWNER_SDR, 19);
    advance_ms(200);
    bridge_echo_on_rx_end(2, 400, "cos", cos_off, old_generation, 0);
    bridge_echo_status(&st);
    assert(!bridge_echo_waiting() && st.last.reason == BRIDGE_ECHO_EVENT_VOICE_BUSY);

    /* Any active output mask prevents the echo from clearing the guard. */
    const char *guards[] = {"1,200,1,1", "1,200,1,2", "1,200,1,4"};
    for (unsigned i = 0; i < sizeof(guards) / sizeof(guards[0]); ++i) {
        assert(rx_guard_configure(2, guards[i]) == ESP_OK);
        assert(ptt_source_key(PTT_OWNER_NETWORK, 1, true));
        ptt_bridge_key(false);
        end_rx(2, 400, "cos");
        bridge_echo_status(&st);
        assert(st.last.reason == BRIDGE_ECHO_EVENT_RX_GUARD && !bridge_echo_waiting());
        assert(rx_guard_blocked() == (1u << i) && !rf_pin);
        advance_ms(200);
        bridge_echo_tick(); assert(!rf_pin);
    }

    /* RF->NET itself is allowed with only the speaker or app guarded.
     * The guard at COS must still suppress the return after a long network tail. */
    for (unsigned i = 1; i < sizeof(guards) / sizeof(guards[0]); ++i) {
        assert(rx_guard_configure(2, guards[i]) == ESP_OK);
        assert(ptt_source_key(PTT_OWNER_NETWORK, 1, true));
        ptt_bridge_key(false);
        uint8_t guard_outputs = 0;
        const uint32_t generation = ptt_voice_generation(&cos_off, &guard_outputs);
        assert(guard_outputs == (1u << i));
        advance_ms(250);
        assert(rx_guard_blocked() == 0);
        bridge_echo_on_rx_end(2, 400, "cos", cos_off, generation, guard_outputs);
        bridge_echo_status(&st);
        assert(!bridge_echo_waiting() && st.last.reason == BRIDGE_ECHO_EVENT_RX_GUARD);
        advance_ms(1000); bridge_echo_tick(); assert(!rf_pin);
    }

    end_rx(2, 400, "cos");
    carrier_present = true;
    advance_ms(1000); bridge_echo_tick();
    carrier_present = false;
    bridge_echo_status(&st);
    assert(!rf_pin && st.last.reason == BRIDGE_ECHO_EVENT_RF_CARRIER);

    rx_guard_context(1, true);
    check_cancel(bridge_echo_cancel);
    check_cancel(disable_echo);
    check_cancel(stop_bridge);
    bridge_echo_context(1, true);
    end_rx(1, 400, "cos");
    advance_ms(10); bridge_echo_tick();
    assert(ptt_echo_keyed() && ptt_source_key(PTT_OWNER_NETWORK, 1, true));
    bridge_echo_cancel();
    assert(rf_pin && ptt_owner() == PTT_OWNER_NETWORK); /* Cancel never unkeys real voice. */
    ptt_bridge_key(false);
    puts("PASS: bridge_echo timing, guard, preemption, watchdog, cancellation at PTT commit");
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
        for name in ("esp_err.h", "esp_timer.h", "esp_log.h", "board_hw.h", "sa818_cfg.h", "nvs.h", "voice.h",
                     "freertos/FreeRTOS.h", "freertos/semphr.h", "freertos/task.h"):
            (directory / name).write_text('#include "stubs.h"\n', encoding="utf-8")
        (directory / "test.c").write_text(HARNESS, encoding="utf-8")
        (directory / "echo_under_test.c").write_text(
            '#define ptt_echo_key scheduled_echo_key\n#include "bridge_echo.c"\n', encoding="utf-8")
        exe = directory / "test.exe"
        env = dict(os.environ, TEMP=temp, TMP=temp, TMPDIR=temp)
        subprocess.run([shutil.which("gcc"), "-std=c11", "-Wall", "-Wextra", "-Werror", "-Wno-unused-variable",
                        "-pthread", "-I", temp, str(directory / "test.c"), str(directory / "rx_guard.c"),
                        str(directory / "ptt.c"), str(directory / "echo_under_test.c"),
                        "-o", str(exe)], check=True, env=env)
        subprocess.run([str(exe)], check=True, timeout=15)

if __name__ == "__main__":
    main()
