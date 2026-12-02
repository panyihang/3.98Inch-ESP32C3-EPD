#ifndef WIFI_MANAGER_H
#define WIFI_MANAGER_H

#include <stdbool.h>
#include <stdint.h>

#include "../storage/nvs_store.h"

#define WIFI_MANAGER_MAX_TX_POWER_QDBM 28

typedef enum {
    WIFI_MANAGER_DISCONNECTED = 0,
    WIFI_MANAGER_CONNECTING,
    WIFI_MANAGER_CONNECTED,
    WIFI_MANAGER_DISCONNECTING,
} wifi_manager_state_t;

typedef struct {
    wifi_manager_state_t state;
    uint8_t failures;
    bool config_pending;
    uint64_t action_at_ms;
} wifi_manager_t;

int wifi_manager_apply_tx_limit(void);
bool wifi_manager_has_credentials(const nvs_store_config_t *config);
int8_t wifi_manager_effective_tx_power_qdbm(void);

/* Call the state transitions with the application configuration lock held. */
void wifi_manager_credentials_changed(wifi_manager_t *manager);
void wifi_manager_disconnected(wifi_manager_t *manager, uint64_t now_ms);
bool wifi_manager_got_ip(wifi_manager_t *manager);
void wifi_manager_lost_ip(wifi_manager_t *manager, uint64_t now_ms);
void wifi_manager_poll(wifi_manager_t *manager, const nvs_store_config_t *config,
                       uint64_t now_ms, bool scan_active);

#endif
