#include "bridge_echo.h"

#include <string.h>
#include "esp_log.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "nvs.h"

#include "ptt.h"
#include "rx_guard.h"
#include "voice.h"

static const char *TAG = "br_echo";

typedef struct {
    uint32_t version;
    bridge_echo_config_t mode[2];
} saved_echo_config_t;

static saved_echo_config_t s_cfg = {
    1,
    {
        { BRIDGE_ECHO_DEFAULT_DELAY, BRIDGE_ECHO_DEFAULT_DUR, 0, {0, 0, 0} },
        { BRIDGE_ECHO_DEFAULT_DELAY, BRIDGE_ECHO_DEFAULT_DUR, 0, {0, 0, 0} },
    },
};

static portMUX_TYPE s_mux = portMUX_INITIALIZER_UNLOCKED;
static StaticSemaphore_t s_save_storage;
static SemaphoreHandle_t s_save_lock;

static uint8_t s_mode;
static bool s_active;
static bridge_echo_state_t s_state;
static int64_t s_deadline_us;
static uint32_t s_voice_generation;
static bridge_echo_event_t s_last;
static void (*s_wake)(void);

static bool valid_cfg(const bridge_echo_config_t *c)
{
    return c->enabled <= 1 &&
           c->delay_ms >= BRIDGE_ECHO_MIN_MS && c->delay_ms <= BRIDGE_ECHO_MAX_MS &&
           c->duration_ms >= BRIDGE_ECHO_MIN_MS && c->duration_ms <= BRIDGE_ECHO_MAX_MS &&
           c->reserved[0] == 0 && c->reserved[1] == 0 && c->reserved[2] == 0;
}

void bridge_echo_init(void)
{
    if (!s_save_lock) {
        s_save_lock = xSemaphoreCreateMutexStatic(&s_save_storage);
    }
    saved_echo_config_t cfg;
    size_t size = sizeof(cfg);
    nvs_handle_t h;
    if (nvs_open("orl", NVS_READONLY, &h) == ESP_OK) {
        if (nvs_get_blob(h, "brecho1", &cfg, &size) == ESP_OK && size == sizeof(cfg) &&
            cfg.version == 1 && valid_cfg(&cfg.mode[0]) && valid_cfg(&cfg.mode[1])) {
            portENTER_CRITICAL(&s_mux);
            s_cfg = cfg;
            portEXIT_CRITICAL(&s_mux);
        }
        nvs_close(h);
    }
}

void bridge_echo_set_wake(void (*wake)(void))
{
    portENTER_CRITICAL(&s_mux);
    s_wake = wake;
    portEXIT_CRITICAL(&s_mux);
}

int64_t bridge_echo_deadline_us(void)
{
    portENTER_CRITICAL(&s_mux);
    const int64_t deadline = s_deadline_us;
    portEXIT_CRITICAL(&s_mux);
    return deadline;
}

/* Synchronize with the actual PTT transition, including watchdog release and
 * ownership preemption. The caller holds PTT control and the echo state lock. */
static void sync_release_locked(const ptt_echo_timing_t *timing, int64_t now)
{
    if (s_state == BRIDGE_ECHO_KEYED && !timing->deadline_us) {
        s_last.rf_off_us = timing->released_us;
        s_last.reason = timing->preempted ? BRIDGE_ECHO_EVENT_VOICE_BUSY : BRIDGE_ECHO_EVENT_COMPLETED;
        s_state = timing->settle_until_us > now ? BRIDGE_ECHO_SETTLE : BRIDGE_ECHO_IDLE;
        s_deadline_us = s_state == BRIDGE_ECHO_SETTLE ? timing->settle_until_us : 0;
    }
    if (s_state == BRIDGE_ECHO_SETTLE && now >= s_deadline_us) {
        s_state = BRIDGE_ECHO_IDLE;
        s_deadline_us = 0;
    }
}

/* PTT control stays locked for the state change and any pad operation.
 * Never unkey another owner if it got there before the cancel. */
