/* Browser PCM16 LE, mono, 16 kHz. RX/TX rings live in PSRAM.
 * PTT is explicit and independent of PCM amplitude. A page session and a
 * monotonic transmission ID isolate delayed HTTP/WS traffic. See sdr.h. */
#include "sdr.h"
#include "rx_guard.h"
#include "audio_i2s.h"   /* AUDIO_SAMPLE_RATE_HZ / AUDIO_PKT_SAMPLES */
#include "audio_spectrum.h"

#include <stdio.h>
#include <string.h>
#include <math.h>
#include <stdint.h>

#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "esp_random.h"
#include "freertos/FreeRTOS.h"
#include "freertos/portmacro.h"
#include "freertos/task.h"
#include "freertos/semphr.h"
#include "freertos/idf_additions.h"   /* xTaskCreateWithCaps */

#include "ptt.h"
#include "bridge.h"
#include "voice.h"
#include "netcom.h"
#include "monitor_rx.h"

static const char *TAG = "sdr";

#define SDR_PKT_SAMPLES     AUDIO_PKT_SAMPLES /* one 20 ms stream packet */
#define SDR_PKT_MS          AUDIO_PKT_MS
#define SDR_RX_RING_SAMPLES (AUDIO_SAMPLE_RATE_HZ * 3)
#define SDR_TX_RING_SAMPLES 16384
#define SDR_TX_STALL_MS     2000    /* silence after the first PCM block */
#define SDR_NO_PCM_GRACE_MS 3000    /* PTT keyed but no PCM yet (mic/ACK slow) */
#define SDR_WS_STALE_MS     6000
/* A release must not hold the carrier longer than this.  A custom tail can be
 * up to 5 s, so the old 1.2 s cap cut .198's 1.35 s clip mid-tone and left
 * tail_timeout; the cap is now a safety net, not the tone length. */
#define SDR_RELEASE_MAX_US  6000000
#define SDR_RELEASE_AUDIO_US 1100000 /* ingress ring, RF ring and final DAC drain */
/* A session with no live client at all (no WebSocket, no HTTP poll, no
 * control traffic) for this long is orphaned: its listener process is gone
 * and only it could release the engine.  Heartbeats and polls refresh
 * s_client_us, so an active listener is never mistaken for an orphan. */
#define SDR_NO_CLIENT_STALE_MS 30000

static volatile bool s_on;
static bool s_ptt_hold;
static bool s_releasing;
static bool s_tail_started;
static bool s_limit_release;
static bool s_ws_dead;
/* Latched for one browser transmission.  A mode/config change made while the
 * button is held must not move an already-running stream between RF and net. */
static bool s_net_tx;
static bool s_rf_tx;
static bool s_rf_tail_started;
static size_t s_tail_samples, s_net_tail_pos;
static int64_t s_net_tail_due_us;
static int64_t s_release_started_us;
static int64_t s_ptt_started_us, s_pcm_us, s_client_us, s_ws_last_us;
static uint32_t s_session, s_client, s_tx_id;
static uint32_t s_cancelled_tx;
static uint32_t s_tail_upload_sid;
static int64_t s_tail_drain_us;
static const char *s_end_reason = "idle";
static const char *s_release_cause;
/* Short-press diagnosis: remember how the last over ended. */
static bool s_pcm_ever;
static char s_last_reason[24] = "none";
static uint32_t s_last_tx_ms;
static uint32_t s_last_rel_ms;
static bool s_last_had_pcm;
static bool s_last_tail;
/* Counters for the short-press regression: total keyed releases, releases
 * that played the tail, and the two no-tail causes we care about. */
static uint32_t s_rel_total, s_rel_tail, s_rel_notail;
static uint32_t s_rel_pcm_timeout, s_rel_force;
static uint32_t s_rel_tail_timeout, s_rel_released_notail;
static uint32_t s_begin_busy, s_owner_mismatch;
/* PTT request counters: prove the rapid-press lockup is gone. */
static uint32_t s_off_stale, s_off_reject, s_on_reject;
static bool          s_inited;

static int16_t *s_rx_ring;
static int16_t *s_tx_ring;
static monitor_rx_t s_monitor;
/* s_key protects the writer, the EQ cursor, and the two destination cursors. */
static size_t s_tx_head, s_tx_ready, s_tx_rf_read, s_tx_net_read;
static portMUX_TYPE s_mux = portMUX_INITIALIZER_UNLOCKED;
/* The RX ring and its RF/network arbitration share s_mux. Local microphone
 * TX stays muted through its release tail; NETWORK-owned RF TX is audible. */

static httpd_handle_t s_server;
static volatile int   s_ws_fd = -1;

static TaskHandle_t s_tx_task;
static TaskHandle_t s_tone_task;
static StaticSemaphore_t s_control_storage, s_key_storage;
static SemaphoreHandle_t s_control, s_key;
static bool s_monitor_borrowed;

static volatile uint32_t s_rx_pkts;    /* whole stream packets delivered */
static volatile uint32_t s_rx_part;    /* < packet samples carried over */
static volatile uint64_t s_rx_smp;     /* exact samples delivered */
static volatile uint32_t s_tx_pkts;
static volatile uint32_t s_tx_dry;
static volatile uint32_t s_tx_samples;
static uint32_t s_tx_received_samples, s_tx_rejected_samples, s_tx_routed_samples;
static uint32_t s_tx_rf_submitted, s_tx_net_submitted, s_tx_rf_abandoned, s_tx_net_abandoned;
static const char *s_rf_end = "idle", *s_net_end = "idle";
static volatile uint32_t s_ws_frames;   /* audio frames from the page */
static volatile uint32_t s_ws_bytes;
static volatile uint32_t s_ws_send_err; /* frames the socket refused */
/* Browser TX level diagnostics: maxima for the current SDR session. */
static volatile uint32_t s_tx_raw_peak;
static volatile uint32_t s_tx_processed_peak;
static volatile uint32_t s_tx_processed_clip;

/* ------------------------------------------------------------------ rings */

