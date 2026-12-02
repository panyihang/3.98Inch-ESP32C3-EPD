#ifndef NTP_MANAGER_H
#define NTP_MANAGER_H

#include <stdbool.h>
#include <stdint.h>
#include <time.h>

#define NTP_MIN_VALID_UNIX 1000000000

typedef struct {
    char timezone[64];
    bool started;
    bool synced;
} ntp_manager_t;

void ntp_manager_init(ntp_manager_t *manager, const char *timezone);
int ntp_manager_set_timezone(ntp_manager_t *manager, const char *timezone);
bool ntp_manager_timezone_supported(const char *timezone);
bool ntp_manager_restore_time(uint64_t checkpoint);
/* Call on every IP acquisition to start a new synchronization immediately. */
int ntp_manager_start(ntp_manager_t *manager);
bool ntp_manager_take_sync(const ntp_manager_t *manager);
bool ntp_manager_get_localtime(const ntp_manager_t *manager, struct tm *out);

#endif
