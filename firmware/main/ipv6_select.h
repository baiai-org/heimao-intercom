/* Pure IPv6 address selection policy for STA netif slots.
 *
 * Kept header-only with no ESP-IDF/lwIP dependencies so host unit tests can
 * exercise prefix rotation, deprecation, lifetime comparison, and tie-breaks
 * directly.
 */
#pragma once

#include <stdbool.h>
#include <stdint.h>

typedef struct {
    uint32_t addr[4];    /* 128-bit IPv6 address in network byte order */
    uint32_t pref_life;  /* remaining preferred lifetime (seconds) */
    uint32_t valid_life; /* remaining valid lifetime (seconds) */
    bool     preferred;  /* lwIP IP6_ADDR_PREFERRED */
    bool     deprecated; /* lwIP IP6_ADDR_DEPRECATED */
} ipv6_slot_info_t;

static inline uint32_t ipv6_word0_be(const uint32_t addr[4])
{
    const uint8_t *b = (const uint8_t *)addr;
    return ((uint32_t)b[0] << 24) | ((uint32_t)b[1] << 16) |
           ((uint32_t)b[2] << 8) | (uint32_t)b[3];
}

/* Scope rank: 0 = unusable, 1 = link-local (fe80::/10),
 * 2 = ULA (fc00::/7), 3 = global unicast (2000::/3 or other routable). */
static inline int ipv6_scope_rank(const uint32_t addr[4])
{
    if (!addr) { return 0; }
    if (addr[0] == 0 && addr[1] == 0 && addr[2] == 0 && addr[3] == 0) {
        return 0; /* :: unspecified */
    }
    const uint32_t w0 = ipv6_word0_be(addr);
    const uint8_t *b = (const uint8_t *)addr;
    if (addr[0] == 0 && addr[1] == 0 && addr[2] == 0 &&
        b[12] == 0 && b[13] == 0 && b[14] == 0 && b[15] == 1) {
        return 0; /* ::1 loopback */
    }
    if ((w0 & 0xFF000000u) == 0xFF000000u) {
        return 0; /* ff00::/8 multicast */
    }
    if ((w0 & 0xFFC00000u) == 0xFE800000u) {
        return 1; /* fe80::/10 link-local */
    }
    if ((w0 & 0xFE000000u) == 0xFC000000u) {
        return 2; /* fc00::/7 ULA */
    }
    return 3; /* global unicast */
}

static inline bool ipv6_slot_better(const ipv6_slot_info_t *cand, int cand_idx,
                                    const ipv6_slot_info_t *cur, int cur_idx,
                                    int last_got_idx)
{
    if (cand->preferred != cur->preferred) {
        return cand->preferred;
    }
    const int cand_scope = ipv6_scope_rank(cand->addr);
    const int cur_scope = ipv6_scope_rank(cur->addr);
    if (cand_scope != cur_scope) {
        return cand_scope > cur_scope;
    }
    if (cand->pref_life != cur->pref_life) {
        return cand->pref_life > cur->pref_life;
    }
    if (cand->valid_life != cur->valid_life) {
        return cand->valid_life > cur->valid_life;
    }
    const bool cand_last = (last_got_idx >= 0 && cand_idx == last_got_idx);
    const bool cur_last = (last_got_idx >= 0 && cur_idx == last_got_idx);
    if (cand_last != cur_last) {
        return cand_last;
    }
    return cand_idx > cur_idx;
}

/* Return index of the best usable IPv6 address slot, or -1 if none.
 * Sets *is_global to true when the selected address is global unicast. */
static inline int ipv6_select_best(const ipv6_slot_info_t *slots, int count,
                                   int last_got_idx, bool *is_global)
{
    if (is_global) { *is_global = false; }
    if (!slots || count <= 0) { return -1; }
    int best = -1;
    for (int i = 0; i < count; ++i) {
        if (!slots[i].preferred && !slots[i].deprecated) { continue; }
        if (ipv6_scope_rank(slots[i].addr) == 0) { continue; }
        if (best < 0 || ipv6_slot_better(&slots[i], i, &slots[best], best, last_got_idx)) {
            best = i;
        }
    }
    if (best >= 0 && is_global) {
        *is_global = (ipv6_scope_rank(slots[best].addr) == 3);
    }
    return best;
}
