#include "net_ports.h"

#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/portmacro.h"
#include "nvs.h"

static const char *TAG = "net_ports";

#define NVS_NS         "orl"
#define KEY_HTTP_PORT  "http_port"
#define KEY_HTTPS_PORT "https_port"
#define KEY_P2P_PORT   "p2p_port"

static portMUX_TYPE s_mux = portMUX_INITIALIZER_UNLOCKED;
static net_ports_cfg_t s_cfg = {
    .http = NET_PORT_HTTP_DEFAULT,
    .https = NET_PORT_HTTPS_DEFAULT,
    .p2p = NET_PORT_P2P_DEFAULT,
};
static bool s_loaded = false;

void net_ports_init(void)
{
    uint16_t http = NET_PORT_HTTP_DEFAULT;
    uint16_t https = NET_PORT_HTTPS_DEFAULT;
    uint16_t p2p = NET_PORT_P2P_DEFAULT;

    nvs_handle_t h = 0;
    if (nvs_open(NVS_NS, NVS_READONLY, &h) == ESP_OK) {
        uint16_t v = 0;
        if (nvs_get_u16(h, KEY_HTTP_PORT, &v) == ESP_OK) { http = v; }
        if (nvs_get_u16(h, KEY_HTTPS_PORT, &v) == ESP_OK) { https = v; }
        if (nvs_get_u16(h, KEY_P2P_PORT, &v) == ESP_OK) { p2p = v; }
        nvs_close(h);
    }

    const char *err = NULL;
    if (!net_ports_valid(http, https, p2p, &err)) {
        ESP_LOGW(TAG, "invalid stored ports (%u/%u/%u: %s), falling back to defaults",
                 (unsigned)http, (unsigned)https, (unsigned)p2p, err ? err : "?");
        http = NET_PORT_HTTP_DEFAULT;
        https = NET_PORT_HTTPS_DEFAULT;
        p2p = NET_PORT_P2P_DEFAULT;
    }

    portENTER_CRITICAL(&s_mux);
    s_cfg.http = http;
    s_cfg.https = https;
    s_cfg.p2p = p2p;
    s_loaded = true;
    portEXIT_CRITICAL(&s_mux);

    ESP_LOGI(TAG, "configured ports: http=%u https=%u p2p=%u",
             (unsigned)http, (unsigned)https, (unsigned)p2p);
}

void net_ports_get(net_ports_cfg_t *out)
{
    if (!out) { return; }
    if (!s_loaded) { net_ports_init(); }
    portENTER_CRITICAL(&s_mux);
    *out = s_cfg;
    portEXIT_CRITICAL(&s_mux);
}

uint16_t net_ports_http(void)
{
    net_ports_cfg_t cfg;
    net_ports_get(&cfg);
    return cfg.http;
}

uint16_t net_ports_https(void)
{
    net_ports_cfg_t cfg;
    net_ports_get(&cfg);
    return cfg.https;
}

uint16_t net_ports_p2p(void)
{
    net_ports_cfg_t cfg;
    net_ports_get(&cfg);
    return cfg.p2p;
}

esp_err_t net_ports_set(uint16_t http, uint16_t https, uint16_t p2p, const char **err_out)
{
    if (!net_ports_valid(http, https, p2p, err_out)) {
        return ESP_ERR_INVALID_ARG;
    }
    nvs_handle_t h = 0;
    esp_err_t err = nvs_open(NVS_NS, NVS_READWRITE, &h);
    if (err != ESP_OK) {
        if (err_out) { *err_out = "无法打开配置存储"; }
        return err;
    }
    err = nvs_set_u16(h, KEY_HTTP_PORT, http);
    if (err == ESP_OK) { err = nvs_set_u16(h, KEY_HTTPS_PORT, https); }
    if (err == ESP_OK) { err = nvs_set_u16(h, KEY_P2P_PORT, p2p); }
    if (err == ESP_OK) { err = nvs_commit(h); }
    nvs_close(h);
    if (err != ESP_OK) {
        if (err_out) { *err_out = "端口配置保存失败"; }
        return err;
    }

    portENTER_CRITICAL(&s_mux);
    s_cfg.http = http;
    s_cfg.https = https;
    s_cfg.p2p = p2p;
    s_loaded = true;
    portEXIT_CRITICAL(&s_mux);

    ESP_LOGI(TAG, "saved ports: http=%u https=%u p2p=%u",
             (unsigned)http, (unsigned)https, (unsigned)p2p);
    return ESP_OK;
}

esp_err_t net_ports_reset(void)
{
    return net_ports_set(NET_PORT_HTTP_DEFAULT, NET_PORT_HTTPS_DEFAULT,
                         NET_PORT_P2P_DEFAULT, NULL);
}
