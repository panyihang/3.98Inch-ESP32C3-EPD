#ifndef WIFI_SCAN_H
#define WIFI_SCAN_H

#include <stdbool.h>
#include <stdint.h>

#define WIFI_SCAN_MAX_NETWORKS 20u
#define WIFI_SCAN_PAGE_SIZE 5u
#define WIFI_SCAN_SSID_BYTES 32u

typedef enum {
    WIFI_SCAN_RUNNING = 0,
    WIFI_SCAN_READY = 1,
    WIFI_SCAN_FAILED = 2,
} wifi_scan_state_t;

typedef enum {
    WIFI_SCAN_OPEN = 0,
    WIFI_SCAN_PASSWORD = 1,
    WIFI_SCAN_UNSUPPORTED_AUTH = 2,
} wifi_scan_security_t;

typedef struct {
    uint8_t length;
    uint8_t ssid[WIFI_SCAN_SSID_BYTES];
    int8_t rssi;
    uint8_t security;
} wifi_scan_network_t;

typedef struct {
    wifi_scan_state_t state;
    uint8_t total;
    uint8_t count;
    wifi_scan_network_t networks[WIFI_SCAN_PAGE_SIZE];
} wifi_scan_page_t;

#ifdef ESP_PLATFORM
#include "esp_err.h"

esp_err_t wifi_scan_init(void);
esp_err_t wifi_scan_start(uint16_t *id);
bool wifi_scan_active(void);
/* Called from the default ESP event loop after a requested scan completes. */
void wifi_scan_complete(uint32_t status);
esp_err_t wifi_scan_read(uint16_t id, uint8_t offset, wifi_scan_page_t *page);
#endif

#endif