void sdr_init(void)
{
    if (!s_control) {
        s_control = xSemaphoreCreateRecursiveMutexStatic(&s_control_storage);
        s_key = xSemaphoreCreateMutexStatic(&s_key_storage);
    }
    if (s_inited) {
        return;
    }
    s_rx_ring = heap_caps_malloc(SDR_RX_RING_SAMPLES * sizeof(int16_t),
                                 MALLOC_CAP_SPIRAM);
    s_tx_ring = heap_caps_malloc(SDR_TX_RING_SAMPLES * sizeof(int16_t),
                                 MALLOC_CAP_SPIRAM);
    if (!s_rx_ring || !s_tx_ring) {
        ESP_LOGE(TAG, "audio rings: out of PSRAM");
        heap_caps_free(s_rx_ring);
        heap_caps_free(s_tx_ring);
        s_rx_ring = s_tx_ring = NULL;
        return;
    }
    monitor_rx_init(&s_monitor, s_rx_ring, SDR_RX_RING_SAMPLES);
    monitor_rx_mode(&s_monitor, netcom_mode());
    s_session = esp_random();
    if (!s_session) { s_session = 1; }
    s_inited = true;
    ESP_LOGI(TAG, "rings: rx %u / tx %u samples in PSRAM",
             (unsigned)SDR_RX_RING_SAMPLES, (unsigned)SDR_TX_RING_SAMPLES);
}

static void tx_ring_write(size_t offset, const int16_t *pcm, size_t n)
{
    const size_t start = offset % SDR_TX_RING_SAMPLES;
    const size_t before_wrap = SDR_TX_RING_SAMPLES - start;
    const size_t first = n < before_wrap ? n : before_wrap;
    memcpy(s_tx_ring + start, pcm, first * sizeof(*pcm));
    memcpy(s_tx_ring, pcm + first, (n - first) * sizeof(*pcm));
}

static size_t tx_ring_read(size_t offset, size_t available, int16_t *pcm)
{
    const size_t n = available < SDR_PKT_SAMPLES ? available : SDR_PKT_SAMPLES;
    const size_t start = offset % SDR_TX_RING_SAMPLES;
    const size_t before_wrap = SDR_TX_RING_SAMPLES - start;
    const size_t first = n < before_wrap ? n : before_wrap;
    memcpy(pcm, s_tx_ring + start, first * sizeof(*pcm));
    memcpy(pcm + first, s_tx_ring, (n - first) * sizeof(*pcm));
    return n;
}

/* ------------------------------------------------------------- rx (board) */

void sdr_rx_push(const int16_t *pcm, size_t n, bool enabled)
{
    if (!s_on) { return; }
    const int64_t now = esp_timer_get_time();
    portENTER_CRITICAL(&s_mux);
    const uint32_t before = s_monitor.rf_samples;
    if (s_on) { monitor_rx_rf(&s_monitor, pcm, n, enabled, now); }
    const bool delivered = s_monitor.rf_samples != before;
    portEXIT_CRITICAL(&s_mux);
    if (delivered) {
        rx_guard_note_delivery(RX_GUARD_OUT_SDR);
        audio_spectrum_tap(SPECTRUM_RF_MONITOR, pcm, n);
    }
}
void sdr_rx_network_push(uint8_t mode, const int16_t *pcm, size_t n)
{
    if (!s_on) { return; }
    const int64_t now = esp_timer_get_time();
    portENTER_CRITICAL(&s_mux);
    const uint32_t before = s_monitor.network_samples;
    if (s_on) { monitor_rx_network(&s_monitor, mode, pcm, n, now); }
    const bool delivered = s_monitor.network_samples != before;
    portEXIT_CRITICAL(&s_mux);
    if (delivered) {
        audio_spectrum_tap(mode == NETCOM_MODE_NETP2P ? SPECTRUM_P2P_MONITOR : SPECTRUM_MQTT_MONITOR, pcm, n);
    }
}
void sdr_rx_network_mode(uint8_t mode)
{
    portENTER_CRITICAL(&s_mux);
    monitor_rx_mode(&s_monitor, mode);
    portEXIT_CRITICAL(&s_mux);
}

size_t sdr_rx_take(int16_t *out, size_t n)
{
    portENTER_CRITICAL(&s_mux);
    const size_t used = monitor_rx_take(&s_monitor, out, n);
    portEXIT_CRITICAL(&s_mux);
    return used;
}

void sdr_note_rx_sent(size_t samples)
{
    s_rx_smp += (uint64_t)samples;
    s_rx_part += (uint32_t)samples;
    s_rx_pkts += s_rx_part / SDR_PKT_SAMPLES;
    s_rx_part %= SDR_PKT_SAMPLES;
}

void sdr_note_ws_frame(size_t bytes)
{
    ++s_ws_frames;
    s_ws_bytes += (uint32_t)bytes;
}

void sdr_note_ws_send_err(void)
{
    ++s_ws_send_err;
}

/* -------------------------------------------------------------- tx (board) */

/* All session/key/TX-ring writes are serialized by s_key. It is never
 * acquired by MONITOR, and is not held while waiting for worker exit. */
static bool session_locked(uint32_t sid)
{
    return s_on && sid != 0 && sid == s_session;
}

static size_t tx_level_locked(void)
{
    size_t pending = s_tx_head - s_tx_ready;
    const size_t rf = s_tx_head - s_tx_rf_read, net = s_tx_head - s_tx_net_read;
    if (s_rf_tx && rf > pending) { pending = rf; }
    if (s_net_tx && net > pending) { pending = net; }
    return pending;
}

static void stop_net_locked(const char *reason)
{
    if (!s_net_tx) { return; }
    s_net_tx = false;
    s_net_end = reason;
    s_tx_net_abandoned = (uint32_t)(s_tx_head - s_tx_net_read);
    netcom_tx_end();
}

static void stop_rf_locked(const char *reason)
{
    if (!s_rf_tx) { return; }
    s_rf_tx = false;
    s_rf_end = reason;
    s_tx_rf_abandoned = (uint32_t)(s_tx_head - s_tx_rf_read);
    voice_sdr_rf_end(s_tx_id);
}

/* Forced release used by safety paths (owner loss, disconnect, watchdog and
 * disabling SDR).  A normal browser OFF takes the asynchronous tail path
 * below so the radio remains keyed until the tone is transmitted. */
