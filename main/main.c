/*
 * 3.98" four-colour e-paper bring-up / serial diagnostics on ESP32-C3.
 *
 * Power-on only initializes the panel and starts the serial console. No test
 * pattern or refresh is issued automatically. The console lets you trigger
 * any diagnostic step without reflashing:
 *
 *   1..4  solid white / black / yellow / red
 *   5     info page (colour bars, grid, orientation markers)
 *   6     horizontal colour bands
 *   7     8 px checkerboard
 *   8     stripe ruler, 24 px stripes with row labels
 *   9     vertical stripe ruler
 *   0     alternate info page
 *   A     band probe A: 48 px blocks inside rows 96..336
 *   B     band probe B: blank white page
 *   x     cycle data framing: chunk -> line -> byte -> continuous CS
 *   w     toggle the 0x83 full-panel window before each frame
 *   d     framebuffer + stage diagnostics
 *   h     framebuffer checksum and row samples
 *   rotation <0|90|180|270>  persist software UI rotation and redraw
 *   s     deep sleep the panel
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/time.h>

#include "driver/uart.h"
#include "driver/usb_serial_jtag.h"
#include "esp_chip_info.h"
#include "esp_flash.h"
#include "esp_crt_bundle.h"
#include "esp_event.h"
#include "esp_http_client.h"
#include "esp_netif.h"
#include "esp_log.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "esp_wifi.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "nvs_flash.h"

#include "epd_panel.h"
#include "test_patterns.h"
#include "app_state.h"
#include "refresh_policy.h"
#include "refresh_queue.h"
#include "nvs_store.h"
#include "photo_store.h"
#include "font_store.h"
#include "ntp_manager.h"
#include "ui_app.h"
#include "wifi_manager.h"
#include "wifi_scan.h"
#include "weather_client.h"
#include "ble_commands.h"
#include "ble_service.h"

static const char *TAG = "main";
static app_state_t s_app_state;
static wifi_manager_t s_wifi_manager;
static ntp_manager_t s_ntp_manager;
static ble_commands_t s_ble_commands;
static weather_client_t s_weather_client;
static weather_credentials_t s_weather_credentials;
static refresh_queue_t *s_refresh_queue;
static QueueHandle_t s_ble_frame_queue;
static QueueHandle_t s_weather_request_queue;
static bool s_wifi_started;
static TaskHandle_t s_weather_task_handle;
static SemaphoreHandle_t s_display_mutex;
static SemaphoreHandle_t s_config_mutex;
static TaskHandle_t s_network_task;
static bool s_sntp_restart_pending;
static bool s_usb_console_input;

typedef struct {
    uint8_t type;
    uint16_t sequence;
    uint16_t payload_len;
    uint8_t payload[BLE_PROTO_MAX_PAYLOAD];
} ble_queued_frame_t;

/* BLE writes can carry a full photo chunk.  Keep the command task's working
 * buffers out of its call stack: the command path also uses NVS and upload
 * helpers with non-trivial call frames, so putting these objects on a 3 KB
 * task stack leaves too little guard margin.  This workspace is owned by the
 * single ble_commands task and is never accessed from the GATT callback. */
typedef struct {
    ble_queued_frame_t queued;
    ble_command_reply_t reply;
    uint8_t response_payload[BLE_COMMAND_RESPONSE_DATA_MAX + 1u];
    uint8_t encoded[BLE_COMMAND_ENCODED_RESPONSE_MAX];
} ble_command_workspace_t;

static ble_command_workspace_t s_ble_command_workspace;
static ble_queued_frame_t s_ble_rx_workspace;

typedef struct {
    uint8_t body[2048];
    size_t length;
    bool too_large;
} weather_http_body_t;

static esp_err_t network_init(void);
static void refresh_task(void *arg);
static void ntp_monitor_task(void *arg);
static bool submit_refresh(uint32_t reason, bool force);
static void ble_config_changed(void *ctx, uint8_t command);
static void ble_rx_enqueue_frame(const ble_frame_view_t *frame, void *ctx);
static void ble_command_task(void *arg);
static void weather_task(void *arg);
static bool start_weather_task(void);
static int weather_request_enqueue(void *ctx);
static ble_command_result_t ble_set_weather_credentials(void *ctx, const weather_credentials_t *credentials);
static int ble_runtime_info(void *ctx, ble_runtime_info_t *info);
static int ble_request_refresh(void *ctx, uint32_t reason, bool force);
static int ble_apply_wifi_credentials(void *ctx);
static ble_command_result_t ble_start_wifi_scan(uint16_t *id);
static ble_command_result_t ble_read_wifi_scan(uint16_t id, uint8_t offset, wifi_scan_page_t *page);
static esp_err_t weather_http_event(esp_http_client_event_t *event);

static bool app_config_lock(void *ctx)
{
    SemaphoreHandle_t mutex = (SemaphoreHandle_t)ctx;
    return mutex && xSemaphoreTake(mutex, portMAX_DELAY) == pdTRUE;
}

static void app_config_unlock(void *ctx)
{
    SemaphoreHandle_t mutex = (SemaphoreHandle_t)ctx;
    if (mutex) xSemaphoreGive(mutex);
}

static bool handle_console_command(const char *command, size_t length)
{
    (void)length;
    if (strncmp(command, "rotation ", 9) != 0) {
        return false;
    }
    const long degrees = strtol(command + 9, NULL, 10);
    if (degrees != 0 && degrees != 90 && degrees != 180 && degrees != 270) {
        ESP_LOGW(TAG, "rotation must be 0, 90, 180 or 270 degrees");
        return true;
    }
    if (!app_config_lock(s_config_mutex)) {
        ESP_LOGW(TAG, "configuration lock unavailable");
        return true;
    }
    s_app_state.config.rotation = (uint8_t)(degrees / 90);
    const esp_err_t save_err = nvs_store_save(&s_app_state.config);
    app_config_unlock(s_config_mutex);
    if (save_err != ESP_OK) {
        ESP_LOGW(TAG, "could not persist rotation=%ld", degrees);
    }
    ESP_LOGI(TAG, "manual UI rotation set to %ld degrees; redraw queued", degrees);
    submit_refresh(REFRESH_REASON_CONFIG_CHANGE, true);
    return true;
}