static void cancel_locked(bridge_echo_event_reason_t reason)
{
    ptt_echo_timing_t timing = ptt_echo_timing();
    portENTER_CRITICAL(&s_mux);
    sync_release_locked(&timing, esp_timer_get_time());
    const bool keyed = s_state == BRIDGE_ECHO_KEYED;
    if (s_state == BRIDGE_ECHO_WAITING) {
        s_last.reason = reason;
        s_state = BRIDGE_ECHO_IDLE;
        s_deadline_us = 0;
    }
    portEXIT_CRITICAL(&s_mux);

    if (keyed) {
        (void)ptt_echo_key(false, 0);
        timing = ptt_echo_timing();
        portENTER_CRITICAL(&s_mux);
        sync_release_locked(&timing, esp_timer_get_time());
        s_last.reason = reason;
        portEXIT_CRITICAL(&s_mux);
    }
}

void bridge_echo_cancel(void)
{
    ptt_control_lock();
    cancel_locked(voice_rf_carrier_present() ? BRIDGE_ECHO_EVENT_RF_CARRIER : BRIDGE_ECHO_EVENT_CANCELLED);
    ptt_control_unlock();
}

void bridge_echo_context(uint8_t mode, bool active)
{
    active = active && (mode == 1 || mode == 2);
    ptt_control_lock();
    portENTER_CRITICAL(&s_mux);
    const bool changed = s_mode != mode || s_active != active;
    portEXIT_CRITICAL(&s_mux);
    if (changed) {
        cancel_locked(BRIDGE_ECHO_EVENT_CONTEXT_CHANGED);
        portENTER_CRITICAL(&s_mux);
        s_mode = mode;
        s_active = active;
        s_state = BRIDGE_ECHO_IDLE;
        s_deadline_us = 0;
        portEXIT_CRITICAL(&s_mux);
    }
    ptt_control_unlock();
}

void bridge_echo_on_rx_end(uint8_t mode, uint32_t rx_ms, const char *end_reason,
                           int64_t cos_off_us, uint32_t voice_generation, uint8_t cos_guard_outputs)
{
    if ((mode != 1 && mode != 2) || !end_reason || cos_off_us <= 0) { return; }
    const int64_t end_us = esp_timer_get_time();
    ptt_control_lock();
    const ptt_echo_timing_t timing = ptt_echo_timing();
    bridge_echo_event_reason_t reason = BRIDGE_ECHO_EVENT_WAITING;
    if (strcmp(end_reason, "cos") != 0) {
        reason = BRIDGE_ECHO_EVENT_RX_ABORTED;
    } else if (rx_ms < BRIDGE_ECHO_MIN_RX_MS) {
        reason = BRIDGE_ECHO_EVENT_SHORT_RX;
    } else if (cos_guard_outputs || rx_guard_blocked() != 0) {
        /* A valid RF->NET over can close under an APP/speaker-only guard.
         * Never replay that return just because the guard expired in the tail. */
        reason = BRIDGE_ECHO_EVENT_RX_GUARD;
    } else if (ptt_voice_generation(NULL, NULL) != voice_generation || ptt_owner() != PTT_OWNER_NONE ||
               ptt_maintenance_blocked() || voice_network_busy()) {
        reason = BRIDGE_ECHO_EVENT_VOICE_BUSY;
    } else if (voice_rf_carrier_present()) {
        reason = BRIDGE_ECHO_EVENT_RF_CARRIER;
    }

    void (*wake)(void) = NULL;
    portENTER_CRITICAL(&s_mux);
    sync_release_locked(&timing, end_us);
    if (s_state == BRIDGE_ECHO_IDLE && s_active && s_mode == mode && s_cfg.mode[mode - 1].enabled) {
        const bridge_echo_config_t *c = &s_cfg.mode[mode - 1];
        const int64_t cos_deadline = cos_off_us + (int64_t)c->delay_ms * 1000;
        s_last = (bridge_echo_event_t){
            .mode = mode, .delay_ms = c->delay_ms, .duration_ms = c->duration_ms,
            .cos_off_us = cos_off_us, .rfnet_end_us = end_us, .reason = reason,
        };
        if (reason == BRIDGE_ECHO_EVENT_WAITING) {
            /* Drain and enqueue the whole network tail before any RF return,
             * while counting its time toward the configured delay. */
            s_state = BRIDGE_ECHO_WAITING;
            s_deadline_us = cos_deadline > end_us ? cos_deadline : end_us;
            s_last.target_us = s_deadline_us;
            s_voice_generation = voice_generation;
            wake = s_wake;
        }
    }
    portEXIT_CRITICAL(&s_mux);
    ptt_control_unlock();
    if (wake) { wake(); }
}

