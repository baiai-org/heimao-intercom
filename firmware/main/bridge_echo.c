#include "bridge_echo.h"

#include <string.h>
#include "esp_log.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "nvs.h"

#include "ptt.h"
#include "rx_guard.h"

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
static uint32_t s_armed_dur_ms;
static int64_t s_deadline_us;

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

void bridge_echo_cancel(void)
{
    bool was_keyed = false;
    ptt_control_lock();
    portENTER_CRITICAL(&s_mux);
    if (s_state == BRIDGE_ECHO_KEYED) {
        was_keyed = true;
    }
    if (s_state == BRIDGE_ECHO_WAITING || s_state == BRIDGE_ECHO_KEYED) {
        s_state = was_keyed ? BRIDGE_ECHO_SETTLE : BRIDGE_ECHO_IDLE;
        s_deadline_us = was_keyed ? esp_timer_get_time() + (int64_t)BRIDGE_ECHO_SETTLE_MS * 1000 : 0;
        s_armed_dur_ms = 0;
    }
    portEXIT_CRITICAL(&s_mux);
    if (was_keyed) {
        (void)ptt_echo_key(false, 0);
    }
    ptt_control_unlock();
}

void bridge_echo_context(uint8_t mode, bool active)
{
    active = active && (mode == 1 || mode == 2);
    bool was_keyed = false;
    ptt_control_lock();
    portENTER_CRITICAL(&s_mux);
    if (s_mode != mode || s_active != active) {
        was_keyed = (s_state == BRIDGE_ECHO_KEYED);
        s_state = BRIDGE_ECHO_IDLE;
        s_deadline_us = 0;
        s_armed_dur_ms = 0;
    }
    s_mode = mode;
    s_active = active;
    portEXIT_CRITICAL(&s_mux);
    if (was_keyed) {
        (void)ptt_echo_key(false, 0);
    }
    ptt_control_unlock();
}

void bridge_echo_on_rx_end(uint8_t mode, uint32_t rx_ms, const char *end_reason)
{
    if ((mode != 1 && mode != 2) || !end_reason || strcmp(end_reason, "cos") != 0) {
        return;
    }
    if (rx_ms < BRIDGE_ECHO_MIN_RX_MS) {
        return;
    }
    if (rx_guard_blocked() != 0 || ptt_owner() != PTT_OWNER_NONE || ptt_maintenance_blocked()) {
        return;
    }
    const int64_t now = esp_timer_get_time();
    portENTER_CRITICAL(&s_mux);
    if (s_active && s_mode == mode) {
        if (s_state == BRIDGE_ECHO_SETTLE && now >= s_deadline_us) {
            s_state = BRIDGE_ECHO_IDLE;
            s_deadline_us = 0;
        }
        const bridge_echo_config_t *c = &s_cfg.mode[mode - 1];
        if (s_state == BRIDGE_ECHO_IDLE && c->enabled) {
            s_state = BRIDGE_ECHO_WAITING;
            s_deadline_us = now + (int64_t)c->delay_ms * 1000;
            s_armed_dur_ms = c->duration_ms;
        }
    }
    portEXIT_CRITICAL(&s_mux);
}