static void release_locked(const char *reason)
{
    /* Keep the last over's shape for the short-press diagnosis: a release
     * with had_pcm=false and tail=false is the "carrier but no tone" case. */
    const int64_t now_us = esp_timer_get_time();
    const bool was_tx = s_ptt_started_us != 0;
    if (was_tx) {
        s_last_tx_ms = (uint32_t)((now_us - s_ptt_started_us) / 1000);
        s_last_rel_ms = (uint32_t)(now_us / 1000);
        s_last_had_pcm = s_pcm_ever;
        s_last_tail = s_tail_started;
        strlcpy(s_last_reason, reason ? reason : "?", sizeof(s_last_reason));
        ++s_rel_total;
        if (s_tail_started) { ++s_rel_tail; } else { ++s_rel_notail; }
        if (reason && !strcmp(reason, "pcm_timeout")) { ++s_rel_pcm_timeout; }
        if (reason && !strcmp(reason, "force_close")) { ++s_rel_force; }
        if (reason && !strcmp(reason, "tail_timeout")) { ++s_rel_tail_timeout; }
        if (reason && !strcmp(reason, "released") && !s_tail_started) {
            ++s_rel_released_notail;
        }
    }
    s_ptt_started_us = 0;
    /* Flush the network accumulator before dropping the SDR owner.  This is
     * also used by safety/disconnect paths, so a peer can never retain the
     * browser PTT until its timeout. */
    stop_rf_locked(reason);
    stop_net_locked(reason);
    /* Release the PTT owner even if s_tx_id was left ahead of it by a
     * rejected ON: ptt_release() matches the token exactly. */
    uint32_t end_token = s_tx_id;
    if (!ptt_owned(PTT_OWNER_SDR, end_token)) {
        const uint32_t owner_token = ptt_owner_token();
        if (ptt_owner() == PTT_OWNER_SDR && owner_token != 0) {
            end_token = owner_token;
            ++s_owner_mismatch;
        }
    }
    voice_sdr_end(end_token);
    s_ptt_hold = false;
    s_releasing = false;
    s_tail_started = false;
    s_limit_release = false;
    s_tail_drain_us = 0;
    s_end_reason = reason;
    s_release_cause = NULL;
    s_tx_ready = s_tx_rf_read = s_tx_net_read = s_tx_head;
    portENTER_CRITICAL(&s_mux);
    monitor_rx_local_tx(&s_monitor, false);
    portEXIT_CRITICAL(&s_mux);
}

static void request_release_locked(const char *reason)
{
    if (!s_ptt_hold || s_releasing) {
        return;
    }
    /* Drain the last microphone samples before sending the board's tail. */
    ptt_begin_release(PTT_OWNER_SDR, s_tx_id);
    s_ptt_hold = false;
    s_releasing = true;
    s_tail_started = false;
    s_rf_tail_started = false;
    s_limit_release = !strcmp(reason, "hold_limit");
    s_tail_drain_us = 0;
    s_tail_samples = voice_sdr_tail_samples();
    s_net_tail_pos = 0;
    s_net_tail_due_us = 0;
    s_release_started_us = esp_timer_get_time();
    s_release_cause = s_end_reason = reason;
}

static void finish_release_locked(const char *reason)
{
    if (!strcmp(reason, "released") && s_release_cause && strcmp(s_release_cause, "tail_pending")) {
        reason = s_release_cause;
    }
    release_locked(reason);
}

bool sdr_session_valid(uint32_t sid)
{
    if (!s_key) { return false; }
    xSemaphoreTake(s_key, portMAX_DELAY);
    const bool ok = session_locked(sid);
    if (ok) { s_client_us = esp_timer_get_time(); }
    xSemaphoreGive(s_key);
    return ok;
}

bool sdr_tx_ack(uint32_t sid, uint32_t tx, sdr_tx_ack_t *ack)
{
    if (!s_key || !tx || !ack) { return false; }
    xSemaphoreTake(s_key, portMAX_DELAY);
    const bool ok = session_locked(sid) && tx == s_tx_id;
    if (ok) {
        const int64_t left = s_ptt_hold ?
            ptt_speech_deadline_us(PTT_OWNER_SDR, s_tx_id) - esp_timer_get_time() : 0;
        *ack = (sdr_tx_ack_t){
            .samples = s_tx_received_samples,
            .keyed = s_ptt_hold,
            .remaining_ms = s_ptt_hold && left > 0 ? (int32_t)((left + 999) / 1000) : 0,
            .reason = s_end_reason,
        };
    }
    xSemaphoreGive(s_key);
    return ok;
}

bool sdr_local_tx_active(void)
{
    return s_ptt_hold || s_releasing;
}

bool sdr_tx_received(uint32_t sid, uint32_t tx, uint32_t *samples)
{
    sdr_tx_ack_t ack;
    if (!samples || !sdr_tx_ack(sid, tx, &ack)) { return false; }
    *samples = ack.samples;
    return true;
}

void sdr_tail_upload_pause(bool active)
{
    if (!s_key) { return; }
    xSemaphoreTake(s_key, portMAX_DELAY);
    if (active) {
        s_tail_upload_sid = s_on && !s_ptt_hold && !s_releasing ? s_session : 0;
    } else {
        if (s_tail_upload_sid && session_locked(s_tail_upload_sid)) {
            s_ws_last_us = s_client_us = esp_timer_get_time();
        }
        s_tail_upload_sid = 0;
    }
    xSemaphoreGive(s_key);
}

static bool start_tx_locked(uint32_t tx)
{
    if (s_ptt_hold || s_releasing || !voice_sdr_begin(tx)) {
        ++s_begin_busy;
        s_end_reason = s_releasing ? "tail_pending" : "busy";
        return false;
    }
    const bool network = netcom_mode() != NETCOM_MODE_LOCAL;
    const bool rf = !network || netcom_rf_tx();
    const bool route_ok = (!network || netcom_tx_ready()) &&
                          (!rf || ptt_source_key(PTT_OWNER_SDR, tx, true));
    if (!route_ok || !ptt_session_start(PTT_OWNER_SDR, tx)) {
        voice_sdr_end(tx);
        s_end_reason = network ? "network_not_ready" : "radio_not_ready";
        return false;
    }
    if (network) { bridge_rx_inhibit(); }
    s_net_tx = network;
    s_rf_tx = rf;
    s_net_end = network ? "active" : "idle";
    s_rf_end = rf ? "active" : "idle";
    s_tx_ready = s_tx_rf_read = s_tx_net_read = s_tx_head;
    portENTER_CRITICAL(&s_mux);
    monitor_rx_local_tx(&s_monitor, true);
    portEXIT_CRITICAL(&s_mux);
    s_tx_id = tx;
    s_ptt_hold = true;
    s_ptt_started_us = s_pcm_us = esp_timer_get_time();
    s_pcm_ever = false;
    s_tx_received_samples = s_tx_rejected_samples = s_tx_routed_samples = 0;
    s_tx_rf_submitted = s_tx_net_submitted = s_tx_rf_abandoned = s_tx_net_abandoned = 0;
    s_end_reason = "transmitting";
    return true;
}

