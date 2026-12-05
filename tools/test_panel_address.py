"""Compile and exercise the production mDNS -> panel-IP redirect helper."""
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
HARNESS = r'''
#include "panel_address.h"
#include "net_ports.h"
#include "ipv6_select.h"
#include <assert.h>
#include <string.h>

static void set_v6(ipv6_slot_info_t *s, uint32_t w0, uint32_t w1, uint32_t w2, uint32_t w3,
                   bool pref, bool depr, uint32_t plife, uint32_t vlife) {
    uint8_t *b = (uint8_t *)s->addr;
    uint32_t w[4] = {w0, w1, w2, w3};
    for (int i = 0; i < 4; ++i) {
        b[i * 4 + 0] = (uint8_t)(w[i] >> 24);
        b[i * 4 + 1] = (uint8_t)(w[i] >> 16);
        b[i * 4 + 2] = (uint8_t)(w[i] >> 8);
        b[i * 4 + 3] = (uint8_t)(w[i]);
    }
    s->preferred = pref;
    s->deprecated = depr;
    s->pref_life = plife;
    s->valid_life = vlife;
}
int main(void) {
    const struct {
        const char *host, *name, *ip;
        bool secure;
        const char *expected;
    } cases[] = {
        {"orl2.local", "orl2", "192.0.2.178", false, "http://192.0.2.178/"},
        {"ORL2.LOCAL.:80", "orl2", "192.0.2.178", false, "http://192.0.2.178/"},
        {"orl2.local", "orl2", "192.0.2.178", true, "https://192.0.2.178/"},
        {"orl2.local:443", "orl2", "192.168.3.77", true, "https://192.168.3.77/"},
        {"orl3.local", "orl3", "192.0.2.198", false, "http://192.0.2.198/"},
        {"orl2.local:443", "orl2", "192.0.2.178", false, NULL},
        {"orl2.local:80", "orl2", "192.0.2.178", true, NULL},
        {"orl2.local:8080", "orl2", "192.0.2.178", false, NULL},
        {"192.0.2.178", "orl2", "192.0.2.178", false, NULL},
        {"192.168.4.1", "orl2", "192.0.2.178", false, NULL},
        {"[fe80::1234]", "orl2", "192.0.2.178", true, NULL},
        {"panel.example.com", "orl2", "192.0.2.178", true, NULL},
        {"orl2.local.evil.example", "orl2", "192.0.2.178", false, NULL},
        {"orl2.local@evil.example", "orl2", "192.0.2.178", false, NULL},
        {"orl2.local", "orl3", "192.0.2.178", false, NULL},
        {"orl2.local", "orl2", "", false, NULL},
        {"orl2.local", "orl2", "0.0.0.0", false, NULL},
        {"orl2.local", "orl2", "127.0.0.1", false, NULL},
        {"orl2.local", "orl2", "999.1.1.1", false, NULL},
        {"orl2.local", "orl2", "192.0.2.178/", false, NULL},
        {"orl2.local", "orl2", "10.1.1.1\r\nX:x", false, NULL},
        {NULL, "orl2", "192.0.2.178", false, NULL},
        {"orl2.local", NULL, "192.0.2.178", false, NULL},
        {"orl2.local", "orl2", NULL, false, NULL},
    };
    for (size_t i = 0; i < sizeof(cases)/sizeof(cases[0]); ++i) {
        char out[64] = "stale";
        const bool ok = panel_address_location(cases[i].host, cases[i].name,
            cases[i].ip, cases[i].secure, out, sizeof(out));
        assert(ok == (cases[i].expected != NULL));
        assert(!strcmp(out, cases[i].expected ? cases[i].expected : ""));
    }
    char tiny[4] = "old";
    assert(!panel_address_location("orl2.local", "orl2", "192.0.2.178", false, tiny, sizeof(tiny)));
    assert(tiny[0] == '\0');
    assert(!panel_address_location("orl2.local", "orl2", "192.0.2.178", false, NULL, 0));
    const struct { const char *ip; const char *expected; } https_cases[] = {
        {"192.0.2.178", "https://192.0.2.178/"},
        {"192.168.3.77", "https://192.168.3.77/"},
        {"0.0.0.0", NULL},
        {"127.0.0.1", NULL},
        {"255.1.1.1", NULL},
        {"999.1.1.1", NULL},
        {"192.0.2.178/", NULL},
        {"192.0.2.178:443", NULL},
        {"", NULL},
        {NULL, NULL},
    };
    for (size_t i = 0; i < sizeof(https_cases)/sizeof(https_cases[0]); ++i) {
        char out[64] = "stale";
        const bool ok = panel_https_location(https_cases[i].ip, out, sizeof(out));
        assert(ok == (https_cases[i].expected != NULL));
        assert(!strcmp(out, https_cases[i].expected ? https_cases[i].expected : ""));
    }
    char tiny2[4] = "old";
    assert(!panel_https_location("192.0.2.178", tiny2, sizeof(tiny2)));
    assert(tiny2[0] == '\0');

    /* Custom port validation and redirect formatting */
    const char *verr = NULL;
    assert(net_ports_valid(80, 443, 54321, &verr) && verr == NULL);
    assert(net_ports_valid(8080, 8443, 55000, &verr) && verr == NULL);
    assert(!net_ports_valid(0, 443, 54321, &verr) && verr != NULL);
    assert(!net_ports_valid(80, 0, 54321, &verr) && verr != NULL);
    assert(!net_ports_valid(8080, 8080, 54321, &verr) && verr != NULL);
    assert(!net_ports_valid(80, 443, 1023, &verr) && verr != NULL);
    assert(net_ports_p2p_probe(54321) == 54322);
    assert(net_ports_p2p_probe(65535) == 65534);

    char outp[64] = "";
    assert(panel_https_location_port("192.0.2.178", 8443, outp, sizeof(outp)));
    assert(!strcmp(outp, "https://192.0.2.178:8443/"));
    assert(panel_https_location_port("192.0.2.178", 443, outp, sizeof(outp)));
    assert(!strcmp(outp, "https://192.0.2.178/"));
    assert(panel_address_location_port("orl2.local:8080", "orl2", "192.0.2.178", false, 8080, outp, sizeof(outp)));
    assert(!strcmp(outp, "http://192.0.2.178:8080/"));
    assert(panel_address_location_port("orl2.local:8443", "orl2", "192.0.2.178", true, 8443, outp, sizeof(outp)));
    assert(!strcmp(outp, "https://192.0.2.178:8443/"));
    assert(!panel_address_location_port("orl2.local:80", "orl2", "192.0.2.178", false, 8080, outp, sizeof(outp)));

    /* IPv6 HTTPS redirect formatting */
    char out6[80] = "";
    assert(panel_https_location_ip6_port("240e:390:1234::56", 443, out6, sizeof(out6)));
    assert(!strcmp(out6, "https://[240e:390:1234::56]/"));
    assert(panel_https_location_ip6_port("240e:390:1234::56", 8443, out6, sizeof(out6)));
    assert(!strcmp(out6, "https://[240e:390:1234::56]:8443/"));
    assert(!panel_https_location_ip6_port("192.0.2.178", 443, out6, sizeof(out6)));
    assert(!panel_https_location_ip6_port("[240e::1]", 443, out6, sizeof(out6)));
    assert(!panel_https_location_ip6_port("240e::1\r\nX:y", 443, out6, sizeof(out6)));
    assert(!panel_https_location_ip6_port("", 443, out6, sizeof(out6)));

    /* IPv6 slot selection policy */
    ipv6_slot_info_t slots[6];
    memset(slots, 0, sizeof(slots));
    bool is_global = false;
    /* Slot 0: link-local, Slot 1: deprecated old global, Slot 2: preferred new global */
    set_v6(&slots[0], 0xfe800000u, 0, 0, 1, true, false, 0xffffffffu, 0xffffffffu);
    set_v6(&slots[1], 0x240e0001u, 0, 0, 1, false, true, 0, 3600);
    set_v6(&slots[2], 0x240e0002u, 0, 0, 2, true, false, 7200, 14400);
    assert(ipv6_select_best(slots, 6, -1, &is_global) == 2 && is_global);

    /* Both preferred global: longer pref_life wins over lower slot index */
    set_v6(&slots[1], 0x240e0001u, 0, 0, 1, true, false, 600, 3600);
    set_v6(&slots[2], 0x240e0002u, 0, 0, 2, true, false, 7200, 14400);
    assert(ipv6_select_best(slots, 6, 1, &is_global) == 2 && is_global);

    /* Equal pref_life: last_got_idx wins */
    set_v6(&slots[1], 0x240e0001u, 0, 0, 1, true, false, 7200, 14400);
    set_v6(&slots[3], 0x240e0003u, 0, 0, 3, true, false, 7200, 14400);
    assert(ipv6_select_best(slots, 6, 3, &is_global) == 3 && is_global);

    /* ULA + Link-Local only -> ULA wins, is_global=false */
    memset(slots, 0, sizeof(slots));
    set_v6(&slots[0], 0xfe800000u, 0, 0, 1, true, false, 0xffffffffu, 0xffffffffu);
    set_v6(&slots[1], 0xfd123456u, 0, 0, 1, true, false, 3600, 7200);
    assert(ipv6_select_best(slots, 6, -1, &is_global) == 1 && !is_global);

    /* Link-Local only -> slot 0, is_global=false */
    memset(slots, 0, sizeof(slots));
    set_v6(&slots[0], 0xfe800000u, 0, 0, 1, true, false, 0xffffffffu, 0xffffffffu);
    assert(ipv6_select_best(slots, 6, -1, &is_global) == 0 && !is_global);

    /* Unusable (unspecified / loopback / multicast / tentative) -> -1 */
    memset(slots, 0, sizeof(slots));
    set_v6(&slots[0], 0, 0, 0, 0, true, false, 100, 100);
    set_v6(&slots[1], 0, 0, 0, 1, true, false, 100, 100);
    set_v6(&slots[2], 0xff020000u, 0, 0, 1, true, false, 100, 100);
    set_v6(&slots[3], 0x240e0001u, 0, 0, 1, false, false, 100, 100);
    assert(ipv6_select_best(slots, 6, -1, &is_global) == -1 && !is_global);

    puts("PASS: exact configured mDNS name, DHCP address, HTTP/HTTPS, no downgrade, no IP loop, unrelated/proxy hosts, invalid address and bounded output; HTTPS entry, custom ports & IPv6 selection/redirect");
    return 0;
}
'''


def main():
    scratch = ROOT / '.tmp'
    scratch.mkdir(exist_ok=True)
    env = os.environ.copy()
    env.update(TMP=str(scratch), TEMP=str(scratch))
    with tempfile.TemporaryDirectory(prefix='panel-address-', dir=scratch) as tmp:
        p = Path(tmp)
        (p / 'test.c').write_text(HARNESS, encoding='utf-8')
        exe = p / 'test.exe'
        subprocess.run(['gcc', '-std=c11', '-O2', '-Wall', '-Wextra', '-Werror',
                        '-I', str(ROOT / 'firmware/main'), str(p / 'test.c'), '-o', str(exe)],
                       env=env, check=True)
        subprocess.run([str(exe)], check=True)


if __name__ == '__main__':
    main()