void bridge_echo_tick(void)
{
    /* Pair the state decision with its pad operation under PTT ownership.
     * Cancel, mode changes and disable use the same lock order: PTT, then
     * the short echo-state spinlock. No PTT operation runs inside the spinlock. */
    ptt_control_lock();
    const int64_t now = esp_timer_get_time();
    bool start_key = false;
    bool stop_key = false;
    uint32_t dur_ms = 0;

    portENTER_CRITICAL(&s_mux);
    switch (s_state) {
    case BRIDGE_ECHO_IDLE:
        break;
    case BRIDGE_ECHO_WAITING:
        if (!s_active || !s_cfg.mode[s_mode - 1].enabled) {
            s_state = BRIDGE_ECHO_IDLE;
            s_deadline_us = 0;
            s_armed_dur_ms = 0;
        } else if (now >= s_deadline_us) {
            start_key = true;
            dur_ms = s_armed_dur_ms;
            s_state = BRIDGE_ECHO_KEYED;
            s_deadline_us = now + (int64_t)dur_ms * 1000;
        }
        break;
    case BRIDGE_ECHO_KEYED:
        if (!s_active || !s_cfg.mode[s_mode - 1].enabled || now >= s_deadline_us) {
            stop_key = true;
            s_state = BRIDGE_ECHO_SETTLE;
            s_deadline_us = now + (int64_t)BRIDGE_ECHO_SETTLE_MS * 1000;
            s_armed_dur_ms = 0;
        }
        break;
    case BRIDGE_ECHO_SETTLE:
        if (now >= s_deadline_us) {
            s_state = BRIDGE_ECHO_IDLE;
            s_deadline_us = 0;
        }
        break;
    }
    portEXIT_CRITICAL(&s_mux);

    if (start_key) {
        if (rx_guard_blocked() != 0 || !ptt_echo_key(true, dur_ms)) {
            portENTER_CRITICAL(&s_mux);
            if (s_state == BRIDGE_ECHO_KEYED) {
                s_state = BRIDGE_ECHO_IDLE;
                s_deadline_us = 0;
                s_armed_dur_ms = 0;
            }
            portEXIT_CRITICAL(&s_mux);
            start_key = false;
        }
    } else if (stop_key) {
        (void)ptt_echo_key(false, 0);
    } else if (bridge_echo_keyed() && !ptt_echo_keyed()) {
        /* Preempted by a higher-priority TX owner (NETWORK/TALK/SDR) or watchdog. */
        portENTER_CRITICAL(&s_mux);
        if (s_state == BRIDGE_ECHO_KEYED) {
            s_state = BRIDGE_ECHO_IDLE;
            s_deadline_us = 0;
            s_armed_dur_ms = 0;
        }
        portEXIT_CRITICAL(&s_mux);
    }
    ptt_control_unlock();
    if (start_key) {
        ESP_LOGI(TAG, "pseudo-echo keyed (%lu ms)", (unsigned long)dur_ms);
    } else if (stop_key) {
        ESP_LOGI(TAG, "pseudo-echo released (settle %u ms)", (unsigned)BRIDGE_ECHO_SETTLE_MS);
    }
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
    portENTER_CRITICAL(&s_mux);
    const bool k = (s_state == BRIDGE_ECHO_KEYED);
    portEXIT_CRITICAL(&s_mux);
    return k;
}

bool bridge_echo_settling(void)
{
    const int64_t now = esp_timer_get_time();
    portENTER_CRITICAL(&s_mux);
    const bool s = (s_state == BRIDGE_ECHO_SETTLE && now < s_deadline_us);
    portEXIT_CRITICAL(&s_mux);
    return s;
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

void bridge_echo_status(bridge_echo_status_t *out)
{
    if (!out) { return; }
    const int64_t now = esp_timer_get_time();
    portENTER_CRITICAL(&s_mux);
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
    portEXIT_CRITICAL(&s_mux);
}

esp_err_t bridge_echo_configure(uint8_t mode, const char *value)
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
        bool need_unkey = false;
        /* Keep flash writes outside the PTT transaction. */
        ptt_control_lock();
        portENTER_CRITICAL(&s_mux);
        s_cfg = cfg;
        if (mode == s_mode && !next.enabled) {
            need_unkey = (s_state == BRIDGE_ECHO_KEYED);
            if (s_state == BRIDGE_ECHO_WAITING || s_state == BRIDGE_ECHO_KEYED) {
                s_state = need_unkey ? BRIDGE_ECHO_SETTLE : BRIDGE_ECHO_IDLE;
                s_deadline_us = need_unkey ? esp_timer_get_time() + (int64_t)BRIDGE_ECHO_SETTLE_MS * 1000 : 0;
                s_armed_dur_ms = 0;
            }
        }
        portEXIT_CRITICAL(&s_mux);
        if (need_unkey) {
            (void)ptt_echo_key(false, 0);
        }
        ptt_control_unlock();
    }
    xSemaphoreGive(s_save_lock);
    return err;
}
