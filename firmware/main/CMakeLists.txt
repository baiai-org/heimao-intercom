# The HTTPS certificate is generated per build, never committed.
# tools/gen_dev_cert.py runs automatically when either PEM file is missing.
idf_build_get_property(python PYTHON)
if(NOT EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/servercert.pem" OR NOT EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/serverkey.pem")
    execute_process(
        COMMAND "${python}" "${CMAKE_CURRENT_SOURCE_DIR}/../../tools/gen_dev_cert.py"
                --out "${CMAKE_CURRENT_SOURCE_DIR}"
        RESULT_VARIABLE cert_result
        OUTPUT_VARIABLE cert_output
        ERROR_VARIABLE cert_error)
    if(NOT cert_result EQUAL 0)
        message(FATAL_ERROR "Could not generate the HTTPS development certificate: ${cert_error}")
    endif()
endif()

idf_component_register(
    SRCS
        "main.c"
        "board_hw.c"
        "sa818.c"
        "sa818_cfg.c"
        "sa818_freq.c"
        "ptt.c"
        "tx_timeout.c"
        "rx_guard.c"
        "bridge_echo.c"
        "monitor_rx.c"
        "np_peer_store.c"
        "np_access.c"
        "bringup.c"
        "audio_i2s.c"
        "audio_codec.c"
        "eq6.c"
        "eq_presets.c"
        "voice.c"
        "speaker_diag.c"
        "adc_audio_clock.c"
        "voice_tail.c"
        "mp3.c"
        "ctcss.c"
        "channels.c"
        "channel_control.c"
        "net_wifi.c"
        "wifi_policy.c"
        "device_identity.c"
        "device_name.c"
        "peer_labels.c"
        "maintenance_policy.c"
        "maintenance_clock.c"
        "factory_reset.c"
        "device_maintenance.c"
        "maintenance_http.c"
        "release_manifest.c"
        "release_download.c"
        "release_update.c"
        "control_lease.c"
        "app_control.c"
        "net_http.c"
        "net_ports.c"
        "netcom.c"
        "net_endpoint.c"
        "audio_spectrum.c"
        "g711.c"
        "g722.c"     # ITU G.722 64 kbit/s, public domain (relay codec)
        "opus_link.c"   # Opus for the audio link (see opus_link.h)
        "opus_sweep.c"  # quality sweep across Opus configurations (opus_sweep.h)
        "netp2pnet.c"
        "netrelay.c"
        "bridge.c"   # analog <-> network bridge (NET-P2P / relay)
        "rf_denoise.c"
        "net_audio_denoise.c"
        "sdr.c"      # SDR: radio <-> browser web audio over /ws/sdr
        "frontpanel.c"  # front panel: 3 LEDs + PTT/function keys
        "radio_led.c"   # RF steady / real network voice 5 Hz activity
        "radio_activity.c" # compact read-only App activity snapshots
    INCLUDE_DIRS
        "."
    EMBED_TXTFILES
        "panel_index.html"
        "setup.html"
        "app_control.js"
        "device_name.js"
        "rx_guard.js"
        "bridge_echo.js"
        "maintenance.js"
        "release_update_public.pem"
        "rf_denoise.js"
        "audio_spectrum.js"
        "eq_presets.js"
        "speaker_debug.html"
        "servercert.pem"    # self-signed LAN cert: HTTPS page -> microphone
        "serverkey.pem"
    EMBED_FILES
        "brand_icon.png"
        "favicon.png"
    REQUIRES
        driver
        esp_adc
        esp_timer
        esp_psram
        esphome__micro-opus   # Opus codec (managed component)
        nvs_flash
        esp_partition
        spi_flash
        spiffs          # storage partition: custom end-of-transmission tones
        esp_driver_gpio
        esp_driver_uart
        esp_driver_i2c
        esp_driver_i2s
        esp_wifi
        esp_netif
        esp_event
        esp_http_client
        esp_http_server
        esp_https_server   # https://<ip>/ so browsers expose the microphone
        app_update      # esp_ota_ops: the panel's firmware upload (/api/ota)
        bootloader_support # verify running image length for full OTA readback
        esp_app_format  # esp_app_get_description(), for the build stamp in the log
        dns_server      # vendored captive-portal DNS redirect (see components/)
        mdns            # vendored mDNS responder -> http://orl.local/
        es8311          # vendored under firmware/components/es8311 (see PATCH.md)
        speexdsp        # fixed-point RF -> network denoise
        mqtt            # esp-mqtt client for the EMQX relay engine (netrelay.c)
        mbedtls         # HMAC-SHA256 PSK handshake in the NET-P2P engine (netp2pnet.c)
        lwip            # sockets + getaddrinfo for the NET-P2P engine (netp2pnet.c)
        json            # bounded app/provision/control JSON request bodies
)