#define CONSOLE_UART    UART_NUM_0
#define CONSOLE_BAUD    115200

static void banner(void)
{
    esp_chip_info_t chip;
    esp_chip_info(&chip);
    uint32_t flash_size = 0;
    esp_flash_get_size(NULL, &flash_size);

    ESP_LOGI(TAG, "==================================================");
    ESP_LOGI(TAG, " 3.98in 4-colour e-paper bring-up (JD79665)");
    ESP_LOGI(TAG, " chip    : ESP32-C3 rev %d, %d core(s)", chip.revision, chip.cores);
    ESP_LOGI(TAG, " flash   : %" PRIu32 " MB", flash_size / (1024 * 1024));
    ESP_LOGI(TAG, " panel   : controller %dx%d, image %dx%d, 4 colours, 2bpp",
             EPD_PHYS_WIDTH, EPD_PHYS_HEIGHT, EPD_WIDTH, EPD_HEIGHT);
    ESP_LOGI(TAG, " pins    : DIN=IO%d SCK=IO%d CS=IO%d DC=IO%d RST=IO%d BUSY=IO%d",
             PIN_EPD_DIN, PIN_EPD_SCK, PIN_EPD_CS, PIN_EPD_DC, PIN_EPD_RST,
             PIN_EPD_BUSY);
    ESP_LOGI(TAG, " ref     : github.com/krstc/openepaperlinkforCN "
                  "(EPD_3in98g / JD79665)");
    ESP_LOGI(TAG, "==================================================");
}

static void console_task(void *arg)
{
    (void)arg;
    static char line[64];
    size_t len = 0;
    uint8_t buf[32];

    while (1) {
        int n = s_usb_console_input
                    ? usb_serial_jtag_read_bytes(buf, sizeof(buf),
                                                 pdMS_TO_TICKS(100))
                    : uart_read_bytes(CONSOLE_UART, buf, sizeof(buf),
                                      pdMS_TO_TICKS(100));
        for (int i = 0; i < n; i++) {
            char c = (char)buf[i];
            if (c == '\r' || c == '\n') {
                if (len == 0) {
                    continue;
                }
                line[len] = '\0';
                if (!handle_console_command(line, len)) {
                    if (s_display_mutex) xSemaphoreTake(s_display_mutex, portMAX_DELAY);
                    const bool handled = test_console_command(line, len);
                    if (s_display_mutex) xSemaphoreGive(s_display_mutex);
                    if (!handled) ESP_LOGW(TAG, "unknown command '%s'", line);
                }
                len = 0;
                continue;
            }
            /* Keep spaces inside a command so arguments such as
             * "rotation 90" and "clock 1000000" reach their parser. */
            if (c == ' ' && len == 0) {
                continue;
            }
            if (len + 1 < sizeof(line)) {
                line[len++] = c;
            } else {
                len = 0; /* overlong token: drop it */
            }
        }
    }
}