bool sdr_ptt_request(uint32_t sid, uint32_t tx, bool on)
{
    if (!s_key || !tx) { return false; }
    xSemaphoreTake(s_key, portMAX_DELAY);
    if (!session_locked(sid)) {
        xSemaphoreGive(s_key);
        return false;
    }
    s_client_us = esp_timer_get_time();
    bool ok = true;
    if (!on) {
        if (tx == s_tx_id) {
            request_release_locked("tail_pending");
        } else if (tx > s_tx_id) {
            /* OFF may arrive before a pending ON. Remember the cancellation
             * separately from the accepted transmission and its tail. */
            if (tx > s_cancelled_tx) { s_cancelled_tx = tx; }
            if (s_ptt_hold || s_releasing) { ++s_off_stale; }
        } else {
            ++s_off_reject;
            ok = false;
        }
    } else if (tx != s_tx_id || !s_ptt_hold) {
        if (tx <= s_tx_id || tx <= s_cancelled_tx) {
            ++s_on_reject;
            ok = false;
        } else {
            ok = start_tx_locked(tx);
        }
    }
    xSemaphoreGive(s_key);
    return ok;
}

bool sdr_tx_push_bytes_at(uint32_t sid, uint32_t tx, const uint8_t *bytes, size_t len, uint32_t offset)
{
    if (!s_key || !bytes || len < 2 || (len & 1)) { return false; }
    xSemaphoreTake(s_key, portMAX_DELAY);
    if (session_locked(sid) && tx == s_tx_id) {
        if (s_ptt_hold && ptt_speech_expired(PTT_OWNER_SDR, tx)) {
            request_release_locked("hold_limit");
        }
        /* TCP/WS audio may already be in flight when the board times out.
         * Discard the matching old samples without terminating the listener. */
        if (!s_ptt_hold && (s_limit_release || !strcmp(s_end_reason, "hold_limit"))) {
            s_client_us = esp_timer_get_time();
            xSemaphoreGive(s_key);
            return true;
        }
    }
    if (!session_locked(sid) || !s_ptt_hold || tx != s_tx_id ||
        !ptt_owned(PTT_OWNER_SDR, tx)) {
        xSemaphoreGive(s_key); return false;
    }
    if (offset != SDR_TX_APPEND) {
        if (offset > s_tx_received_samples) { xSemaphoreGive(s_key); return false; }
        /* The prior HTTP request may have queued only a prefix of its body. */
        const size_t duplicate = s_tx_received_samples - offset;
        if (duplicate >= len / 2) { xSemaphoreGive(s_key); return true; }
        bytes += duplicate * 2;
        len -= duplicate * 2;
    }
    const size_t input = len / 2;
    if (input > SDR_TX_RING_SAMPLES - tx_level_locked() && s_rf_tx && s_net_tx) {
        const size_t rf = s_tx_head - s_tx_rf_read, net = s_tx_head - s_tx_net_read;
        /* Keep the branch that can still take the complete new input. If
         * neither can keep up, the ordinary overflow release protects both. */
        if (rf > net && input <= SDR_TX_RING_SAMPLES - net) { stop_rf_locked("backlog"); }
        if (net > rf && input <= SDR_TX_RING_SAMPLES - rf) { stop_net_locked("backlog"); }
    }
    if (input > SDR_TX_RING_SAMPLES - tx_level_locked()) {
        s_tx_rejected_samples += (uint32_t)input;
        request_release_locked("pcm_overflow");
        xSemaphoreGive(s_key);
        return false;
    }
    /* Digital silence counts as arriving PCM. No signal-level gate. */
    s_pcm_us = s_client_us = esp_timer_get_time();
    s_pcm_ever = true;
    int16_t tmp[512];
    for (size_t done = 0; done < len;) {
        size_t n = (len - done) / 2;
        if (n > 512) { n = 512; }
        for (size_t i = 0; i < n; ++i) {
            const uint8_t *p = bytes + done + 2 * i;
            tmp[i] = (int16_t)(uint16_t)(p[0] | (uint16_t)p[1] << 8);
        }
        tx_ring_write(s_tx_head, tmp, n);
        s_tx_head += n;
        done += 2 * n;
    }
    s_tx_received_samples += (uint32_t)input;
    xSemaphoreGive(s_key);
    return true;
}

bool sdr_tx_push_bytes(uint32_t sid, uint32_t tx, const uint8_t *bytes, size_t len)
{
    return sdr_tx_push_bytes_at(sid, tx, bytes, len, SDR_TX_APPEND);
}

static int sdr_pcm_peak(const int16_t *pcm, size_t n)
{
    int peak = 0;
    if (!pcm) {
        return 0;
    }
    for (size_t i = 0; i < n; ++i) {
        const int v = pcm[i] < 0 ? -(int)pcm[i] : (int)pcm[i];
        if (v > peak) {
            peak = v;
        }
    }
    return peak;
}

/* One browser block fans out to the active destinations only after it has
 * received the same fixed MIC EQ as ordinary TALK, but through the network TX
 * gain (ntxgain) rather than the handset's txgain.  The local RF consumer is
 * explicitly told that this buffer is already processed, so the monitor does not
 * apply the MIC EQ or network->RF bgtx a second time. */
static void sdr_process_tx_pcm(int16_t *pcm, size_t n)
{
    const int raw_peak = sdr_pcm_peak(pcm, n);
    const int processed_peak = voice_apply_net_tx_processing(pcm, n);
    if ((uint32_t)raw_peak > s_tx_raw_peak) {
        s_tx_raw_peak = (uint32_t)raw_peak;
    }
    if ((uint32_t)processed_peak > s_tx_processed_peak) {
        s_tx_processed_peak = (uint32_t)processed_peak;
    }
    for (size_t i = 0; i < n; ++i) {
        if (pcm[i] == INT16_MAX || pcm[i] == INT16_MIN) {
            ++s_tx_processed_clip;
        }
    }
}

