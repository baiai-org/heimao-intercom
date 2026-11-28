/* Analog-bridge pseudo-echo (blank carrier return after genuine RF->NET RX).
 * Isolated from user rx_guard to prevent blocking follow-up speech or creating
 * a self-echo loop. */
#pragma once

#include <stdbool.h>
#include <stdint.h>
#include "esp_err.h"

#ifdef __cplusplus
extern "C" {
#endif

#define BRIDGE_ECHO_MIN_MS          1u
#define BRIDGE_ECHO_MAX_MS          5000u
#define BRIDGE_ECHO_DEFAULT_DELAY   200u
#define BRIDGE_ECHO_DEFAULT_DUR     300u
#define BRIDGE_ECHO_MIN_RX_MS       80u
#define BRIDGE_ECHO_SETTLE_MS       150u

typedef enum {
    BRIDGE_ECHO_IDLE = 0,
    BRIDGE_ECHO_WAITING,
    BRIDGE_ECHO_KEYED,
    BRIDGE_ECHO_SETTLE,
} bridge_echo_state_t;

typedef struct {
    uint32_t delay_ms;
    uint32_t duration_ms;
    uint8_t enabled;
    uint8_t reserved[3];
} bridge_echo_config_t;

typedef struct {
    bridge_echo_config_t p2p;
    bridge_echo_config_t relay;
    bridge_echo_state_t state;
    uint32_t remaining_ms;
} bridge_echo_status_t;

void bridge_echo_init(void);
void bridge_echo_context(uint8_t mode, bool active);
void bridge_echo_on_rx_end(uint8_t mode, uint32_t rx_ms, const char *end_reason);
void bridge_echo_cancel(void);
void bridge_echo_tick(void);
bool bridge_echo_waiting(void);
bool bridge_echo_keyed(void);
bool bridge_echo_settling(void);
void bridge_echo_status(bridge_echo_status_t *out);
const char *bridge_echo_state_name(bridge_echo_state_t state);

/* Atomic per-mode save. Format: enabled(0/1),delay_ms(1..5000),duration_ms(1..5000). */
esp_err_t bridge_echo_configure(uint8_t mode, const char *value);

#ifdef __cplusplus
}
#endif
