#include "wifi_manager.h"

#include <string.h>

#ifdef ESP_PLATFORM
#include "sdkconfig.h"
#include "esp_log.h"
#include "esp_wifi.h"
#endif

#define CONNECT_TIMEOUT_MS 25000u
#define DISCONNECT_TIMEOUT_MS 2000u
#define RETRY_INTERVAL_MS 30000u

bool wifi_manager_has_credentials(const nvs_store_config_t *config)
{
    return config && config->wifi_ssid[0] != '\0';
}

int wifi_manager_apply_tx_limit(void)
{
#ifdef ESP_PLATFORM
    /* esp_wifi uses quarter-dBm units. The PHY/eFuse may apply a lower limit. */
    esp_err_t err = esp_wifi_set_max_tx_power(WIFI_MANAGER_MAX_TX_POWER_QDBM);
    if (err != ESP_OK) {
        /* IDF 6.0.2 exposes a target-specific C3 ceiling of 20 qdBm.
         * Keep the requested 7 dBm ceiling in the source configuration, but
         * use the SDK's stricter effective ceiling when it rejects 28. */
        int fallback = CONFIG_ESP_PHY_MAX_WIFI_TX_POWER;
        if (fallback > WIFI_MANAGER_MAX_TX_POWER_QDBM) {
            fallback = WIFI_MANAGER_MAX_TX_POWER_QDBM;
        }
        err = esp_wifi_set_max_tx_power((int8_t)fallback);
    }
    return (int)err;
#else
    return 0;
#endif
}

int8_t wifi_manager_effective_tx_power_qdbm(void)
{
#ifdef ESP_PLATFORM
    return (int8_t)(CONFIG_ESP_PHY_MAX_WIFI_TX_POWER < WIFI_MANAGER_MAX_TX_POWER_QDBM
                        ? CONFIG_ESP_PHY_MAX_WIFI_TX_POWER
                        : WIFI_MANAGER_MAX_TX_POWER_QDBM);
#else
    return WIFI_MANAGER_MAX_TX_POWER_QDBM;
#endif
}

void wifi_manager_credentials_changed(wifi_manager_t *manager)
{
    manager->config_pending = true;
    manager->failures = 0;
    if (manager->state != WIFI_MANAGER_DISCONNECTING) manager->action_at_ms = 0;
}

static void schedule_retry(wifi_manager_t *manager, uint64_t now_ms)
{
    manager->state = WIFI_MANAGER_DISCONNECTED;
    const uint32_t delay = manager->failures == 0 ? 2000u :
                           manager->failures == 1 ? 5000u : RETRY_INTERVAL_MS;
    if (manager->failures < 2) ++manager->failures;
    manager->action_at_ms = now_ms + delay;
}

void wifi_manager_disconnected(wifi_manager_t *manager, uint64_t now_ms)
{
    if (manager->state == WIFI_MANAGER_DISCONNECTED) return;
    if (manager->config_pending) {
        manager->state = WIFI_MANAGER_DISCONNECTED;
        manager->action_at_ms = now_ms;
    } else {
        schedule_retry(manager, now_ms);
    }
}

bool wifi_manager_got_ip(wifi_manager_t *manager)
{
    if (manager->config_pending ||
        (manager->state != WIFI_MANAGER_CONNECTING && manager->state != WIFI_MANAGER_CONNECTED)) {
        return false;
    }
    manager->state = WIFI_MANAGER_CONNECTED;
    manager->failures = 0;
    return true;
}

void wifi_manager_lost_ip(wifi_manager_t *manager, uint64_t now_ms)
{
    if (manager->state == WIFI_MANAGER_CONNECTED) {
        manager->state = WIFI_MANAGER_CONNECTING;
        manager->action_at_ms = now_ms + CONNECT_TIMEOUT_MS;
    }
}

static void disconnect(wifi_manager_t *manager, uint64_t now_ms)
{
    manager->state = WIFI_MANAGER_DISCONNECTING;
    manager->action_at_ms = now_ms + DISCONNECT_TIMEOUT_MS;
#ifdef ESP_PLATFORM
    (void)esp_wifi_disconnect();
#endif
}

void wifi_manager_poll(wifi_manager_t *manager, const nvs_store_config_t *config,
                       uint64_t now_ms, bool scan_active)
{
    if (scan_active || now_ms < manager->action_at_ms) return;
    if (manager->state == WIFI_MANAGER_DISCONNECTING) {
        wifi_manager_disconnected(manager, now_ms);
    }
    if (now_ms < manager->action_at_ms) return;
    if (manager->state == WIFI_MANAGER_CONNECTED && !manager->config_pending) return;
    if (manager->state != WIFI_MANAGER_DISCONNECTED) {
        disconnect(manager, now_ms);
        return;
    }

    if (manager->config_pending) {
#ifdef ESP_PLATFORM
        wifi_config_t sta = {0};
        memcpy(sta.sta.ssid, config->wifi_ssid, strnlen(config->wifi_ssid, sizeof(sta.sta.ssid)));
        memcpy(sta.sta.password, config->wifi_password,
               strnlen(config->wifi_password, sizeof(sta.sta.password)));
        const esp_err_t err = esp_wifi_set_config(WIFI_IF_STA, &sta);
        if (err != ESP_OK) {
            schedule_retry(manager, now_ms);
            ESP_LOGW("wifi_manager", "STA config failed: %s", esp_err_to_name(err));
            return;
        }
#endif
        manager->config_pending = false;
    }
    if (!wifi_manager_has_credentials(config)) return;
#ifdef ESP_PLATFORM
    const esp_err_t err = esp_wifi_connect();
    if (err != ESP_OK) {
        schedule_retry(manager, now_ms);
        ESP_LOGW("wifi_manager", "connect request failed: %s", esp_err_to_name(err));
        return;
    }
    ESP_LOGI("wifi_manager", "STA connection attempt");
#endif
    manager->state = WIFI_MANAGER_CONNECTING;
    manager->action_at_ms = now_ms + CONNECT_TIMEOUT_MS;
}