void app_main(void)
{
    /* ESP-IDF v6 no longer installs a UART driver for the console, but
     * uart_read_bytes() needs one. Without this the console task spins on
     * "uart driver error" and floods the log. */
    const uart_config_t console_cfg = {
        .baud_rate = CONSOLE_BAUD,
        .data_bits = UART_DATA_8_BITS,
        .parity = UART_PARITY_DISABLE,
        .stop_bits = UART_STOP_BITS_1,
        .flow_ctrl = UART_HW_FLOWCTRL_DISABLE,
        .source_clk = UART_SCLK_DEFAULT,
    };
    ESP_ERROR_CHECK(uart_driver_install(CONSOLE_UART, 1024, 0, 0, NULL, 0));
    ESP_ERROR_CHECK(uart_param_config(CONSOLE_UART, &console_cfg));
    ESP_ERROR_CHECK(uart_set_pin(CONSOLE_UART, UART_PIN_NO_CHANGE,
                                 UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE,
                                 UART_PIN_NO_CHANGE));

    /* The board is normally connected through the ESP32-C3 USB
     * Serial/JTAG bridge.  UART0 remains a fallback for an external USB-UART,
     * but UART0 does not receive bytes sent to COM19 on this board. */
    usb_serial_jtag_driver_config_t usb_cfg =
        USB_SERIAL_JTAG_DRIVER_CONFIG_DEFAULT();
    if (usb_serial_jtag_is_driver_installed() ||
        usb_serial_jtag_driver_install(&usb_cfg) == ESP_OK) {
        s_usb_console_input = true;
        ESP_LOGI(TAG, "serial diagnostics input: USB Serial/JTAG");
    } else {
        ESP_LOGI(TAG, "serial diagnostics input: UART0");
    }

    esp_err_t err = nvs_flash_init();
    if (err == ESP_ERR_NVS_NO_FREE_PAGES || err == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        err = nvs_flash_init();
    }
    ESP_ERROR_CHECK(err);

    err = photo_store_init();
    if (err != ESP_OK) {
        ESP_LOGW(TAG, "photo store unavailable: %s", esp_err_to_name(err));
    }

    /* Flash font is optional: a missing/corrupt library only degrades missing
     * glyphs to blanks and never blocks boot. */
    font_store_init();

    /* Load persistent configuration before starting the diagnostic console. */
    app_state_init(&s_app_state, 0);
    (void)nvs_store_load(&s_app_state.config);
    weather_client_init(&s_weather_client,
                        s_app_state.config.latitude_e7,
                        s_app_state.config.longitude_e7);
    if (nvs_store_load_weather(&s_weather_credentials) != ESP_OK) {
        s_weather_credentials = (weather_credentials_t){0};
    }
    s_config_mutex = xSemaphoreCreateMutex();
    ble_commands_init(&s_ble_commands, &s_app_state.config, nvs_store_save,
                      app_config_lock, app_config_unlock,
                      ble_config_changed, s_config_mutex);
    const ble_commands_ops_t ble_ops = {
        .get_runtime_info = ble_runtime_info,
        .request_refresh = ble_request_refresh,
        .apply_wifi_credentials = ble_apply_wifi_credentials,
        .request_weather_refresh = weather_request_enqueue,
        .set_weather_credentials = ble_set_weather_credentials,
        .start_wifi_scan = ble_start_wifi_scan,
        .read_wifi_scan = ble_read_wifi_scan,
    };
    ble_commands_set_ops(&s_ble_commands, &ble_ops);
    (void)app_state_set_refresh_interval(&s_app_state,
                                         s_app_state.config.auto_refresh_interval_sec);
    ESP_LOGI(TAG, "app defaults: mode=%u rotation=%u auto_refresh=%" PRIu32
             " sec, Wi-Fi max TX requested=%d qdBm effective=%d qdBm",
             s_app_state.config.home_mode, s_app_state.config.rotation,
             s_app_state.config.auto_refresh_interval_sec,
             WIFI_MANAGER_MAX_TX_POWER_QDBM,
             wifi_manager_effective_tx_power_qdbm());
    ntp_manager_init(&s_ntp_manager, s_app_state.config.timezone);
    strlcpy(s_app_state.config.timezone, s_ntp_manager.timezone,
            sizeof(s_app_state.config.timezone));
    uint64_t saved_time;
    const esp_err_t time_err = nvs_store_load_time(&saved_time);
    if (time_err == ESP_OK && ntp_manager_restore_time(saved_time)) {
        ESP_LOGI(TAG, "restored local clock from Flash (UTC %" PRIu64 ")", saved_time);
    } else if (time_err != ESP_OK && time_err != ESP_ERR_NVS_NOT_FOUND) {
        ESP_LOGW(TAG, "clock checkpoint unavailable: %s", esp_err_to_name(time_err));
    }

    s_refresh_queue = refresh_queue_create();
    if (!s_refresh_queue) {
        ESP_LOGE(TAG, "refresh queue allocation failed");
        xTaskCreate(console_task, "console", 4096, NULL, 5, NULL);
        return;
    }
    s_ble_frame_queue = xQueueCreate(4, sizeof(ble_queued_frame_t));
    s_weather_request_queue = xQueueCreate(1, sizeof(uint8_t));
    if (!s_ble_frame_queue || !s_weather_request_queue) {
        ESP_LOGE(TAG, "BLE/weather work queue allocation failed");
        xTaskCreate(console_task, "console", 4096, NULL, 5, NULL);
        return;
    }
    s_display_mutex = xSemaphoreCreateMutex();
    if (!s_display_mutex) {
        ESP_LOGE(TAG, "display mutex allocation failed");
        xTaskCreate(console_task, "console", 4096, NULL, 5, NULL);
        return;
    }
    /* Bring up BLE before allocating the large EPD framebuffer.  NimBLE and
     * the controller require internal DRAM; allocating the 106 KB panel
     * buffer first can make VHCI buffer creation fail on the C3.  The BLE
     * service is self-contained and has already got its RX queue above, so
     * starting it synchronously here also gives us a deterministic failure
     * point before any panel task is launched. */
    const int ble_result = ble_service_start(ble_rx_enqueue_frame, NULL);
    if (ble_result != 0) {
        ESP_LOGE(TAG, "BLE service start failed: %d (BLE disabled)", ble_result);
    }

    banner();

    err = epd_bus_init();
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "SPI/GPIO bring-up failed: %s", esp_err_to_name(err));
        test_report();
        return;
    }

    err = epd_fb_alloc();
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "framebuffer allocation failed: %s", esp_err_to_name(err));
        test_report();
        return;
    }

    /* Wi-Fi owns substantially more internal RAM than the idle network
     * manager. Start it after the EPD chunks have been reserved to keep the
     * display framebuffer available while BLE provisioning remains active. */
    err = network_init();
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "network initialization failed: %s", esp_err_to_name(err));
    }

    err = epd_init();
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "panel init failed: %s", esp_err_to_name(err));
        test_report();
        ESP_LOGE(TAG, "the SPI bus is up and the framebuffer exists, so this is "
                      "a panel/PCB side problem, not a software one");
        xTaskCreate(console_task, "console", 4096, NULL, 5, NULL);
        return;
    }

    /* Keep the low-level diagnostic controls available, but do not run any
     * panel self-test automatically at boot. */
    epd_set_frame_mode(EPD_FRAME_SWEEP);
    epd_set_rowmap(EPD_MAP_LINEAR);
    epd_set_column_major(false);
    epd_set_init_variant(false);
    epd_set_x_offset(0);
    epd_set_partial_window_mode(true);
    epd_set_data_stop(true);
    epd_set_xfer_mode(EPD_XFER_CHUNK);
    epd_set_physical_frame(true);

    ui_app_init();

    ESP_LOGI(TAG, "heap before background tasks: %u bytes",
             (unsigned)esp_get_free_heap_size());
    /* Panel transfers contain long CPU-bound stages. Run at idle priority so
     * the CPU0 idle task still gets watchdog-reset time slices throughout a
     * refresh. All initial and subsequent frames use this one serialized path. */
    const BaseType_t refresh_created = xTaskCreate(refresh_task, "epd_refresh", 3072, NULL, 0, NULL);
    const BaseType_t ntp_created = xTaskCreate(ntp_monitor_task, "ntp_monitor", 3072, NULL, 4,
                                             &s_network_task);
    /* Large protocol buffers live in s_ble_command_workspace.  The remaining
     * command path is small enough for 2 KiB words (8 KiB on ESP32-C3), which
     * keeps this task within the tight heap budget alongside the EPD worker. */
    const BaseType_t ble_created = xTaskCreate(ble_command_task, "ble_commands", 2048, NULL, 4, NULL);
    if (refresh_created != pdPASS || ntp_created != pdPASS || ble_created != pdPASS) {
        ESP_LOGE(TAG, "background task creation failed (refresh=%d ntp=%d ble=%d, heap=%u)",
                 (int)refresh_created, (int)ntp_created, (int)ble_created,
                 (unsigned)esp_get_free_heap_size());
        ESP_LOGE(TAG, "background task creation failed");
        xTaskCreate(console_task, "console", 4096, NULL, 5, NULL);
        return;
    }
    submit_refresh(REFRESH_REASON_BOOT, true);
    xTaskCreate(console_task, "console", 4096, NULL, 5, NULL);
}

