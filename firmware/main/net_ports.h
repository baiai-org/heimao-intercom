/*
 * net_ports -- configurable service ports (HTTP / HTTPS / NET-P2P UDP).
 *
 * Pure validation helpers are inline so host unit tests can verify them
 * without ESP-IDF headers.
 */
#pragma once

#include <stdbool.h>
#include <stdint.h>
#include <stddef.h>

#ifdef ESP_PLATFORM
#include "esp_err.h"
#endif

#ifdef __cplusplus
extern "C" {
#endif

#define NET_PORT_HTTP_DEFAULT   80u
#define NET_PORT_HTTPS_DEFAULT  443u
#define NET_PORT_P2P_DEFAULT    54321u
#define NET_PORT_P2P_MIN        1024u

typedef struct {
    uint16_t http;
    uint16_t https;
    uint16_t p2p;
} net_ports_cfg_t;

static inline uint16_t net_ports_p2p_probe(uint16_t p2p)
{
    return (p2p == 65535u) ? 65534u : (uint16_t)(p2p + 1u);
}

static inline bool net_ports_valid(uint16_t http, uint16_t https, uint16_t p2p, const char **err)
{
    if (http == 0u) {
        if (err) { *err = "HTTP 端口须在 1–65535 之间"; }
        return false;
    }
    if (https == 0u) {
        if (err) { *err = "HTTPS 端口须在 1–65535 之间"; }
        return false;
    }
    if (http == https) {
        if (err) { *err = "HTTP 与 HTTPS 端口不能相同"; }
        return false;
    }
    if (p2p < NET_PORT_P2P_MIN) {
        if (err) { *err = "公网直连 UDP 端口须在 1024–65535 之间"; }
        return false;
    }
    if (err) { *err = NULL; }
    return true;
}

#ifdef ESP_PLATFORM
void net_ports_init(void);
void net_ports_get(net_ports_cfg_t *out);
uint16_t net_ports_http(void);
uint16_t net_ports_https(void);
uint16_t net_ports_p2p(void);
esp_err_t net_ports_set(uint16_t http, uint16_t https, uint16_t p2p, const char **err_out);
esp_err_t net_ports_reset(void);
#endif

#ifdef __cplusplus
}
#endif
