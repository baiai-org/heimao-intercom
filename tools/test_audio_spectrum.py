"""Check spectrum routing and the PCM cursor with the production board code."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / "firmware/main"

STUBS = r"""
#include "audio_spectrum.h"
#include <assert.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#define AUDIO_SAMPLE_RATE_HZ 16000
#define MALLOC_CAP_SPIRAM 1
#define MALLOC_CAP_8BIT 2
#define pdTRUE 1
#define pdMS_TO_TICKS(ms) (ms)

typedef bool StaticSemaphore_t;
typedef StaticSemaphore_t *SemaphoreHandle_t;
static uint32_t clock_ms = 1000;
static int64_t esp_timer_get_time(void) { return 1000 * clock_ms; }
static uint32_t esp_random(void) { return 100; }
static unsigned allocations, fail_allocation, outstanding;
static void *heap_caps_calloc(size_t n, size_t size, int caps)
{
    (void)caps;
    if (++allocations == fail_allocation) { return NULL; }
    void *ptr = calloc(n, size);
    if (ptr) { ++outstanding; }
    return ptr;
}
static void heap_caps_free(void *ptr)
{
    if (ptr) { assert(outstanding); --outstanding; }
    free(ptr);
}
static SemaphoreHandle_t xSemaphoreCreateMutexStatic(StaticSemaphore_t *lock) { return lock; }
static int xSemaphoreTake(SemaphoreHandle_t lock, int ticks)
{
    if (*lock) { assert(ticks == 0); return 0; }
    *lock = true;
    return pdTRUE;
}
static void xSemaphoreGive(SemaphoreHandle_t lock) { assert(*lock); *lock = false; }
"""

TEST = r"""
static uint32_t read_le32(const uint8_t *data)
{
    return data[0] | (uint32_t)data[1] << 8 | (uint32_t)data[2] << 16 | (uint32_t)data[3] << 24;
}