static bool submit_refresh(uint32_t reason, bool force)
{
    if (!s_refresh_queue) return false;
    const refresh_queue_item_t item = {
        .reason_mask = reason,
        .force = force,
        .requested_ms = (uint64_t)(esp_timer_get_time() / 1000),
    };
    if (!refresh_queue_submit(s_refresh_queue, &item)) {
        ESP_LOGW(TAG, "invalid refresh request (reason=0x%" PRIx32 ")", reason);
        return false;
    }
    return true;
}

static void ble_config_changed(void *ctx, uint8_t command)
{
    nvs_store_config_t config;
    if (!app_config_lock(ctx)) return;
    config = s_app_state.config;
    if (command == BLE_CMD_SET_LOCATION) {
        weather_client_set_location(&s_weather_client, config.latitude_e7, config.longitude_e7);
    }
    app_config_unlock(ctx);
    if (command == BLE_CMD_SET_TIMEZONE) {
        (void)ntp_manager_set_timezone(&s_ntp_manager, config.timezone);
    }
    if (command == BLE_CMD_SET_CLOCK_PAGE_REFRESH && config.home_mode != UI_MODE_CLOCK) return;
    if (config.home_mode == UI_MODE_CLOCK && command != BLE_CMD_SET_MODE &&
        command != BLE_CMD_SET_ROTATION && command != BLE_CMD_SET_TIMEZONE &&
        command != BLE_CMD_SET_CLOCK_PAGE_REFRESH) return;
    uint32_t reason = REFRESH_REASON_CONFIG_CHANGE;
    if (command == BLE_CMD_SET_MODE) {
        reason = REFRESH_REASON_MODE_CHANGE;
    } else if (command == BLE_CMD_PHOTO_END) {
        reason = REFRESH_REASON_PHOTO_UPLOAD;
    } else if (config.home_mode == UI_MODE_PHOTO && command != BLE_CMD_SET_ROTATION &&
               command != BLE_CMD_NEXT_PHOTO && command != BLE_CMD_SET_DISPLAY_EXPERIMENTS) {
        return;
    }
    submit_refresh(reason, true);
}

static void ble_rx_enqueue_frame(const ble_frame_view_t *frame, void *ctx)
{
    (void)ctx;
    if (!frame || !s_ble_frame_queue ||
        frame->payload_len > BLE_PROTO_MAX_PAYLOAD) {
        return;
    }
    /* NimBLE invokes this callback from its host task.  Keep the 1 KiB
     * payload staging object out of that task's stack as well; xQueueSend
     * copies it before this callback returns. */
    ble_queued_frame_t *queued = &s_ble_rx_workspace;
    *queued = (ble_queued_frame_t){
        .type = frame->type,
        .sequence = frame->sequence,
        .payload_len = frame->payload_len,
    };
    if (frame->payload_len) {
        memcpy(queued->payload, frame->payload, frame->payload_len);
    }
    if (xQueueSend(s_ble_frame_queue, queued, 0) != pdTRUE) {
        ESP_LOGW(TAG, "BLE command queue full; dropped type=0x%02x seq=%u",
                 frame->type, frame->sequence);
    }
}

static void ble_command_task(void *arg)
{
    (void)arg;
    ble_command_workspace_t *workspace = &s_ble_command_workspace;
    for (;;) {
        if (xQueueReceive(s_ble_frame_queue, &workspace->queued, portMAX_DELAY) != pdTRUE) {
            continue;
        }
        const ble_frame_view_t request = {
            .version = BLE_PROTO_VERSION,
            .type = workspace->queued.type,
            .sequence = workspace->queued.sequence,
            .payload_len = workspace->queued.payload_len,
            .payload = workspace->queued.payload,
        };
        memset(&workspace->reply, 0, sizeof(workspace->reply));
        const ble_command_result_t command_status = ble_commands_process_ex(
            &s_ble_commands, &request, &workspace->reply);

        workspace->response_payload[0] = (uint8_t)command_status;
        if (workspace->reply.length) {
            memcpy(workspace->response_payload + 1, workspace->reply.data,
                   workspace->reply.length);
        }
        const ble_frame_view_t response = {
            .version = BLE_PROTO_VERSION,
            .type = (uint8_t)(0x80u | workspace->queued.type),
            .sequence = workspace->queued.sequence,
            .payload_len = (uint16_t)(workspace->reply.length + 1u),
            .payload = workspace->response_payload,
        };
        size_t encoded_len = 0;
        if (ble_proto_encode(&response, workspace->encoded,
                             sizeof(workspace->encoded), &encoded_len) ==
            BLE_PROTO_OK) {
            const int notify_err = ble_service_notify(workspace->encoded, encoded_len);
            if (notify_err != 0) {
                ESP_LOGD(TAG, "BLE response not delivered (type=0x%02x seq=%u err=%d)",
                         workspace->queued.type, workspace->queued.sequence, notify_err);
            }
        }
        const UBaseType_t stack_free = uxTaskGetStackHighWaterMark(NULL);
        if (stack_free < 256u) {
            ESP_LOGW(TAG, "BLE command task stack low: %u words free",
                     (unsigned)stack_free);
        }
    }
}