# Keep the SDK reproducible and untouched: replace its single translation unit
# with a reviewed, hash-pinned build-local cleanup fix.
idf_component_get_property(https_lib esp_https_server COMPONENT_LIB)
idf_component_get_property(https_dir esp_https_server COMPONENT_DIR)
set(https_source "${https_dir}/src/https_server.c")
set(https_patch_tool "${CMAKE_CURRENT_SOURCE_DIR}/../../tools/patch_https_server.py")
set(https_patched "${CMAKE_BINARY_DIR}/heimao-patches/https_server.c")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${https_source}" "${https_patch_tool}")
execute_process(COMMAND "${python}" "${https_patch_tool}" --source "${https_source}" --output "${https_patched}"
                RESULT_VARIABLE https_patch_result ERROR_VARIABLE https_patch_error)
if(NOT https_patch_result EQUAL 0)
    message(FATAL_ERROR "HTTPS cleanup patch failed: ${https_patch_error}")
endif()
get_target_property(https_sources ${https_lib} SOURCES)
set(https_new_sources "")
set(https_replaced 0)
foreach(source IN LISTS https_sources)
    if(source MATCHES "(^|[/\\\\])https_server\\.c$")
        list(APPEND https_new_sources "${https_patched}")
        math(EXPR https_replaced "${https_replaced}+1")
    else()
        list(APPEND https_new_sources "${source}")
    endif()
endforeach()
if(NOT https_replaced EQUAL 1)
    message(FATAL_ERROR "HTTPS source substitution requires exactly one source")
endif()
set_property(TARGET ${https_lib} PROPERTY SOURCES "${https_new_sources}")

# Build-local ESP-IDF httpd_main.c fix: check httpd_sess_pending() before select()
# so coalesced TLS/WebSocket frames never sit stranded in mbedTLS's input buffer.
idf_component_get_property(httpd_lib esp_http_server COMPONENT_LIB)
idf_component_get_property(httpd_dir esp_http_server COMPONENT_DIR)
set(httpd_source "${httpd_dir}/src/httpd_main.c")
set(httpd_patch_tool "${CMAKE_CURRENT_SOURCE_DIR}/../../tools/patch_httpd_pending.py")
set(httpd_patched "${CMAKE_BINARY_DIR}/heimao-patches/httpd_main.c")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${httpd_source}" "${httpd_patch_tool}")
execute_process(COMMAND "${python}" "${httpd_patch_tool}" --source "${httpd_source}" --output "${httpd_patched}"
                RESULT_VARIABLE httpd_patch_result ERROR_VARIABLE httpd_patch_error)
if(NOT httpd_patch_result EQUAL 0)
    message(FATAL_ERROR "HTTPD pending-TLS patch failed: ${httpd_patch_error}")
endif()
get_target_property(httpd_sources ${httpd_lib} SOURCES)
set(httpd_new_sources "")
set(httpd_replaced 0)
foreach(source IN LISTS httpd_sources)
    if(source MATCHES "(^|[/\\\\])httpd_main\\.c$")
        list(APPEND httpd_new_sources "${httpd_patched}")
        math(EXPR httpd_replaced "${httpd_replaced}+1")
    else()
        list(APPEND httpd_new_sources "${source}")
    endif()
endforeach()
if(NOT httpd_replaced EQUAL 1)
    message(FATAL_ERROR "HTTPD source substitution requires exactly one source")
endif()
set_property(TARGET ${httpd_lib} PROPERTY SOURCES "${httpd_new_sources}")
target_include_directories(${httpd_lib} PRIVATE "${httpd_dir}/src")

option(HEIMAO_SDR_HTTP_TIMING "Record bounded HTTPS PCM timing for a lab build" OFF)
if(HEIMAO_SDR_HTTP_TIMING)
    target_compile_definitions(${https_lib} PRIVATE ORL_SDR_HTTP_TIMING)
    target_compile_definitions(${COMPONENT_LIB} PRIVATE ORL_SDR_HTTP_TIMING)
endif()

# Apply the exact ADC sample clock inside the driver's start sequence, before
# conversion is enabled, without modifying the SDK shared with the original.
target_link_options(${COMPONENT_LIB} INTERFACE
    "-Wl,--wrap=adc_hal_digi_controller_config")

set_source_files_properties(device_maintenance.c maintenance_http.c factory_reset.c peer_labels.c release_update.c
    PROPERTIES COMPILE_OPTIONS "-Werror=frame-larger-than=6144;-fstack-usage")

set_source_files_properties(audio_spectrum.c PROPERTIES
    COMPILE_OPTIONS "-O2")

# HTTP tasks have 10 KB stacks. Reserve at least 4 KB beyond each local frame
# for routing, TLS and newlib formatting, and retain compiler stack reports.
set_source_files_properties(net_http.c PROPERTIES
    COMPILE_OPTIONS "-Werror=frame-larger-than=6144;-fstack-usage")
set_source_files_properties(main.c netp2pnet.c netrelay.c voice.c voice_tail.c sa818_cfg.c ptt.c channel_control.c bridge.c bridge_echo.c rf_denoise.c net_audio_denoise.c PROPERTIES
    COMPILE_OPTIONS "-fstack-usage")