int main(void)
{
    audio_spectrum_init();
    static uint8_t reply[SPECTRUM_REPLY_BYTES];
    int16_t block[320] = {0};
    audio_spectrum_tap(SPECTRUM_RF_SPEAKER, block, 320);
    assert(!s_state);
    for (unsigned fail = 1; fail <= 2; ++fail) {
        allocations = 0;
        fail_allocation = fail;
        assert(audio_spectrum_read(0, 0, false, SPECTRUM_AUTO, reply) == 0);
        assert(outstanding == 0 && !s_state && !s_taps && !leased(clock_ms));
        audio_spectrum_tap(SPECTRUM_RF_SPEAKER, block, 320);
        assert(atomic_load(&s_tap_head) == 0);
    }
    fail_allocation = 0;
    assert(audio_spectrum_read(0, 0, false, SPECTRUM_AUTO, reply) == SPECTRUM_HEADER_BYTES);
    assert(outstanding == 2 && leased(clock_ms));
    puts("PASS: either allocation can fail without retained memory or an active lease; retry succeeds");
    assert(!memcmp(reply, "APC\x03", 4) && !read_le32(reply + 36));
    clock_ms += 20;
    audio_spectrum_tap(SPECTRUM_RF_SPEAKER, block, 320);
    clock_ms += 20;
    audio_spectrum_tap_session(SPECTRUM_RF_MQTT, 42, block, 320);
    audio_spectrum_read(0, 0, false, SPECTRUM_AUTO, reply);
    assert(read_le32(reply + 36) == SPECTRUM_RF_MQTT);
    assert(read_le32(reply + 64) == 42 && read_le32(reply + 84) == 1);
    clock_ms += 250;
    for (audio_spectrum_path_t path = 1; path < SPECTRUM_PATH_COUNT; ++path) {
        audio_spectrum_tap(path, block, 320);
    }
    audio_spectrum_read(0, 0, false, SPECTRUM_AUTO, reply);
    assert(read_le32(reply + 12) == (1u << SPECTRUM_PATH_COUNT) - 2);
    assert(read_le32(reply + 36) == SPECTRUM_MIC_RF);
    const uint32_t old_gen = read_le32(reply + 8);
    assert(audio_spectrum_read(0, 0, true, SPECTRUM_MQTT_RF, reply) == SPECTRUM_HEADER_BYTES);
    assert(read_le32(reply + 36) == SPECTRUM_MQTT_RF && read_le32(reply + 8) != old_gen);
    const uint32_t gen = read_le32(reply + 8);
    for (unsigned frame = 0; frame < 90; ++frame) {
        for (unsigned i = 0; i < 320; ++i) block[i] = (int16_t)(frame * 320 + i);
        clock_ms += 20;
        audio_spectrum_tap(SPECTRUM_MQTT_RF, block, 320);
        audio_spectrum_tap(SPECTRUM_MIC_RF, block, 320);
        if (frame % 10 == 0) { audio_spectrum_read(0, 0, false, SPECTRUM_AUTO, reply); }
    }
    audio_spectrum_read(0, 0, false, SPECTRUM_AUTO, reply);
    assert(s_state->next == 28800 && s_state->segment_count == 1);
    /* Check a complete contiguous reply crossing physical ring wrap. */
    size_t len = audio_spectrum_read(23995, gen, false, SPECTRUM_AUTO, reply);
    assert(len == SPECTRUM_HEADER_BYTES + 2 * 4805);
    assert(read_le32(reply + 24) == 23995 && read_le32(reply + 28) == 28800);
    for (unsigned i = 0; i < 4805; ++i) {
        const unsigned j = SPECTRUM_HEADER_BYTES + 2 * i;
        assert((unsigned)(reply[j] | reply[j + 1] << 8) == 23995 + i);
    }
    audio_spectrum_read(10, gen, false, SPECTRUM_AUTO, reply);
    assert(read_le32(reply + 24) == 28800 - JOIN_SAMPLES);
    assert(read_le32(reply + 48) == REPLY_OVERRUN);
    assert(audio_spectrum_read(28800, gen, false, SPECTRUM_AUTO, reply) == SPECTRUM_HEADER_BYTES);
    /* Queue overflow produces one explicit gap without losing preceding PCM. */
    const unsigned tail = atomic_load_explicit(&s_tap_tail, memory_order_relaxed);
    atomic_store_explicit(&s_tap_head, tail + TAP_SLOT_COUNT, memory_order_relaxed);
    clock_ms += 20;
    audio_spectrum_tap(SPECTRUM_MQTT_RF, block, 320);
    atomic_store_explicit(&s_tap_head, tail, memory_order_relaxed);
    clock_ms += 20;
    audio_spectrum_tap(SPECTRUM_MQTT_RF, block, 320);
    audio_spectrum_read(27840, gen, false, SPECTRUM_AUTO, reply);
    assert(read_le32(reply + 8) == gen && read_le32(reply + 32) == 960 &&
           read_le32(reply + 44) == 28800 && read_le32(reply + 48) == 0);
    audio_spectrum_read(28800, gen, false, SPECTRUM_AUTO, reply);
    assert(read_le32(reply + 24) == 29120 && read_le32(reply + 32) == 320 &&
           read_le32(reply + 40) == 1 && read_le32(reply + 48) == REPLY_GAP &&
           read_le32(reply + 52) == 320 && read_le32(reply + 76) == 320 &&
           read_le32(reply + 80) == 1);
    for (unsigned i = 0; i < 60; ++i) {
        clock_ms += 20;
        audio_spectrum_tap(SPECTRUM_MQTT_RF, block, 320);
    }
    audio_spectrum_read(29440, gen, false, SPECTRUM_AUTO, reply);
    assert(read_le32(reply + 8) == gen && read_le32(reply + 24) == 29440 &&
           read_le32(reply + 28) == 48640 && read_le32(reply + 32) == SPECTRUM_MAX_SAMPLES);
    clock_ms += 2500;
    audio_spectrum_tap(SPECTRUM_MQTT_RF, block, 320);
    assert(s_state->next == 48640);
    audio_spectrum_read(43520, gen, false, SPECTRUM_AUTO, reply);
    assert(read_le32(reply + 36) == SPECTRUM_MQTT_RF && read_le32(reply + 32) == 5120 &&
           read_le32(reply + 60) == 1);
    clock_ms += 20;
    audio_spectrum_tap(SPECTRUM_MQTT_RF, block, 320);
    audio_spectrum_read(48640, gen, false, SPECTRUM_AUTO, reply);
    assert(read_le32(reply + 8) == gen && read_le32(reply + 48) & REPLY_OVERRUN);
    assert(read_le32(reply + 56) == 1);
    /* r11-131: delayed HTTP poll (> ACTIVE_MS) with dual-path TX must NOT
     * ping-pong path/generation or overflow 192-slot PSRAM tap queue. */
    audio_spectrum_read(0, 0, true, SPECTRUM_AUTO, reply);
    clock_ms += 400;
    audio_spectrum_tap(SPECTRUM_MIC_MQTT, block, 256);
    audio_spectrum_tap(SPECTRUM_MIC_RF, block, 256);
    audio_spectrum_read(0, 0, false, SPECTRUM_AUTO, reply);
    const uint32_t tx_gen = read_le32(reply + 8);
    assert(read_le32(reply + 36) == SPECTRUM_MIC_RF);
    const uint32_t tx_after = read_le32(reply + 28);
    const uint32_t ovf_before = read_le32(reply + 40);
    for (unsigned frame = 0; frame < 40; ++frame) {
        clock_ms += 16; /* 640 ms total (> ACTIVE_MS) before reading */
        audio_spectrum_tap(SPECTRUM_MIC_MQTT, block, 256);
        audio_spectrum_tap(SPECTRUM_MIC_RF, block, 256);
    }
    audio_spectrum_read(tx_after, tx_gen, false, SPECTRUM_AUTO, reply);
    assert(read_le32(reply + 8) == tx_gen);
    assert(read_le32(reply + 36) == SPECTRUM_MIC_RF);
    assert(read_le32(reply + 40) == ovf_before);
    assert(read_le32(reply + 28) == tx_after + 40 * 256);
    /* r11-131: bursty 240 ms remote-TX gap (< PAUSE_MS=360) must NOT create
     * a false GAP_TIME_PAUSE or increment pauses. */
    const uint32_t pauses_before = read_le32(reply + 56);
    const uint32_t next_after = read_le32(reply + 28);
    clock_ms += 240;
    audio_spectrum_tap(SPECTRUM_MIC_RF, block, 320);
    audio_spectrum_read(next_after, tx_gen, false, SPECTRUM_AUTO, reply);
    assert(read_le32(reply + 8) == tx_gen);
    assert((read_le32(reply + 48) & REPLY_GAP) == 0);
    assert(read_le32(reply + 56) == pauses_before);
    /* r11-132: MQTT analog bridge RF->MQTT + concurrent RF_SPEAKER with 260 ms
     * HTTP poll delay (> ACTIVE_MS=180, <= PAUSE_MS=360) and catch-up read must
     * keep REPLY_BRIDGE asserted without dropping or splitting the stream. */
    audio_spectrum_read(0, 0, true, SPECTRUM_AUTO, reply);
    clock_ms += 400;
    const uint32_t bridge_sess = 1; /* first over after boot uses non-zero session */
    for (unsigned frame = 0; frame < 4; ++frame) {
        clock_ms += 16;
        audio_spectrum_tap_session(SPECTRUM_RF_MQTT, bridge_sess, block, 256);
        audio_spectrum_tap(SPECTRUM_RF_SPEAKER, block, 256);
    }
    audio_spectrum_read(0, 0, false, SPECTRUM_AUTO, reply);
    const uint32_t br_gen = read_le32(reply + 8);
    const uint32_t br_after = read_le32(reply + 28);
    assert(read_le32(reply + 36) == SPECTRUM_RF_MQTT);
    assert((read_le32(reply + 48) & REPLY_BRIDGE) != 0);
    assert(read_le32(reply + 64) == bridge_sess && read_le32(reply + 84) == 1);
    /* Simulate 260 ms poll stall after last RF->MQTT block: REPLY_BRIDGE stays set. */
    clock_ms += 260;
    audio_spectrum_read(br_after, br_gen, false, SPECTRUM_AUTO, reply);
    assert(read_le32(reply + 8) == br_gen);
    assert(read_le32(reply + 36) == SPECTRUM_RF_MQTT);
    assert((read_le32(reply + 48) & REPLY_BRIDGE) != 0);
    /* Simulate 500 ms stall with buffered bridge catch-up samples (> PAUSE_MS):
     * returning buffered bridge PCM still keeps REPLY_BRIDGE set. */
    clock_ms += 16;
    for (unsigned frame = 0; frame < 10; ++frame) {
        clock_ms += 16;
        audio_spectrum_tap_session(SPECTRUM_RF_MQTT, bridge_sess, block, 256);
        audio_spectrum_tap(SPECTRUM_RF_SPEAKER, block, 256);
    }
    clock_ms += 500;
    audio_spectrum_read(br_after, br_gen, false, SPECTRUM_AUTO, reply);
    assert(read_le32(reply + 32) > 0);
    assert(read_le32(reply + 36) == SPECTRUM_RF_MQTT);
    assert((read_le32(reply + 48) & REPLY_BRIDGE) != 0);
    /* r11-147: RF_MQTT priority beats RF_SPEAKER, audio_spectrum_active() tracks
     * lease state, and 512-slot PSRAM tap queue absorbs 1.5 s of 3-slot/16 ms
     * denoised bridge + speaker burst without overflow. */
    assert(audio_spectrum_active());
    const uint32_t ovf_r147 = read_le32(reply + 40);
    for (unsigned frame = 0; frame < 95; ++frame) {
        clock_ms += 16; /* ~1.52 s burst with 2 denoised + 1 speaker taps/block = 285 slots */
        audio_spectrum_tap_session(SPECTRUM_RF_MQTT, bridge_sess, block, 160);
        audio_spectrum_tap_session(SPECTRUM_RF_MQTT, bridge_sess, block, 96);
        audio_spectrum_tap(SPECTRUM_RF_SPEAKER, block, 256);
    }
    audio_spectrum_read(0, 0, false, SPECTRUM_AUTO, reply);
    assert(read_le32(reply + 36) == SPECTRUM_RF_MQTT);
    assert(read_le32(reply + 40) == ovf_r147);
    clock_ms += LEASE_MS + 100;
    assert(!audio_spectrum_active());
    puts("PASS: routing, ring wrap, 960 samples preserved across a 20 ms miss, 1200 ms catch-up, lease recovery, delayed dual-path TX, burst gap tolerance, MQTT bridge REPLY_BRIDGE stability and r11-147 burst capacity");
    return 0;
}
"""


def main():
    production = (MAIN / "audio_spectrum.c").read_text(encoding="utf-8")
    source = "\n".join(line for line in production.splitlines() if not line.startswith("#include"))
    scratch = ROOT / ".tmp"
    scratch.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="spectrum-", dir=scratch) as directory:
        folder = Path(directory)
        test = folder / "test.c"
        test.write_text(STUBS + source + TEST, encoding="utf-8")
        executable = folder / "test.exe"
        env = dict(os.environ, TMP=directory, TEMP=directory, TMPDIR=directory)
        subprocess.run([
            shutil.which("gcc"), "-std=c11", "-O2", "-Wall", "-Wextra",
            "-Wno-unused-parameter", "-Werror=implicit-function-declaration",
            "-I", str(MAIN), str(test), "-o", str(executable),
        ], env=env, check=True)
        subprocess.run([str(executable)], env=env, check=True)


if __name__ == "__main__":
    main()