static void sdr_tx_drain_locked(int16_t *pcm)
{
    /* Drain up to one 120 ms HTTP batch (6 x 20 ms) per 5 ms tick so multi-frame
     * bursts reach the Opus/RF queues promptly instead of stretching over 30 ms. */
    for (int burst = 0; burst < 6; ++burst) {
        bool progressed = false;
        if (s_tx_head != s_tx_ready) {
            const size_t n = tx_ring_read(s_tx_ready, s_tx_head - s_tx_ready, pcm);
            sdr_process_tx_pcm(pcm, n);
            tx_ring_write(s_tx_ready, pcm, n);
            s_tx_ready += n;
            ++s_tx_pkts;
            s_tx_samples += (uint32_t)n;
            s_tx_routed_samples += (uint32_t)n;
            progressed = true;
        } else if (burst == 0 && s_ptt_hold && !tx_level_locked()) { ++s_tx_dry; }
        if (s_rf_tx && s_tx_ready != s_tx_rf_read && voice_bridge_level() <= 7000) {
            const size_t n = tx_ring_read(s_tx_rf_read, s_tx_ready - s_tx_rf_read, pcm);
            voice_sdr_inject_processed(s_tx_id, pcm, n);
            s_tx_rf_read += n;
            s_tx_rf_submitted += (uint32_t)n;
            progressed = true;
        }
        if (s_net_tx && s_tx_ready != s_tx_net_read) {
            const int64_t deadline = ptt_release_deadline_us(PTT_OWNER_SDR, s_tx_id);
            const size_t pending = s_tx_ready - s_tx_net_read;
            const size_t take = pending < SDR_PKT_SAMPLES ? pending : SDR_PKT_SAMPLES;
            if (netcom_tx_room(take, false, deadline)) {
                const size_t n = tx_ring_read(s_tx_net_read, pending, pcm);
                if (netcom_tx_sample_until(pcm, n, false, deadline)) {
                    audio_spectrum_tap(netcom_mode() == NETCOM_MODE_NETP2P ?
                        SPECTRUM_REMOTE_P2P : SPECTRUM_REMOTE_MQTT, pcm, n);
                    s_tx_net_read += n;
                    s_tx_net_submitted += (uint32_t)n;
                    progressed = true;
                }
            }
        }
        if (!progressed) { break; }
    }
}

static void mark_tail_locked(void)
{
    s_tail_started = true;
    if (!strcmp(s_release_cause, "tail_pending")) { s_end_reason = "tail"; }
}

static void finish_rf_locked(int64_t now)
{
    if (s_tx_rf_read != s_tx_head) { return; }
    if (s_tail_drain_us) {
        if (now >= s_tail_drain_us) { stop_rf_locked("released"); }
    } else if (s_rf_tail_started) {
        if (voice_sdr_tail_done() == s_tx_id) { s_tail_drain_us = now + AUDIO_I2S_BUFFER_MS * 1000; }
    } else if (!voice_sdr_drain_pcm(s_tx_id)) {
        if (voice_sdr_tail_start(s_tx_id)) {
            s_rf_tail_started = true;
            mark_tail_locked();
        } else if (s_tx_rf_submitted) { s_tail_drain_us = now + AUDIO_I2S_BUFFER_MS * 1000; }
        else { stop_rf_locked("released"); }
    }
}

static void finish_net_locked(int64_t now, int16_t *pcm)
{
    if (s_tx_net_read != s_tx_head || now < s_net_tail_due_us) { return; }
    if (s_net_tail_pos == s_tail_samples) { stop_net_locked("released"); return; }
    const size_t left = s_tail_samples - s_net_tail_pos;
    const size_t take = left < SDR_PKT_SAMPLES ? left : SDR_PKT_SAMPLES;
    const int64_t deadline = ptt_release_deadline_us(PTT_OWNER_SDR, s_tx_id);
    if (!netcom_tx_room(take, true, deadline)) { return; }
    const size_t n = voice_sdr_tail_read(s_net_tail_pos, pcm, take);
    if (!n) { stop_net_locked("tail_unavailable"); return; }
    if (netcom_tx_sample_until(pcm, n, true, deadline)) {
        audio_spectrum_tap(netcom_mode() == NETCOM_MODE_NETP2P ?
            SPECTRUM_REMOTE_P2P : SPECTRUM_REMOTE_MQTT, pcm, n);
        s_net_tail_pos += n;
        s_net_tail_due_us = now + (int64_t)n * 1000000 / AUDIO_SAMPLE_RATE_HZ;
        mark_tail_locked();
    }
}

static void sdr_tx_step(void)
{
    int16_t pcm[SDR_PKT_SAMPLES];
    xSemaphoreTake(s_key, portMAX_DELAY);
    const int64_t now = esp_timer_get_time();
    if (s_ptt_hold) {
        const char *reason = NULL;
        if (!ptt_owned(PTT_OWNER_SDR, s_tx_id)) { reason = "owner_lost"; }
        else if (ptt_speech_expired(PTT_OWNER_SDR, s_tx_id)) { reason = "hold_limit"; }
        else if (!s_pcm_ever) {
            /* The mic may take a moment to open (and the client waits for the
             * ON ACK before it starts capture).  Do not unkey a tap just
             * because no PCM arrived yet. */
            if (now - s_ptt_started_us >= (int64_t)SDR_NO_PCM_GRACE_MS * 1000) {
                reason = "pcm_timeout";
            }
        } else if (now - s_pcm_us >= (int64_t)SDR_TX_STALL_MS * 1000) {
            reason = "pcm_timeout";
        }
        if (reason) {
            /* A normal end of speech (mic silent / user stopped) must still
             * get the courtesy tone.  Only safety reasons unkey immediately. */
            if (!strcmp(reason, "pcm_timeout") || !strcmp(reason, "hold_limit")) {
                request_release_locked(reason);
            } else {
                release_locked(reason);
            }
        } else if (!ptt_owned(PTT_OWNER_SDR, s_tx_id) ||
                 (s_rf_tx && !ptt_source_key(PTT_OWNER_SDR, s_tx_id, true))) {
            release_locked(s_rf_tx ? "radio_not_ready" : "owner_lost");
        }
        else { sdr_tx_drain_locked(pcm); }
    } else if (s_releasing) {
        const int64_t release_cap_us = SDR_RELEASE_AUDIO_US +
            (int64_t)s_tail_samples * 1000000 / AUDIO_SAMPLE_RATE_HZ;
        const int64_t cap = !s_limit_release && release_cap_us < SDR_RELEASE_MAX_US
            ? release_cap_us : SDR_RELEASE_MAX_US;
        if (!ptt_owned(PTT_OWNER_SDR, s_tx_id)) {
            finish_release_locked("owner_lost");
        } else if (now - s_release_started_us >= cap) {
            finish_release_locked("tail_timeout");
        } else if (!ptt_owned(PTT_OWNER_SDR, s_tx_id) ||
                   (s_rf_tx && !ptt_source_key(PTT_OWNER_SDR, s_tx_id, true))) {
            finish_release_locked(s_rf_tx ? "radio_not_ready" : "owner_lost");
        } else {
            sdr_tx_drain_locked(pcm);
            if (s_rf_tx) { finish_rf_locked(now); }
            if (s_net_tx) { finish_net_locked(now, pcm); }
            if (!s_rf_tx && !s_net_tx) { finish_release_locked("released"); }
        }
    }
    const bool upload_pause = s_tail_upload_sid && s_tail_upload_sid == s_session &&
                              !s_ptt_hold && !s_releasing;
    if (!upload_pause && s_ws_fd >= 0 && now - s_ws_last_us >= (int64_t)SDR_WS_STALE_MS * 1000) {
        s_ws_fd = -1;
        if (s_ptt_hold || s_releasing) { release_locked("ws_timeout"); }
    }
    /* An orphaned session: no live WebSocket, and no client of any kind
     * (WebSocket heartbeat, HTTP poll, PTT, or control traffic) has touched
     * it for one no-client window.  The listener process is gone and only it
     * could release the engine, so shut the engine down -- otherwise tail
     * uploads and OTA stay blocked by a listener that no longer exists.
     * The off path takes s_key, so sdr_tx_task runs it after this step
     * returns. */
    if (!upload_pause && !s_ptt_hold && !s_releasing && s_ws_fd < 0 &&
        now - s_client_us >= (int64_t)SDR_NO_CLIENT_STALE_MS * 1000) {
        release_locked("ws_dead");
        s_ws_dead = true;
    }
    xSemaphoreGive(s_key);
}

