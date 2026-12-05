/* Canonical panel address: a configured mDNS name discovers this board's IP.
 * This helper never uses a client-supplied address as the redirect target.
 */
#pragma once

#include <stdbool.h>
#include <stdint.h>
#include <ctype.h>
#include <stdio.h>
#include <string.h>

/* A dotted-quad LAN address that is safe to put into a Location header. */
static inline bool panel_ip_address_ok(const char *ip)
{
    unsigned a, b, c, d;
    char extra;
    if (!ip || strlen(ip) > 15 || strspn(ip, "0123456789.") != strlen(ip)) {
        return false;
    }
    if (sscanf(ip, "%u.%u.%u.%u%c", &a, &b, &c, &d, &extra) != 4) { return false; }
    return a != 0 && a != 127 && a < 224 && b <= 255 && c <= 255 && d <= 255;
}

/* Canonical HTTPS entry for the panel: always this board's own address, never
 * a client-supplied host, so a plain-HTTP visit cannot bounce a client to an
 * attacker-chosen name. */
static inline bool panel_https_location_port(const char *ip, uint16_t https_port,
                                             char *out, size_t cap)
{
    if (!out || !cap) { return false; }
    out[0] = '\0';
    if (!panel_ip_address_ok(ip)) { return false; }
    const uint16_t eff = https_port ? https_port : 443u;
    int size;
    if (eff == 443u) {
        const size_t len = strlen(ip);
        if (cap < 8 + len + 2) { return false; }
        memcpy(out, "https://", 8);
        memcpy(out + 8, ip, len);
        out[8 + len] = '/';
        out[9 + len] = '\0';
        return true;
    }
    size = snprintf(out, cap, "https://%s:%u/", ip, (unsigned)eff);
    if (size < 0 || (size_t)size >= cap) { out[0] = '\0'; return false; }
    return true;
}

static inline bool panel_https_location(const char *ip, char *out, size_t cap)
{
    return panel_https_location_port(ip, 443u, out, cap);
}

/* Basic syntax guard for a canonical IPv6 literal placed into a Location header. */
static inline bool panel_ip6_address_ok(const char *ip6)
{
    if (!ip6 || !*ip6) { return false; }
    const size_t len = strlen(ip6);
    if (len < 2 || len > 45) { return false; }
    bool has_colon = false;
    for (size_t i = 0; i < len; ++i) {
        const unsigned char c = (unsigned char)ip6[i];
        if (c == ':') { has_colon = true; continue; }
        if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F') || c == '.') {
            continue;
        }
        return false;
    }
    return has_colon;
}

static inline bool panel_https_location_ip6_port(const char *ip6, uint16_t https_port,
                                                 char *out, size_t cap)
{
    if (!out || !cap) { return false; }
    out[0] = '\0';
    if (!panel_ip6_address_ok(ip6)) { return false; }
    const uint16_t eff = https_port ? https_port : 443u;
    int size;
    if (eff == 443u) {
        size = snprintf(out, cap, "https://[%s]/", ip6);
    } else {
        size = snprintf(out, cap, "https://[%s]:%u/", ip6, (unsigned)eff);
    }
    if (size < 0 || (size_t)size >= cap) { out[0] = '\0'; return false; }
    return true;
}

static inline bool panel_address_location_port(const char *host, const char *name,
                                               const char *ip, bool secure,
                                               uint16_t port, char *out, size_t cap)
{
    if (!out || !cap) { return false; }
    out[0] = '\0';
    if (!host || !name || !ip || !name[0] || strlen(name) > 63) { return false; }

    const uint16_t def_port = secure ? 443u : 80u;
    const uint16_t eff = port ? port : def_port;

    /* Only our exact advertised .local name, with the expected port.
     * IP literals, provisioning addresses and reverse-proxy hosts stay intact.
     */
    const char *colon = strchr(host, ':');
    if (eff == def_port) {
        if (colon && strcmp(colon, secure ? ":443" : ":80")) { return false; }
    } else {
        char expected_port[8];
        snprintf(expected_port, sizeof(expected_port), ":%u", (unsigned)eff);
        if (!colon || strcmp(colon, expected_port)) { return false; }
    }
    size_t len = colon ? (size_t)(colon - host) : strlen(host);
    if (len && host[len - 1] == '.') { --len; }
    char expected[70];
    const int n = snprintf(expected, sizeof(expected), "%s.local", name);
    if (n <= 0 || (size_t)n != len) { return false; }
    for (size_t i = 0; i < len; ++i) {
        if (tolower((unsigned char)host[i]) != tolower((unsigned char)expected[i])) {
            return false;
        }
    }

    if (!panel_ip_address_ok(ip)) { return false; }
    int size;
    if (eff == def_port) {
        size = snprintf(out, cap, "%s://%s/", secure ? "https" : "http", ip);
    } else {
        size = snprintf(out, cap, "%s://%s:%u/", secure ? "https" : "http", ip, (unsigned)eff);
    }
    if (size < 0 || (size_t)size >= cap) { out[0] = '\0'; return false; }
    return true;
}

static inline bool panel_address_location(const char *host, const char *name,
                                          const char *ip, bool secure,
                                          char *out, size_t cap)
{
    return panel_address_location_port(host, name, ip, secure, secure ? 443u : 80u, out, cap);
}
