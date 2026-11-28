"""Build-local ESP-IDF httpd_main.c pending-TLS fix. Never edits the shared SDK.

In ESP-IDF 5.4.1, httpd_server() blocks indefinitely in select() BEFORE checking
httpd_sess_pending(). When a client coalesces 2+ WebSocket frames into one TLS
record, httpd_sess_process() consumes only the first frame, leaving subsequent
decrypted frames stranded in mbedTLS's input buffer until the next TCP packet.
Checking httpd_sess_pending() prior to select() and using a zero timeout when
pending data exists drains coalesced TLS/WS frames immediately.
"""
import argparse
import hashlib
import json
from pathlib import Path

BASE_SHA256 = 'a16ef65069dda13889c67b922f25eb566573983d6c24f01c089a902d5fd26149'


def patched_source(raw):
    normalized = raw.replace(b'\r\n', b'\n')
    if hashlib.sha256(normalized).hexdigest() != BASE_SHA256:
        raise ValueError('Unsupported esp_http_server/src/httpd_main.c; review pending-TLS patch before changing SDK')
    text = normalized.decode('utf-8')
    helper_anchor = '// Called for each session from httpd_server\n'
    if text.count(helper_anchor) != 1:
        raise ValueError('Unexpected httpd_process_session anchor')
    helper_code = (
        '__attribute__((weak)) bool orl_httpd_defer_accept(httpd_handle_t handle)\n'
        '{\n'
        '    (void)handle;\n'
        '    return false;\n'
        '}\n\n'
        'typedef struct {\n'
        '    struct httpd_data *hd;\n'
        '    bool has_pending;\n'
        '} check_pending_context_t;\n\n'
        'static int httpd_check_session_pending(struct sock_db *session, void *context)\n'
        '{\n'
        '    check_pending_context_t *ctx = (check_pending_context_t *)context;\n'
        '    if (session && session->fd >= 0 && !session->for_async_req && httpd_sess_pending(ctx->hd, session)) {\n'
        '        ctx->has_pending = true;\n'
        '        return 0;\n'
        '    }\n'
        '    return 1;\n'
        '}\n\n'
    )
    text = text.replace(helper_anchor, helper_code + helper_anchor, 1)

    listen_line = '    if (hd->config.lru_purge_enable || httpd_is_sess_available(hd)) {'
    if text.count(listen_line) != 1:
        raise ValueError('Unexpected listen_fd check in httpd_server()')
    text = text.replace(
        listen_line,
        '    /* r11-143: Defer new TLS accepts while an active WSS TX stream owns the server. */\n'
        '    if (!orl_httpd_defer_accept((httpd_handle_t)hd) &&\n'
        '        (hd->config.lru_purge_enable || httpd_is_sess_available(hd))) {',
        1,
    )

    select_line = '    int active_cnt = select(maxfd + 1, &read_set, NULL, NULL, NULL);'
    if text.count(select_line) != 1:
        raise ValueError('Unexpected select() call in httpd_server()')
    replacement = (
        '    /* r11-139: Do not sleep in select() while mbedTLS already holds decrypted bytes. */\n'
        '    check_pending_context_t pend_ctx = { .hd = hd, .has_pending = false };\n'
        '    httpd_sess_enum(hd, httpd_check_session_pending, &pend_ctx);\n'
        '    struct timeval zero_tv = { .tv_sec = 0, .tv_usec = 0 };\n'
        '    int active_cnt = select(maxfd + 1, &read_set, NULL, NULL, pend_ctx.has_pending ? &zero_tv : NULL);'
    )
    text = text.replace(select_line, replacement, 1)
    return text.encode('utf-8')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    raw = args.source.read_bytes()
    patched = patched_source(raw)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    if not args.output.exists() or args.output.read_bytes() != patched:
        args.output.write_bytes(patched)
    args.output.with_suffix('.patch.json').write_text(json.dumps({
        'patch': 'httpd-select-pending-tls-r11-139',
        'sdk_source': str(args.source.resolve()),
        'sdk_sha256': hashlib.sha256(raw).hexdigest(),
        'generated_sha256': hashlib.sha256(patched).hexdigest(),
        'sdk_normalized_sha256': hashlib.sha256(raw.replace(b'\r\n', b'\n')).hexdigest(),
        'shared_sdk_modified': False,
    }, indent=2), encoding='utf-8')


if __name__ == '__main__':
    main()