static void sdr_tx_task(void *arg)
{
    (void)arg;
    while (s_on) {
        sdr_tx_step();
        if (s_ws_dead) {
            s_ws_dead = false;
            /* Outside s_key: the off path re-takes it, releases the monitor
             * borrow, and flips s_on. */
            sdr_set_enabled(false);
        }
        vTaskDelay(pdMS_TO_TICKS(5));
    }
    s_tx_task = NULL;
    vTaskDeleteWithCaps(NULL);
}

/* ------------------------------------------------------- test tone (local) */
/* An explicit operator-only diagnostic uses the same ownership/session rules. */
static void sdr_tone_task(void *arg)
{
    const int freq = (int)(intptr_t)arg;
    const uint32_t sid = s_session;
    const uint32_t tx = (s_tx_id > s_cancelled_tx ? s_tx_id : s_cancelled_tx) + 1;
    if (sdr_ptt_request(sid, tx, true)) {
        int16_t pcm[SDR_PKT_SAMPLES];
        double phase = 0, step = 2.0 * 3.14159265358979 * freq / AUDIO_SAMPLE_RATE_HZ;
        const int64_t start = esp_timer_get_time();
        for (int packet = 0; packet < 3000 / AUDIO_PKT_MS && s_on; ++packet) {
            for (int i = 0; i < SDR_PKT_SAMPLES; ++i) {
                pcm[i] = (int16_t)(sin(phase) * 6000);
                phase += step;
                if (phase > 2 * 3.14159265358979) { phase -= 2 * 3.14159265358979; }
            }
            if (!sdr_tx_push_bytes(sid, tx, (const uint8_t *)pcm, sizeof(pcm))) { break; }
            const int64_t due = start + (int64_t)(packet + 1) * AUDIO_PKT_MS * 1000;
            const int64_t now = esp_timer_get_time();
            if (due > now) { vTaskDelay(pdMS_TO_TICKS((due - now) / 1000)); }
        }
        vTaskDelay(pdMS_TO_TICKS(300));
        (void)sdr_ptt_request(sid, tx, false);
    }
    s_tone_task = NULL;
    vTaskDeleteWithCaps(NULL);
}

void sdr_play_test_tone(int freq_hz)
{
    if (!s_control) { return; }
    xSemaphoreTakeRecursive(s_control, portMAX_DELAY);
    xSemaphoreTake(s_key, portMAX_DELAY);
    if (s_on && !s_tone_task && !s_ptt_hold) {
        (void)xTaskCreateWithCaps(sdr_tone_task, "sdr_tone", 4096,
                                  (void *)(intptr_t)freq_hz, 5, &s_tone_task, MALLOC_CAP_SPIRAM);
    }
    xSemaphoreGive(s_key);
    xSemaphoreGiveRecursive(s_control);
}

/* --------------------------------------------------------------- websocket */
bool sdr_ws_owner(httpd_handle_t server, int fd, uint32_t sid)
{
    if (!s_key) { return false; }
    xSemaphoreTake(s_key, portMAX_DELAY);
    const bool ok = session_locked(sid) && s_server == server && s_ws_fd == fd;
    if (ok) { s_ws_last_us = s_client_us = esp_timer_get_time(); }
    xSemaphoreGive(s_key);
    return ok;
}

bool sdr_ws_client_attached(void)
{
    if (!s_key) { return false; }
    xSemaphoreTake(s_key, portMAX_DELAY);
    const bool ok = s_ws_fd >= 0 &&
        esp_timer_get_time() - s_ws_last_us < (int64_t)SDR_WS_STALE_MS * 1000;
    xSemaphoreGive(s_key);
    return ok;
}

bool sdr_ws_attach(httpd_handle_t server, int fd, uint32_t sid)
{
    if (!s_key) { return false; }
    xSemaphoreTake(s_key, portMAX_DELAY);
    const int64_t now = esp_timer_get_time();
    bool ok = session_locked(sid);
    if (ok && s_ws_fd >= 0 && (s_server != server || s_ws_fd != fd)) {
        ok = now - s_ws_last_us >= (int64_t)SDR_WS_STALE_MS * 1000;
        if (ok && s_ptt_hold) { release_locked("ws_replaced"); }
    }
    if (ok) {
        s_server = server; s_ws_fd = fd; s_ws_last_us = s_client_us = now;
        s_ws_dead = false;
        portENTER_CRITICAL(&s_mux);
        monitor_rx_clear(&s_monitor);
        portEXIT_CRITICAL(&s_mux);
    }
    xSemaphoreGive(s_key);
    return ok;
}

void sdr_ws_detach(httpd_handle_t server, int fd, uint32_t sid)
{
    if (!s_key) { return; }
    xSemaphoreTake(s_key, portMAX_DELAY);
    if (session_locked(sid) && s_server == server && s_ws_fd == fd) {
        s_ws_fd = -1;
        if (s_ptt_hold || s_releasing) { release_locked("disconnected"); }
    }
    xSemaphoreGive(s_key);
}