static int ble_runtime_info(void *ctx, ble_runtime_info_t *info)
{
    (void)ctx;
    if (!info) return -1;
    if (!app_config_lock(s_config_mutex)) return -1;
    const bool wifi_credentials_present =
        wifi_manager_has_credentials(&s_app_state.config);
    const weather_data_t weather = s_weather_client.last;
    const bool wifi_connected = s_app_state.wifi_connected;
    const bool ntp_synced = s_app_state.ntp_synced;
    app_config_unlock(s_config_mutex);
    bool refresh_busy, refresh_failed;
    refresh_queue_status(s_refresh_queue, &refresh_busy, &refresh_failed);
    *info = (ble_runtime_info_t){
        .wifi_connected = wifi_connected,
        .wifi_credentials_present = wifi_credentials_present,
        .refresh_status_supported = true,
        .refresh_busy = refresh_busy,
        .refresh_failed = refresh_failed,
        .ntp_synced = ntp_synced,
        .weather_valid = weather.valid,
        .weather_stale = weather.stale,
        .wifi_tx_power_qdbm = wifi_manager_effective_tx_power_qdbm(),
        .ble_tx_power_dbm = 6,
        .weather_temperature_c10 = weather.temperature_c10,
        .weather_updated_unix = weather.updated_unix,
    };
    return 0;
}

static int ble_request_refresh(void *ctx, uint32_t reason, bool force)
{
    (void)ctx;
    return submit_refresh(reason, force) ? 0 : -1;
}

static int ble_apply_wifi_credentials(void *ctx)
{
    (void)ctx;
    if (!s_wifi_started) return -1;
    if (!app_config_lock(s_config_mutex)) return -1;
    wifi_manager_credentials_changed(&s_wifi_manager);
    s_app_state.wifi_connected = false;
    s_sntp_restart_pending = false;
    app_config_unlock(s_config_mutex);
    if (s_network_task) xTaskNotifyGive(s_network_task);
    return 0;
}

static ble_command_result_t ble_start_wifi_scan(uint16_t *id)
{
    if (!s_wifi_started) return BLE_COMMAND_STATE_ERROR;
    if (!app_config_lock(s_config_mutex)) return BLE_COMMAND_STATE_ERROR;
    const esp_err_t err = wifi_scan_start(id);
    app_config_unlock(s_config_mutex);
    if (err == ESP_ERR_WIFI_STATE) return BLE_COMMAND_BUSY;
    if (err == ESP_OK) return BLE_COMMAND_OK;
    ESP_LOGW(TAG, "could not start Wi-Fi scan: %s", esp_err_to_name(err));
    return BLE_COMMAND_STATE_ERROR;
}

static ble_command_result_t ble_read_wifi_scan(uint16_t id, uint8_t offset, wifi_scan_page_t *page)
{
    const esp_err_t err = wifi_scan_read(id, offset, page);
    if (err == ESP_OK) return BLE_COMMAND_OK;
    return err == ESP_ERR_INVALID_ARG ? BLE_COMMAND_INVALID : BLE_COMMAND_STATE_ERROR;
}

static int weather_request_enqueue(void *ctx)
{
    (void)ctx;
    if (!s_weather_request_queue) return -1;
    const uint8_t request = 1;
    return xQueueOverwrite(s_weather_request_queue, &request) == pdTRUE ? 0 : -1;
}

static ble_command_result_t ble_set_weather_credentials(void *ctx, const weather_credentials_t *credentials)
{
    if (!app_config_lock(ctx)) return BLE_COMMAND_STATE_ERROR;
    const esp_err_t err = nvs_store_save_weather(credentials);
    if (err == ESP_OK) {
        s_weather_credentials = *credentials;
        s_weather_client.last_failure_unix = 0;
        if (!credentials->host[0]) s_weather_client.last = (weather_data_t){0};
    }
    app_config_unlock(ctx);
    if (err != ESP_OK) return BLE_COMMAND_STORAGE_ERROR;
    if (credentials->host[0]) (void)weather_request_enqueue(ctx);
    else submit_refresh(REFRESH_REASON_WEATHER, true);
    return BLE_COMMAND_OK;
}

static bool display_refresh_superseded(void)
{
    return refresh_queue_superseded(s_refresh_queue);
}

static int local_day(time_t unix_time)
{
    struct tm wall_time;
    return unix_time >= NTP_MIN_VALID_UNIX && localtime_r(&unix_time, &wall_time)
        ? wall_time.tm_year * 366 + wall_time.tm_yday : 0;
}