void bridge_echo_tick(void)
{
    /* Order: PTT control -> short echo state lock. No GPIO/audio/NVS under
     * the spinlock, and no bridge/monitor mutex acquisition under PTT. */
    ptt_control_lock();
    const int64_t now = esp_timer_get_time();
    const ptt_echo_timing_t timing = ptt_echo_timing();
    const uint32_t voice_generation = ptt_voice_generation(NULL, NULL);
    uint32_t duration_ms = 0;
    portENTER_CRITICAL(&s_mux);
    sync_release_locked(&timing, now);
    if (s_state == BRIDGE_ECHO_WAITING) {
        if (s_voice_generation != voice_generation) {
            s_last.reason = BRIDGE_ECHO_EVENT_VOICE_BUSY;
            s_state = BRIDGE_ECHO_IDLE;
            s_deadline_us = 0;
        } else if (now >= s_deadline_us) {
            duration_ms = s_last.duration_ms;
        }
    }
    portEXIT_CRITICAL(&s_mux);

    if (duration_ms) {
        bridge_echo_event_reason_t reason;
        if (rx_guard_blocked() != 0) {
            reason = BRIDGE_ECHO_EVENT_RX_GUARD;
        } else if (voice_rf_carrier_present()) {
            reason = BRIDGE_ECHO_EVENT_RF_CARRIER;
        } else if (voice_network_busy() || !ptt_echo_key(true, duration_ms)) {
            reason = BRIDGE_ECHO_EVENT_VOICE_BUSY;
        } else {
            reason = BRIDGE_ECHO_EVENT_KEYED;
        }
        const ptt_echo_timing_t keyed = ptt_echo_timing();
        portENTER_CRITICAL(&s_mux);
        s_last.reason = reason;
        if (reason == BRIDGE_ECHO_EVENT_KEYED) {
            s_state = BRIDGE_ECHO_KEYED;
            s_last.rf_on_us = keyed.keyed_us;
            s_deadline_us = keyed.deadline_us;
        } else {
            s_state = BRIDGE_ECHO_IDLE;
            s_deadline_us = 0;
        }
        portEXIT_CRITICAL(&s_mux);
    }
    ptt_control_unlock();
}

bool bridge_echo_waiting(void)
{
    portENTER_CRITICAL(&s_mux);
    const bool w = (s_state == BRIDGE_ECHO_WAITING);
    portEXIT_CRITICAL(&s_mux);
    return w;
}

bool bridge_echo_keyed(void)
{
    return ptt_echo_keyed();
}

bool bridge_echo_settling(void)
{
    ptt_control_lock();
    const ptt_echo_timing_t timing = ptt_echo_timing();
    const int64_t now = esp_timer_get_time();
    portENTER_CRITICAL(&s_mux);
    const bool settling = (s_state == BRIDGE_ECHO_KEYED || s_state == BRIDGE_ECHO_SETTLE) &&
                          now < timing.settle_until_us;
    portEXIT_CRITICAL(&s_mux);
    ptt_control_unlock();
    return settling;
}

const char *bridge_echo_state_name(bridge_echo_state_t state)
{
    switch (state) {
    case BRIDGE_ECHO_WAITING: return "waiting";
    case BRIDGE_ECHO_KEYED:   return "keyed";
    case BRIDGE_ECHO_SETTLE:  return "settle";
    default:                  return "idle";
    }
}