/* ------------------------------------------------------------------ enable */
esp_err_t sdr_set_enabled(bool on)
{
    if (on && ptt_maintenance_blocked()) { return ESP_ERR_INVALID_STATE; }
    if (!s_inited) { sdr_init(); }
    if (!s_rx_ring || !s_tx_ring) { return ESP_ERR_NO_MEM; }
    xSemaphoreTakeRecursive(s_control, portMAX_DELAY);
    if (on && s_on) { xSemaphoreGiveRecursive(s_control); return ESP_OK; }
    if (on) {
        if (s_tx_task || s_tone_task || voice_mode() == VOICE_TALK) {
            xSemaphoreGiveRecursive(s_control); return ESP_ERR_INVALID_STATE;
        }
        voice_monitor_borrow("sdr");
        if (voice_mode() != VOICE_MONITOR) {
            voice_monitor_release("sdr");
            xSemaphoreGiveRecursive(s_control); return ESP_ERR_INVALID_STATE;
        }
        s_monitor_borrowed = true;
        xSemaphoreTake(s_key, portMAX_DELAY);
        portENTER_CRITICAL(&s_mux);
        s_tx_head = s_tx_ready = s_tx_rf_read = s_tx_net_read = 0;
        monitor_rx_clear(&s_monitor);
        monitor_rx_local_tx(&s_monitor, false);
        portEXIT_CRITICAL(&s_mux);
        s_tx_raw_peak = 0;
        s_tx_processed_peak = 0;
        s_tx_processed_clip = 0;
        ++s_session; if (!s_session) { ++s_session; }
        s_client = s_tx_id = 0;
        s_tx_received_samples = s_tx_rejected_samples = s_tx_routed_samples = 0;
        s_tx_rf_submitted = s_tx_net_submitted = s_tx_rf_abandoned = s_tx_net_abandoned = 0;
        s_rf_end = s_net_end = "idle";
        s_cancelled_tx = 0;
        s_tail_upload_sid = 0;
        s_tail_drain_us = 0;
        s_ptt_hold = false;
        s_releasing = false;
        s_tail_started = false;
        s_limit_release = false;
        s_net_tx = false;
        s_rf_tx = false;
        s_end_reason = "idle";
        s_ws_fd = -1; s_ws_dead = false; s_on = true;
        /* A new session must not inherit the previous session's WebSocket
         * timestamp, or the stale check would act before any client can
         * attach. */
        s_ws_last_us = s_client_us = esp_timer_get_time();
        xSemaphoreGive(s_key);
        if (xTaskCreateWithCaps(sdr_tx_task, "sdr_tx", 4096, NULL, 6, &s_tx_task,
                                MALLOC_CAP_SPIRAM) != pdPASS) {
            s_on = false; voice_monitor_release("sdr"); s_monitor_borrowed = false;
            xSemaphoreGiveRecursive(s_control); return ESP_ERR_NO_MEM;
        }
    } else {
        xSemaphoreTake(s_key, portMAX_DELAY);
        release_locked("disabled");
        portENTER_CRITICAL(&s_mux);
        s_on = false; monitor_rx_clear(&s_monitor);
        portEXIT_CRITICAL(&s_mux);
        s_ws_fd = -1;
        xSemaphoreGive(s_key);
        /* The tx task can run this off path itself when an orphaned session
         * self-shuts (s_ws_dead); it must not wait on its own handle -- the
         * loop clears it after the return. */
        const TaskHandle_t self = xTaskGetCurrentTaskHandle();
        for (int w = 0; w < 200 &&
             ((s_tx_task && s_tx_task != self) || s_tone_task); ++w) {
            vTaskDelay(pdMS_TO_TICKS(10));
        }
        if ((s_tx_task && s_tx_task != self) || s_tone_task) {
            xSemaphoreGiveRecursive(s_control); return ESP_ERR_TIMEOUT;
        }
        if (s_monitor_borrowed) { voice_monitor_release("sdr"); s_monitor_borrowed = false; }
    }
    ESP_LOGI(TAG, "SDR %s sid=%lu", on ? "on" : "off", (unsigned long)s_session);
    xSemaphoreGiveRecursive(s_control);
    return ESP_OK;
}

bool sdr_client_open(uint32_t client)
{
    if (!client) { return false; }
    sdr_init();
    xSemaphoreTakeRecursive(s_control, portMAX_DELAY);
    xSemaphoreTake(s_key, portMAX_DELAY);
    const bool occupied = s_on && s_client != client &&
        esp_timer_get_time() - s_client_us < (int64_t)SDR_WS_STALE_MS * 1000;
    const bool replace = s_on && s_client != client;
    xSemaphoreGive(s_key);
    bool ok = !occupied;
    if (ok && replace) { ok = sdr_set_enabled(false) == ESP_OK; }
    if (ok) { ok = sdr_set_enabled(true) == ESP_OK; }
    if (ok) {
        xSemaphoreTake(s_key, portMAX_DELAY);
        s_client = client; s_client_us = esp_timer_get_time();
        xSemaphoreGive(s_key);
    }
    xSemaphoreGiveRecursive(s_control);
    return ok;
}

bool sdr_client_close(uint32_t sid, bool force)
{
    if (!s_control) { return false; }
    xSemaphoreTakeRecursive(s_control, portMAX_DELAY);
    bool mine = sdr_session_valid(sid);
    if (!mine) {
        /* A late close can carry a stale session id: the board already
         * replaced the session for a newer client, or a reboot rolled the
         * counter.  Then accept the goodbye only when nobody else uses the
         * engine -- a PTT hold or an attached socket means the current
         * listener owns it, and a stranger's goodbye must not drop a live
         * session. */
        xSemaphoreTake(s_key, portMAX_DELAY);
        mine = s_on && !s_ptt_hold && !s_releasing && s_ws_fd < 0;
        xSemaphoreGive(s_key);
    }
    bool ok = false;
    if (mine) {
        bool transmitting = false;
        xSemaphoreTake(s_key, portMAX_DELAY);
        transmitting = s_ptt_hold;
        if (s_ptt_hold && force) {
            /* An explicit force close may abort a live transmission: the
             * client asked to stop, and upload/OTA must not wait for the
             * 30 s hold limit. */
            release_locked("force_close");
            transmitting = false;
        } else if (s_releasing) {
            /* Tail playback is not a reason to refuse a close.  Cancel it and
             * drop the carrier now, then power the engine down. */
            finish_release_locked("closed");
        }
        xSemaphoreGive(s_key);
        if (!transmitting) { ok = sdr_set_enabled(false) == ESP_OK; }
    }
    xSemaphoreGiveRecursive(s_control);
    return ok;
}

bool sdr_enabled(void) { return s_on; }

