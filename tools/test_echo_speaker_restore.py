#!/usr/bin/env python3
"""Simulate the analog monitor's amplifier handover after bridge pseudo-echo."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

from test_bridge_echo import STUBS


ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / "firmware" / "main"


def between(source, start, end):
    offset = source.index(start)
    return source[offset:source.index(end, offset)]


def monitor_fixture():
    voice = (MAIN / "voice.c").read_text(encoding="utf-8")
    board = (MAIN / "board_hw.c").read_text(encoding="utf-8")
    amp = between(board, "static void amp_apply_locked", "bool board_amp_is_muted")
    constants = [line for line in voice.splitlines()
                 if line.startswith(("#define BLOCK_FRAMES", "#define AMP_SETTLE_SAMPLES"))]
    denoise = between(voice, "typedef struct {\n    rf_denoise_level_t level;", "static bool speaker_denoise_route")
    cos = between(voice, "            if (s_sq_gpio >= 0) {\n", "            } else {\n\n            const bool audio_on")
    preview = between(voice, "            if (previewing) {\n", "            } else if (net_tailing)")
    preview_release = between(voice, "                if (s_preview_amp) {", "                /*\n                 * Analog bridge")
    bridge = between(voice, "                const size_t inj = voice_bridge_play", "\n            /*\n             * Which EQ bank")
    settle = between(voice, "            const bool echo_keyed = ptt_echo_keyed();", "            /*\n             * s_bypass_squelch")
    dac = between(voice, "            if (rf_audio && (!rf_profile_ready", "            if (denoise.active")
    return r'''
#include "stubs.h"
#include "bridge_echo.h"
#include "ptt.h"
#include "rx_guard.h"
#include <stdlib.h>
int64_t clock_us;
bool rf_pin;
void board_ptt_assert(bool on) { rf_pin = on; }
bool voice_rf_carrier_present(void) { return false; }
bool voice_network_busy(void) { return false; }
unsigned tx_timeout_seconds(void) { return 180; }
int xSemaphoreTakeRecursive(SemaphoreHandle_t p, int t) { (void)p; (void)t; return 1; }
int xSemaphoreGiveRecursive(SemaphoreHandle_t p) { (void)p; return 1; }
esp_err_t nvs_get_blob(nvs_handle_t h, const char *s, void *p, size_t *n) {
    (void)h; (void)s; (void)p; (void)n; return ESP_FAIL;
}
esp_err_t nvs_set_blob(nvs_handle_t h, const char *s, const void *p, size_t n) {
    (void)h; (void)s; (void)p; (void)n; return ESP_OK;
}
static bool s_amp_want, s_amp_muted, s_amp_on;
static struct {
    unsigned on_edges, off_edges, enable_requests, mute_requests;
    int64_t last_change_us;
} s_amp_diag;
static int s_amp_mux, amp_pin = 1;
#define PIN_AMP_SHDN 13
static void gpio_set_level(int gpio, int value) { assert(gpio == PIN_AMP_SHDN); amp_pin = value; }
''' + amp + r'''
#define AUDIO_SAMPLE_RATE_HZ 16000
''' + "\n".join(constants) + r'''
static bool s_mod_sq_open, s_bridge_inj_amp, s_preview_amp;
static bool raw_cos, s_amp_noise_test, s_inject_silent, network_pcm;
static int s_sq_gpio = 1, s_sq_gpio_run, s_amp_settle;
static bool s_blk_injected, s_blk_tx_processed, echo_amp_restore_pending;
typedef int gpio_num_t;
static int cos_gpio_level(int pin) { assert(pin == s_sq_gpio); return !raw_cos; }
#define gpio_get_level(pin) cos_gpio_level(pin)
static const char *TAG = "monitor";
static int netcom_mode(void) { return 1; }
static void sa818_cfg_arm_refresh(void) {}
static bool board_ptt_is_asserted(void) { return rf_pin; }
static size_t voice_bridge_play(int16_t *out, size_t m) {
    if (!network_pcm) { return 0; }
    for (size_t i = 0; i < m; ++i) { out[i] = -1200; }
    return m;
}
static bool voice_bridge_last_injection_preprocessed(void) { return false; }
typedef int rf_denoise_level_t;
#define RF_DENOISE_SPEAKER 1
static void rf_denoise_stop(int route) { (void)route; assert(0 && "denoise disabled"); }
''' + denoise + r'''
static speaker_denoise_t denoise;
static int monitor_block(bool cos_open, bool previewing) {
    raw_cos = cos_open;
    const int m = BLOCK_FRAMES;
    const int64_t block_start = clock_us;
    int64_t cos_off_us = 0;
    uint32_t cos_voice_generation = 0;
    uint8_t cos_guard_outputs = 0;
    const bool sdr_tailing = false;
    int16_t out[BLOCK_FRAMES];
    for (int i = 0; i < m; ++i) { out[i] = previewing ? 900 : cos_open ? 1200 : 0; }
    s_blk_injected = false;
    s_blk_tx_processed = false;
''' + cos + "}\n" + preview + "} else {\n" + preview_release + bridge + r'''
    const bool injected = s_blk_injected;
''' + settle + "const bool speaker_guard = (rx_blocked & RX_GUARD_OUT_SPK) != 0;\n" + dac + r'''
    return out[0];
}

int main(int argc, char **argv) {
    assert(argc == 3);
    const int cos_start_ms = atoi(argv[1]);
    const char *route = argv[2];
    const bool muted = !strcmp(route, "mute");
    const bool preview = !strcmp(route, "preview");
    const bool injection = !strcmp(route, "inject");
    const bool rekey = !strcmp(route, "rekey");

    clock_us = 1000000;
    rx_guard_init();
    assert(ptt_init() == ESP_OK);
    bridge_echo_init();
    rx_guard_context(1, true);
    bridge_echo_context(1, true);
    assert(bridge_echo_configure(1, "1,10,160") == ESP_OK);
    bridge_echo_on_rx_end(1, 300, "cos", clock_us, ptt_voice_generation(NULL, NULL), 0);
    assert(bridge_echo_waiting());
    for (int t = -170; t <= 832; ++t) {
        clock_us = 1000000 + 1000 * (t + 170);
        if (t % 10 == 0) { ptt_tick(); bridge_echo_tick(); }
        if (t == -160) { assert(rf_pin && ptt_echo_keyed()); }
        if (t == 0) { assert(!rf_pin && bridge_echo_settling()); }
        if (t == 150) { assert(!rf_pin && !bridge_echo_settling()); }
        if (t % 16 != 0) { continue; }
        if (muted && t == 128) { board_amp_mute_set(true); }
        if (muted && t == 320) { board_amp_mute_set(false); }
        if (rekey && t == 160) { ptt_bridge_key(true); assert(rf_pin); }
        if (rekey && t == 208) { ptt_bridge_key(false); assert(!rf_pin); }

        const bool cos_open = t >= cos_start_ms && (t <= 640 || t >= 752);
        const bool previewing = preview && t >= 144 && t < 208;
        network_pcm = injection && t >= 144 && t < 208;
        s_inject_silent = network_pcm;
        const int sample = monitor_block(cos_open, previewing);

        if (previewing) {
            assert(amp_pin == 0 && sample == 900);
        } else if (network_pcm) {
            assert(amp_pin == 1 && sample == -1200);
        } else if ((t >= 0 && t < 150) || (rekey && t >= 160 && t < 208)) {
            assert(amp_pin == 1 && sample == 0);
        }
        if (t == 160 && cos_start_ms < 0 && !preview && !injection && !rekey) {
            assert(s_amp_want && sample == 0); /* power-up guard */
        }
        if (t >= 256 && t <= 640) {
            assert(!rf_pin && !bridge_echo_settling());
            if (cos_start_ms <= 640) {
                assert(s_mod_sq_open && s_amp_want && sample == 1200);
                assert(amp_pin == (muted && t < 320 ? 1 : 0));
            } else {
                assert(!s_mod_sq_open && !s_amp_want && amp_pin == 1);
            }
        }
        if (t == 800) { assert(s_mod_sq_open && amp_pin == 0 && sample == 1200); }
    }
    printf("PASS: COS start %d ms, %s route\n", cos_start_ms, route);
    return 0;
}
'''


def main():
    sources = ("ptt.c", "bridge_echo.c", "rx_guard.c")
    headers = ("ptt.h", "bridge_echo.h", "rx_guard.h", "tx_timeout.h")
    stubs = ("esp_err.h", "esp_timer.h", "esp_log.h", "board_hw.h", "sa818_cfg.h",
             "nvs.h", "voice.h", "freertos/FreeRTOS.h", "freertos/semphr.h", "freertos/task.h")
    with tempfile.TemporaryDirectory(prefix="echo-speaker-") as temporary:
        scratch = Path(temporary)
        (scratch / "freertos").mkdir()
        for filename in (*sources, *headers):
            shutil.copyfile(MAIN / filename, scratch / filename)
        for filename in stubs:
            (scratch / filename).write_text('#include "stubs.h"\n', encoding="utf-8")
        (scratch / "stubs.h").write_text(STUBS, encoding="utf-8")
        (scratch / "monitor.c").write_text(monitor_fixture(), encoding="utf-8")
        executable = scratch / ("monitor.exe" if os.name == "nt" else "monitor")
        subprocess.run([os.environ.get("CC", "gcc"), "-std=c11", "-O2", "-I.", "monitor.c",
                        *sources, "-o", executable], cwd=scratch, check=True)
        for start, route in ((-32, "rf"), (-16, "rf"), (0, "rf"), (160, "rf"),
                             (752, "closed"), (-16, "mute"), (-16, "preview"),
                             (-16, "inject"), (-16, "rekey")):
            subprocess.run([executable, str(start), route], cwd=scratch, check=True)


if __name__ == "__main__":
    main()