static void refresh_task(void *arg)
{
    (void)arg;
    uint64_t last_success_ms = 0;
    uint64_t deferred_weather_ms = 0;
    bool partial_paused = false;
    int last_full_day = 0;
    refresh_queue_item_t item;
    while (true) {
        if (!refresh_queue_receive(s_refresh_queue, &item, 1000)) {
            if (deferred_weather_ms && (uint64_t)(esp_timer_get_time() / 1000) >= deferred_weather_ms) {
                deferred_weather_ms = 0;
                submit_refresh(REFRESH_REASON_WEATHER, false);
            }
            continue;
        }
        xSemaphoreTake(s_display_mutex, portMAX_DELAY);
        refresh_queue_item_t pending;
        if (refresh_queue_receive(s_refresh_queue, &pending, 0)) {
            item.reason_mask |= pending.reason_mask;
            item.force |= pending.force;
            if (pending.requested_ms < item.requested_ms) item.requested_ms = pending.requested_ms;
        }
        nvs_store_config_t ui_config;
        weather_data_t weather = {0};
        bool weather_configured = false;
        bool wifi_connected = false, ntp_synced = false;
        if (app_config_lock(s_config_mutex)) {
            ui_config = s_app_state.config;
            weather = s_weather_client.last;
            weather_configured = s_weather_credentials.host[0] &&
                (ui_config.latitude_e7 || ui_config.longitude_e7);
            wifi_connected = s_app_state.wifi_connected;
            ntp_synced = s_app_state.ntp_synced;
            app_config_unlock(s_config_mutex);
        } else {
            nvs_store_config_defaults(&ui_config);
        }
        const uint64_t now_ms = (uint64_t)(esp_timer_get_time() / 1000);
        const bool clock_page = ui_config.home_mode == UI_MODE_CLOCK;
        if (clock_page && (item.reason_mask & REFRESH_REASON_WEATHER)) {
            item.reason_mask &= ~REFRESH_REASON_WEATHER;
            if (item.reason_mask == REFRESH_REASON_CLOCK_TICK) item.force = false;
        }
        const bool clock_tick_only = item.reason_mask == REFRESH_REASON_CLOCK_TICK;
        const bool clock_mode = nvs_store_shows_clock(&ui_config);
        const bool fast_clock = clock_page ? ui_config.fast_clock_page : ui_config.fast_calendar_clock;
        const int wall_day = local_day(time(NULL));
        const bool day_changed = ui_config.home_mode != UI_MODE_PHOTO &&
                                 wall_day && last_full_day != wall_day;
        const bool partial_clock = clock_tick_only && clock_mode && fast_clock &&
                                   !day_changed && !partial_paused;
        const uint32_t network_reasons = REFRESH_REASON_NTP_SYNC | REFRESH_REASON_WEATHER;
        const bool photo_network_update = ui_config.home_mode == UI_MODE_PHOTO &&
            (item.reason_mask & ~network_reasons) == 0;
        const uint64_t next_automatic_ms = last_success_ms + 1000ull * ui_config.auto_refresh_interval_sec;
        const bool automatic_cooldown = !item.force && last_success_ms != 0 && now_ms < next_automatic_ms;
        const bool skip_clock = clock_tick_only &&
            (!clock_mode || (!clock_page && fast_clock && partial_paused && !day_changed));
        if (!item.reason_mask || skip_clock ||
            (!partial_clock && !day_changed && (photo_network_update || automatic_cooldown))) {
            if (!photo_network_update && (item.reason_mask & REFRESH_REASON_WEATHER)) {
                deferred_weather_ms = next_automatic_ms;
            }
            xSemaphoreGive(s_display_mutex);
            refresh_queue_finish(s_refresh_queue, false, false);
            continue;
        }
        ui_app_state_t ui_state = {
            .mode = (ui_mode_t)ui_config.home_mode,
            .photo_slot = ui_config.current_photo_slot,
            .rotation = ui_config.rotation,
            .wifi_connected = wifi_connected,
            .ntp_synced = ntp_synced,
            .weather_stale = weather.stale,
            .weather_configured = weather_configured,
            .temperature_c10 = weather.temperature_c10,
            .weather_condition = weather.condition,
            .clock_enabled = ui_config.clock_enabled,
            .clock_seconds = ui_config.clock_seconds,
            .experimental_color_gray = ui_config.experimental_color_gray,
            .fast_calendar_clock = ui_config.fast_calendar_clock,
        };
        if (weather.valid) {
            strlcpy(ui_state.weather_summary, weather.summary,
                    sizeof(ui_state.weather_summary));
        }
        strlcpy(ui_state.today_plan, ui_config.today_plan,
                sizeof(ui_state.today_plan));
        const uint64_t started_ms = (uint64_t)(esp_timer_get_time() / 1000);
        if (!partial_clock) {
            refresh_queue_begin_full(s_refresh_queue);
            ESP_LOGI(TAG, "EPD start: reasons=0x%" PRIx32 " mode=%u slot=%u queue=%" PRIu64 " ms",
                     item.reason_mask, (unsigned)ui_state.mode, (unsigned)ui_state.photo_slot + 1u,
                     started_ms - item.requested_ms);
        }
        ui_app_set_state(&ui_state);
        const esp_err_t result = partial_clock ? ui_app_refresh_clock() :
            ui_app_render(display_refresh_superseded);
        xSemaphoreGive(s_display_mutex);
        const uint64_t ended_ms = (uint64_t)(esp_timer_get_time() / 1000);
        const bool superseded = result == ESP_ERR_NOT_FINISHED;
        refresh_queue_finish(s_refresh_queue, !superseded, result == ESP_OK);
        if (superseded) {
            ESP_LOGI(TAG, "EPD superseded after %" PRIu64 " ms", ended_ms - started_ms);
        } else if (result == ESP_OK) {
            if (!partial_clock) {
                last_success_ms = ended_ms;
                last_full_day = wall_day;
                deferred_weather_ms = 0;
                partial_paused = false;
                ESP_LOGI(TAG, "EPD done: total=%" PRIu64 " ms", ended_ms - started_ms);
            }
        } else {
            if (clock_tick_only && fast_clock) partial_paused = true;
            ESP_LOGE(TAG, "queued EPD refresh failed: %s", esp_err_to_name(result));
        }
    }
}

