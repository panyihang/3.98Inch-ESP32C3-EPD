#include "wifi_scan.h"

#include <string.h>

#include "esp_log.h"
#include "esp_wifi.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"

static const char *TAG = "wifi_scan";
static SemaphoreHandle_t scan_lock;
static uint16_t scan_id;
static wifi_scan_state_t scan_state = WIFI_SCAN_FAILED;
static uint8_t network_count;
static wifi_scan_network_t networks[WIFI_SCAN_MAX_NETWORKS];

esp_err_t wifi_scan_init(void)
{
    scan_lock = xSemaphoreCreateMutex();
    return scan_lock ? ESP_OK : ESP_ERR_NO_MEM;
}

esp_err_t wifi_scan_start(uint16_t *id)
{
    if (!scan_lock) return ESP_ERR_INVALID_STATE;
    xSemaphoreTake(scan_lock, portMAX_DELAY);
    esp_err_t err = ESP_OK;
    if (scan_state != WIFI_SCAN_RUNNING) {
        /* Asynchronous scan. The Wi-Fi event loop collects the results. */
        err = esp_wifi_scan_start(NULL, false);
        if (err == ESP_OK) {
            if (++scan_id == 0) scan_id = 1;
            scan_state = WIFI_SCAN_RUNNING;
            network_count = 0;
        }
    }
    if (err == ESP_OK) *id = scan_id;
    xSemaphoreGive(scan_lock);
    return err;
}

bool wifi_scan_active(void)
{
    if (!scan_lock) return false;
    xSemaphoreTake(scan_lock, portMAX_DELAY);
    const bool active = scan_state == WIFI_SCAN_RUNNING;
    xSemaphoreGive(scan_lock);
    return active;
}

static wifi_scan_security_t security_for(wifi_auth_mode_t auth)
{
    switch (auth) {
    case WIFI_AUTH_OPEN: return WIFI_SCAN_OPEN;
    case WIFI_AUTH_WPA_PSK:
    case WIFI_AUTH_WPA2_PSK:
    case WIFI_AUTH_WPA_WPA2_PSK:
    case WIFI_AUTH_WPA3_PSK:
    case WIFI_AUTH_WPA2_WPA3_PSK:
        return WIFI_SCAN_PASSWORD;
    default:
        return WIFI_SCAN_UNSUPPORTED_AUTH;
    }
}

static void remember_network(const wifi_ap_record_t *record)
{
    size_t len = strnlen((const char *)record->ssid, sizeof(record->ssid));
    if (len == 0 || len > WIFI_SCAN_SSID_BYTES) return;
    for (size_t i = 0; i < len; i++) {
        if (record->ssid[i] < 32 || record->ssid[i] == 127) return;
    }

    const wifi_scan_security_t security = security_for(record->authmode);
    size_t index = 0;
    while (index < network_count) {
        const wifi_scan_network_t *other = &networks[index];
        if (other->length == len && other->security == security &&
            memcmp(other->ssid, record->ssid, len) == 0) {
            if (other->rssi >= record->rssi) return;
            break;
        }
        index++;
    }

    if (index == network_count) {
        if (network_count < WIFI_SCAN_MAX_NETWORKS) {
            network_count++;
        } else {
            index--;
            if (networks[index].rssi >= record->rssi) return;
        }
    }
    /* Move the new or stronger network up, keeping the list sorted by RSSI. */
    while (index != 0 && networks[index - 1].rssi < record->rssi) {
        networks[index] = networks[index - 1];
        index--;
    }
    networks[index] = (wifi_scan_network_t){
        .length = (uint8_t)len, .rssi = record->rssi, .security = (uint8_t)security,
    };
    memcpy(networks[index].ssid, record->ssid, len);
}

void wifi_scan_complete(uint32_t status)
{
    if (!scan_lock) return;
    xSemaphoreTake(scan_lock, portMAX_DELAY);
    if (scan_state == WIFI_SCAN_RUNNING) {
        uint16_t raw_count = 0;
        esp_err_t err = status == 0 ? esp_wifi_scan_get_ap_num(&raw_count) : ESP_FAIL;
        for (uint16_t i = 0; i < raw_count && err == ESP_OK; i++) {
            wifi_ap_record_t record;
            err = esp_wifi_scan_get_ap_record(&record);
            if (err == ESP_OK) remember_network(&record);
        }
        /* Also release the driver's list on zero results or a failed scan. */
        (void)esp_wifi_clear_ap_list();
        if (err != ESP_OK) network_count = 0;
        scan_state = err == ESP_OK ? WIFI_SCAN_READY : WIFI_SCAN_FAILED;
        ESP_LOGI(TAG, "scan done: status=%lu result=%s networks=%u",
                 (unsigned long)status, esp_err_to_name(err), (unsigned)network_count);
    }
    xSemaphoreGive(scan_lock);
}

esp_err_t wifi_scan_read(uint16_t id, uint8_t offset, wifi_scan_page_t *page)
{
    if (!scan_lock) return ESP_ERR_INVALID_STATE;
    xSemaphoreTake(scan_lock, portMAX_DELAY);
    if (id == 0 || id != scan_id || offset > network_count ||
        (scan_state != WIFI_SCAN_READY && offset != 0)) {
        xSemaphoreGive(scan_lock);
        return ESP_ERR_INVALID_ARG;
    }
    page->state = scan_state;
    page->total = network_count;
    page->count = network_count - offset;
    if (page->count > WIFI_SCAN_PAGE_SIZE) page->count = WIFI_SCAN_PAGE_SIZE;
    memcpy(page->networks, networks + offset, page->count * sizeof(networks[0]));
    xSemaphoreGive(scan_lock);
    return ESP_OK;
}