uint32_t sdr_current_session(void)
{
    if (!s_key) { return 0; }
    xSemaphoreTake(s_key, portMAX_DELAY);
    const uint32_t sid = s_on ? s_session : 0;
    xSemaphoreGive(s_key);
    return sid;
}

void sdr_tx_audio_stats(sdr_tx_audio_stats_t *out)
{
    *out = (sdr_tx_audio_stats_t){0};
    if (!s_key) { return; }
    xSemaphoreTake(s_key, portMAX_DELAY);
    *out = (sdr_tx_audio_stats_t){
        .token = s_tx_id, .received_samples = s_tx_received_samples,
        .rejected_samples = s_tx_rejected_samples, .routed_samples = s_tx_routed_samples,
        .pending_samples = (uint32_t)(s_tx_head - s_tx_ready),
        .rf_submitted = s_tx_rf_submitted, .network_submitted = s_tx_net_submitted,
        .rf_abandoned = s_tx_rf_abandoned, .network_abandoned = s_tx_net_abandoned,
        .rf_end = s_rf_end, .network_end = s_net_end,
    };
    xSemaphoreGive(s_key);
}

/* ACK/state replies are sent only by the requesting HTTPD task. The browser
 * also pulls this every 500 ms, including while sending microphone PCM. */
void sdr_state_json(char *buf, size_t n, bool accepted, uint32_t request)
{
    xSemaphoreTake(s_key, portMAX_DELAY);
    const int64_t left = ptt_speech_deadline_us(PTT_OWNER_SDR, s_tx_id) - esp_timer_get_time();
    snprintf(buf, n,
        "{\"ok\":%s,\"sid\":%lu,\"tx\":%lu,\"id\":%lu,\"ptt\":%s,\"owner\":\"%s\",\"reason\":\"%s\",\"on\":%s,"
        "\"rel\":%s,\"tail\":%s,\"remaining_ms\":%ld,\"pcm\":%u}",
        accepted ? "true" : "false", (unsigned long)s_session,
        (unsigned long)s_tx_id, (unsigned long)request, s_ptt_hold ? "true" : "false",
        ptt_owner_name(), s_end_reason, s_on ? "true" : "false",
        s_releasing ? "true" : "false", s_tail_started ? "true" : "false",
        s_ptt_hold && left > 0 ? (long)((left + 999) / 1000) : 0L, (unsigned)s_tx_received_samples);
    xSemaphoreGive(s_key);
}

void sdr_status_json(char *buf, size_t n)
{
    if (!buf || !n || !s_key) { return; }
    xSemaphoreTake(s_key, portMAX_DELAY);
    const int64_t now = esp_timer_get_time();
    const unsigned long long pcm_age_ms = s_pcm_us ? (unsigned long long)
        ((now - s_pcm_us) / 1000) : 0ULL;
    portENTER_CRITICAL(&s_mux);
    const monitor_rx_source_t source = s_monitor.source;
    const unsigned rf_samples = s_monitor.rf_samples, network_samples = s_monitor.network_samples;
    const unsigned drops = s_monitor.drops;
    portEXIT_CRITICAL(&s_mux);
    snprintf(buf, n,
        "\"sdr\":{\"on\":%s,\"ws\":%s,\"sid\":%lu,\"txid\":%lu,\"ptt\":%s,\"owner\":\"%s\",\"reason\":\"%s\","
        "\"rel\":%s,\"tail\":%s,\"hold\":%s,\"pcm_age_ms\":%llu,\"ring\":%u,"
        "\"last_reason\":\"%s\",\"last_tx_ms\":%u,\"last_rel_ms\":%u,\"last_had_pcm\":%s,\"last_tail\":%s,\"pcm_ever\":%s,"
        "\"rel_total\":%u,\"rel_tail\":%u,\"rel_notail\":%u,\"rel_pcm_timeout\":%u,\"rel_force\":%u,"
        "\"rel_tail_timeout\":%u,\"rel_released_notail\":%u,"
        "\"off_stale\":%u,\"off_reject\":%u,\"on_reject\":%u,"
        "\"begin_busy\":%u,\"owner_mismatch\":%u,"
        "\"rx_source\":\"%s\",\"rf_samples\":%u,\"network_samples\":%u,"
        "\"rx\":%u,\"rsmp\":%llu,\"tx\":%u,\"dry\":%u,\"inj\":%u,\"starve\":%u,\"smp\":%u,\"blk\":%u,\"trim\":%u,\"wf\":%u,\"wb\":%u,\"drop\":%u,\"werr\":%u,\"rawpk\":%u,\"outpk\":%u,\"clip\":%u}",
        s_on ? "true" : "false", s_ws_fd >= 0 ? "true" : "false",
        (unsigned long)s_session, (unsigned long)s_tx_id,
        (s_ptt_hold && !s_releasing) ? "true" : "false",
        ptt_owner_name(), s_end_reason,
        s_releasing ? "true" : "false", s_tail_started ? "true" : "false",
        s_ptt_hold ? "true" : "false", pcm_age_ms, (unsigned)tx_level_locked(),
        s_last_reason, (unsigned)s_last_tx_ms, (unsigned)s_last_rel_ms,
        s_last_had_pcm ? "true" : "false", s_last_tail ? "true" : "false",
        s_pcm_ever ? "true" : "false",
        (unsigned)s_rel_total, (unsigned)s_rel_tail, (unsigned)s_rel_notail,
        (unsigned)s_rel_pcm_timeout, (unsigned)s_rel_force,
        (unsigned)s_rel_tail_timeout, (unsigned)s_rel_released_notail,
        (unsigned)s_off_stale, (unsigned)s_off_reject, (unsigned)s_on_reject,
        (unsigned)s_begin_busy, (unsigned)s_owner_mismatch,
        source == MONITOR_RX_NETWORK ? "network" : source == MONITOR_RX_RF ? "rf" : "none",
        rf_samples, network_samples,
        (unsigned)s_rx_pkts, (unsigned long long)s_rx_smp, (unsigned)s_tx_pkts,
        (unsigned)s_tx_dry, (unsigned)voice_bridge_level(), (unsigned)voice_bridge_starve(),
        (unsigned)s_tx_samples, (unsigned)voice_bridge_blocks(), (unsigned)voice_bridge_trim(),
        (unsigned)s_ws_frames, (unsigned)s_ws_bytes, drops, (unsigned)s_ws_send_err,
        (unsigned)s_tx_raw_peak, (unsigned)s_tx_processed_peak,
        (unsigned)s_tx_processed_clip);
    xSemaphoreGive(s_key);
}