static void network_event_handler(void *arg, esp_event_base_t event_base,
                                  int32_t event_id, void *event_data)
{
    (void)arg;
    if (event_base == WIFI_EVENT && event_id == WIFI_EVENT_SCAN_DONE) {
        const wifi_event_sta_scan_done_t *done = event_data;
        wifi_scan_complete(done ? done->status : 1);
        if (s_network_task) xTaskNotifyGive(s_network_task);
        return;
    }
    const bool disconnected = event_base == WIFI_EVENT && event_id == WIFI_EVENT_STA_DISCONNECTED;
    const bool got_ip = event_base == IP_EVENT && event_id == IP_EVENT_STA_GOT_IP;
    const bool lost_ip = event_base == IP_EVENT && event_id == IP_EVENT_STA_LOST_IP;
    if ((!disconnected && !got_ip && !lost_ip) || !app_config_lock(s_config_mutex)) return;

    const uint64_t now_ms = (uint64_t)(esp_timer_get_time() / 1000);
    if (disconnected) {
        wifi_manager_disconnected(&s_wifi_manager, now_ms);
        const wifi_event_sta_disconnected_t *data = event_data;
        ESP_LOGI(TAG, "Wi-Fi disconnected (reason=%u), retry delay=%" PRIu64 " ms",
                 data ? (unsigned)data->reason : 0,
                 s_wifi_manager.action_at_ms > now_ms ? s_wifi_manager.action_at_ms - now_ms : 0);
    } else if (lost_ip) {
        wifi_manager_lost_ip(&s_wifi_manager, now_ms);
    }
    s_app_state.wifi_connected = got_ip && wifi_manager_got_ip(&s_wifi_manager);
    s_sntp_restart_pending = s_app_state.wifi_connected;
    app_config_unlock(s_config_mutex);
    if (s_network_task) xTaskNotifyGive(s_network_task);
}

static void service_wifi(uint64_t now_ms)
{
    static uint64_t sntp_retry_at_ms;
    if (!s_wifi_started || !app_config_lock(s_config_mutex)) return;
    wifi_manager_poll(&s_wifi_manager, &s_app_state.config, now_ms, wifi_scan_active());
    const bool start_sntp = s_app_state.wifi_connected && (s_sntp_restart_pending ||
                           (sntp_retry_at_ms && now_ms >= sntp_retry_at_ms));
    if (start_sntp) s_sntp_restart_pending = false;
    app_config_unlock(s_config_mutex);
    if (!start_sntp) return;

    ESP_LOGI(TAG, "Wi-Fi has IP; requesting SNTP sync");
    if (ntp_manager_start(&s_ntp_manager) == 0) {
        sntp_retry_at_ms = 0;
    } else {
        ESP_LOGW(TAG, "SNTP start failed; retrying in 30 seconds");
        sntp_retry_at_ms = now_ms + 30000u;
    }
    if (!start_weather_task()) ESP_LOGW(TAG, "weather task deferred: insufficient heap");
}

static void ntp_monitor_task(void *arg)
{
    (void)arg;
    const uint64_t checkpoint_interval_ms = 30u * 60u * 1000u;
    uint64_t checkpoint_at_ms = (uint64_t)(esp_timer_get_time() / 1000) + checkpoint_interval_ms;
    int64_t previous_wall_us = 0, previous_mono_us = 0;
    time_t last_tick = -1;
    int previous_day = 0;
    while (true) {
        service_wifi((uint64_t)(esp_timer_get_time() / 1000));
        const bool synced = ntp_manager_take_sync(&s_ntp_manager);
        bool first_sync = false, show_clock = false, seconds = false, show_date = false;
        if (app_config_lock(s_config_mutex)) {
            const nvs_store_config_t *config = &s_app_state.config;
            first_sync = synced && !s_app_state.ntp_synced;
            s_app_state.ntp_synced |= synced;
            show_clock = nvs_store_shows_clock(config);
            seconds = config->home_mode == UI_MODE_CALENDAR_CLOCK && config->clock_seconds;
            show_date = config->home_mode != UI_MODE_PHOTO;
            app_config_unlock(s_config_mutex);
        }
        struct timeval now = {0};
        gettimeofday(&now, NULL);
        const int64_t monotonic_us = esp_timer_get_time();
        const int64_t wall_us = (int64_t)now.tv_sec * 1000000 + now.tv_usec;
        const bool valid = now.tv_sec >= NTP_MIN_VALID_UNIX;
        const bool jumped = valid && previous_wall_us &&
            llabs((wall_us - previous_wall_us) - (monotonic_us - previous_mono_us)) >= 2000000;
        previous_wall_us = valid ? wall_us : 0;
        previous_mono_us = monotonic_us;
        if (synced) ESP_LOGI(TAG, "SNTP sync complete (UTC %lld)", (long long)now.tv_sec);
        if (first_sync || jumped) submit_refresh(REFRESH_REASON_NTP_SYNC, true);

        const uint64_t now_ms = (uint64_t)(monotonic_us / 1000);
        if (valid && (first_sync || jumped || now_ms >= checkpoint_at_ms)) {
            const esp_err_t err = nvs_store_save_time((uint64_t)now.tv_sec);
            checkpoint_at_ms = now_ms + (err == ESP_OK ? checkpoint_interval_ms : 60000u);
            if (err != ESP_OK) ESP_LOGW(TAG, "clock checkpoint failed: %s", esp_err_to_name(err));
        }

        const int day = show_date ? local_day(now.tv_sec) : 0;
        if (day && previous_day && day != previous_day && !jumped && !first_sync) {
            submit_refresh(REFRESH_REASON_AUTO_TIMER, false);
        }
        previous_day = day;

        const time_t tick = show_clock && valid ? now.tv_sec / (seconds ? 1 : 60) : -1;
        if (tick != -1 && tick != last_tick) submit_refresh(REFRESH_REASON_CLOCK_TICK, false);
        last_tick = tick;
        const unsigned delay_ms = show_clock ? 1000u - (unsigned)now.tv_usec / 1000u : 1000u;
        ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(delay_ms) + 1u);
    }
}

static esp_err_t weather_http_event(esp_http_client_event_t *event)
{
    if (!event || event->event_id != HTTP_EVENT_ON_DATA || !event->data ||
        event->data_len <= 0 || !event->user_data) {
        return ESP_OK;
    }
    weather_http_body_t *body = event->user_data;
    const size_t length = (size_t)event->data_len;
    if (body->too_large || length > sizeof(body->body) - body->length) {
        body->too_large = true;
        return ESP_FAIL;
    }
    memcpy(body->body + body->length, event->data, length);
    body->length += length;
    return ESP_OK;
}