const char *bridge_echo_event_reason_name(bridge_echo_event_reason_t reason)
{
    switch (reason) {
    case BRIDGE_ECHO_EVENT_WAITING: return "waiting";
    case BRIDGE_ECHO_EVENT_KEYED: return "keyed";
    case BRIDGE_ECHO_EVENT_COMPLETED: return "completed";
    case BRIDGE_ECHO_EVENT_RX_GUARD: return "rx_guard";
    case BRIDGE_ECHO_EVENT_VOICE_BUSY: return "voice_busy";
    case BRIDGE_ECHO_EVENT_RF_CARRIER: return "rf_carrier";
    case BRIDGE_ECHO_EVENT_CONTEXT_CHANGED: return "context_changed";
    case BRIDGE_ECHO_EVENT_DISABLED: return "disabled";
    case BRIDGE_ECHO_EVENT_CANCELLED: return "cancelled";
    case BRIDGE_ECHO_EVENT_SHORT_RX: return "short_rx";
    case BRIDGE_ECHO_EVENT_RX_ABORTED: return "rx_aborted";
    default: return "none";
    }
}

void bridge_echo_status(bridge_echo_status_t *out)
{
    if (!out) { return; }
    ptt_control_lock();
    const ptt_echo_timing_t timing = ptt_echo_timing();
    const int64_t now = esp_timer_get_time();
    portENTER_CRITICAL(&s_mux);
    sync_release_locked(&timing, now);
    out->p2p = s_cfg.mode[0];
    out->relay = s_cfg.mode[1];
    bridge_echo_state_t st = s_state;
    uint32_t rem = 0;
    if (st != BRIDGE_ECHO_IDLE) {
        if (s_deadline_us > now) {
            rem = (uint32_t)((s_deadline_us - now + 999) / 1000);
        } else if (st == BRIDGE_ECHO_SETTLE) {
            st = BRIDGE_ECHO_IDLE;
        }
    }
    out->state = st;
    out->remaining_ms = rem;
    out->last = s_last;
    portEXIT_CRITICAL(&s_mux);
    ptt_control_unlock();
}

esp_err_t bridge_echo_configure_readback(uint8_t mode, const char *value, bridge_echo_config_t *committed)
{
    if ((mode != 1 && mode != 2) || !value || !s_save_lock) { return ESP_ERR_INVALID_ARG; }
    uint32_t fields[3] = {0};
    const char *p = value;
    for (unsigned i = 0; i < 3; ++i) {
        if (*p < '0' || *p > '9') { return ESP_ERR_INVALID_ARG; }
        do {
            const unsigned digit = (unsigned)(*p++ - '0');
            if (fields[i] > (BRIDGE_ECHO_MAX_MS - digit) / 10u) { return ESP_ERR_INVALID_ARG; }
            fields[i] = fields[i] * 10u + digit;
        } while (*p >= '0' && *p <= '9');
        if (i < 2 ? *p++ != ',' : *p != '\0') { return ESP_ERR_INVALID_ARG; }
    }
    if (fields[0] > 1) { return ESP_ERR_INVALID_ARG; }
    const bridge_echo_config_t next = {
        .delay_ms = fields[1],
        .duration_ms = fields[2],
        .enabled = (uint8_t)fields[0],
        .reserved = {0, 0, 0},
    };
    if (!valid_cfg(&next)) { return ESP_ERR_INVALID_ARG; }

    xSemaphoreTake(s_save_lock, portMAX_DELAY);
    saved_echo_config_t cfg;
    portENTER_CRITICAL(&s_mux);
    cfg = s_cfg;
    portEXIT_CRITICAL(&s_mux);
    cfg.mode[mode - 1] = next;

    nvs_handle_t h;
    esp_err_t err = nvs_open("orl", NVS_READWRITE, &h);
    if (err == ESP_OK) {
        err = nvs_set_blob(h, "brecho1", &cfg, sizeof(cfg));
        if (err == ESP_OK) { err = nvs_commit(h); }
        nvs_close(h);
    }
    if (err == ESP_OK) {
        /* Keep flash writes outside the PTT transaction. */
        ptt_control_lock();
        portENTER_CRITICAL(&s_mux);
        s_cfg = cfg;
        const bool disabled = mode == s_mode && !next.enabled;
        portEXIT_CRITICAL(&s_mux);
        if (disabled) { cancel_locked(BRIDGE_ECHO_EVENT_DISABLED); }
        ptt_control_unlock();
        if (committed) { *committed = next; }
    }
    xSemaphoreGive(s_save_lock);
    return err;
}

esp_err_t bridge_echo_configure(uint8_t mode, const char *value)
{
    return bridge_echo_configure_readback(mode, value, NULL);
}