static void weather_fetch_once(bool explicit_request)
{
    weather_credentials_t credentials;
    weather_data_t data = {0};
    if (!app_config_lock(s_config_mutex)) return;
    if (!s_app_state.wifi_connected || time(NULL) < NTP_MIN_VALID_UNIX) {
        app_config_unlock(s_config_mutex);
        return;
    }
    data.latitude_e7 = s_weather_client.latitude_e7;
    data.longitude_e7 = s_weather_client.longitude_e7;
    credentials = s_weather_credentials;
    app_config_unlock(s_config_mutex);
    if (!credentials.host[0] || (data.latitude_e7 == 0 && data.longitude_e7 == 0)) return;

    char url[224];
    if (!weather_qweather_url(url, sizeof(url), data.latitude_e7, data.longitude_e7, credentials.host)) return;
    weather_http_body_t body = {0};
    const esp_http_client_config_t http_config = {
        .url = url,
        .timeout_ms = 12000,
        .disable_auto_redirect = true,
        .event_handler = weather_http_event,
        .user_data = &body,
        .crt_bundle_attach = esp_crt_bundle_attach,
    };
    esp_http_client_handle_t client = esp_http_client_init(&http_config);
    esp_err_t request_err = client ? esp_http_client_set_header(client, "X-QW-Api-Key", credentials.key)
                                  : ESP_ERR_NO_MEM;
    if (request_err == ESP_OK) request_err = esp_http_client_set_header(client, "Accept-Encoding", "gzip");
    if (request_err == ESP_OK) request_err = esp_http_client_perform(client);
    const int http_status = client ? esp_http_client_get_status_code(client) : 0;
    if (client) esp_http_client_cleanup(client);

    const bool success = request_err == ESP_OK && http_status == 200 && !body.too_large &&
        weather_qweather_parse(body.body, body.length, &data);
    const time_t now = time(NULL);
    data.updated_unix = now > 0 ? (uint64_t)now : 0;

    if (!app_config_lock(s_config_mutex)) return;
    const bool current = data.latitude_e7 == s_weather_client.latitude_e7 &&
        data.longitude_e7 == s_weather_client.longitude_e7 &&
        memcmp(&credentials, &s_weather_credentials, sizeof(credentials)) == 0;
    bool redraw = false;
    if (current) {
        if (success) {
            weather_client_mark_success(&s_weather_client, &data);
            redraw = true;
        } else {
            redraw = s_weather_client.last.valid && !s_weather_client.last.stale;
            weather_client_mark_failure(&s_weather_client, data.updated_unix);
        }
    }
    app_config_unlock(s_config_mutex);
    if (!current) return;
    if (success) {
        ESP_LOGI(TAG, "QWeather updated: %s %.1f C",
                 data.summary, (double)data.temperature_c10 / 10.0);
    } else {
        ESP_LOGW(TAG, "QWeather failed: transport=%s http=%d body_bytes=%u",
                 esp_err_to_name(request_err), http_status, (unsigned)body.length);
    }
    if (redraw) submit_refresh(REFRESH_REASON_WEATHER, success && explicit_request);
}

static void weather_task(void *arg)
{
    (void)arg;
    uint8_t request;
    for (;;) {
        const bool explicit_request = xQueueReceive(
            s_weather_request_queue, &request, pdMS_TO_TICKS(10000)) == pdTRUE;
        const time_t now = time(NULL);
        bool scheduled = false;
        if (now >= NTP_MIN_VALID_UNIX && app_config_lock(s_config_mutex)) {
            scheduled = s_weather_credentials.host[0] && weather_client_due(&s_weather_client, (uint64_t)now);
            app_config_unlock(s_config_mutex);
        }
        if (explicit_request || scheduled) weather_fetch_once(explicit_request);
    }
}

static bool start_weather_task(void)
{
    if (s_weather_task_handle) return true;
    const BaseType_t result = xTaskCreate(weather_task, "weather", 12288,
                                          NULL, 3, &s_weather_task_handle);
    if (result != pdPASS) {
        s_weather_task_handle = NULL;
        return false;
    }
    ESP_LOGI(TAG, "weather task started; heap=%u bytes",
             (unsigned)esp_get_free_heap_size());
    return true;
}

static esp_err_t network_init(void)
{
    esp_err_t err = esp_netif_init();
    if (err != ESP_OK && err != ESP_ERR_INVALID_STATE) return err;
    err = esp_event_loop_create_default();
    if (err != ESP_OK && err != ESP_ERR_INVALID_STATE) return err;
    if (!esp_netif_create_default_wifi_sta()) return ESP_FAIL;
    wifi_init_config_t config = WIFI_INIT_CONFIG_DEFAULT();
    err = esp_wifi_init(&config);
    if (err != ESP_OK) return err;
    if (wifi_scan_init() != ESP_OK) ESP_LOGW(TAG, "Wi-Fi scan unavailable: no memory");
    err = esp_event_handler_register(WIFI_EVENT, ESP_EVENT_ANY_ID,
                                     network_event_handler, NULL);
    if (err != ESP_OK) return err;
    err = esp_event_handler_register(IP_EVENT, IP_EVENT_STA_GOT_IP,
                                     network_event_handler, NULL);
    if (err == ESP_OK) err = esp_event_handler_register(IP_EVENT, IP_EVENT_STA_LOST_IP,
                                                        network_event_handler, NULL);
    if (err != ESP_OK) return err;
    err = esp_wifi_set_mode(WIFI_MODE_STA);
    if (err == ESP_OK) err = esp_wifi_set_storage(WIFI_STORAGE_RAM);
    if (err != ESP_OK) return err;
    wifi_manager_credentials_changed(&s_wifi_manager);
    /* Some controller revisions only accept the power limit after startup. */
    (void)wifi_manager_apply_tx_limit();
    err = esp_wifi_start();
    s_wifi_started = err == ESP_OK;
    if (err == ESP_OK) {
        (void)wifi_manager_apply_tx_limit();
    }
    return err;
}
