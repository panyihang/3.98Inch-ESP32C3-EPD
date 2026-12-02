#include "ntp_manager.h"

#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <sys/time.h>

#ifdef ESP_PLATFORM
#include "esp_netif_sntp.h"
#endif

static const char *default_timezone = "Asia/Shanghai";

/* Embedded libc accepts POSIX TZ rules. It has no IANA zoneinfo files. */
static const char *posix_timezone(const char *name, char fixed[16])
{
    if (!name || !name[0] || strlen(name) >= sizeof(((ntp_manager_t *)0)->timezone)) return NULL;
    if (!strcmp(name, "Asia/Shanghai") || !strcmp(name, "PRC") ||
        !strcmp(name, "Asia/Chongqing") || !strcmp(name, "Asia/Chungking") ||
        !strcmp(name, "Asia/Harbin") || !strcmp(name, "Asia/Hong_Kong") ||
        !strcmp(name, "Asia/Taipei")) return "CST-8";
    if (!strcmp(name, "UTC") || !strcmp(name, "Etc/UTC") ||
        !strcmp(name, "GMT") || !strcmp(name, "Etc/GMT")) return "UTC0";

    const bool utc_offset = !strncmp(name, "UTC", 3) && (name[3] == '+' || name[3] == '-');
    const bool etc_offset = !strncmp(name, "Etc/GMT", 7) && (name[7] == '+' || name[7] == '-');
    if (utc_offset || etc_offset) {
        const char *p = name + (utc_offset ? 3 : 7);
        const char sign = utc_offset ? (*p == '+' ? '-' : '+') : *p;
        ++p;
        if (*p < '0' || *p > '9') return NULL;
        unsigned hour = (unsigned)(*p++ - '0');
        if (*p >= '0' && *p <= '9') hour = hour * 10 + (unsigned)(*p++ - '0');
        unsigned minute = 0;
        if (utc_offset && *p == ':') {
            ++p;
            if (strlen(p) != 2 || p[0] < '0' || p[0] > '9' ||
                p[1] < '0' || p[1] > '9') return NULL;
            minute = (unsigned)((p[0] - '0') * 10 + p[1] - '0');
            p += 2;
        }
        if (*p || hour > 23 || minute > 59) return NULL;
        snprintf(fixed, 16, "UTC%c%u:%02u", sign, hour, minute);
        return fixed;
    }
    /* POSIX rules can contain '/' in their DST transition times. */
    if (strchr(name, '/') && !strchr(name, ',')) return NULL;
    return name;
}

bool ntp_manager_timezone_supported(const char *timezone)
{
    char fixed[16];
    return posix_timezone(timezone, fixed) != NULL;
}

void ntp_manager_init(ntp_manager_t *manager, const char *timezone)
{
    if (!manager) return;
    memset(manager, 0, sizeof(*manager));
    if (ntp_manager_set_timezone(manager, timezone) != 0) {
        ntp_manager_set_timezone(manager, default_timezone);
    }
}

int ntp_manager_set_timezone(ntp_manager_t *manager, const char *timezone)
{
    char fixed[16];
    const char *tz = posix_timezone(timezone, fixed);
    if (!manager || !tz || setenv("TZ", tz, 1) != 0) return -1;
    tzset();
    strcpy(manager->timezone, timezone);
    return 0;
}

bool ntp_manager_restore_time(uint64_t checkpoint)
{
    if (checkpoint < NTP_MIN_VALID_UNIX || checkpoint > INT64_MAX / 1000000) return false;
    const time_t saved = (time_t)checkpoint;
    if ((uint64_t)saved != checkpoint || saved <= time(NULL)) return false;
    const struct timeval value = {.tv_sec = saved};
    return settimeofday(&value, NULL) == 0;
}

int ntp_manager_start(ntp_manager_t *manager)
{
    if (!manager) return -1;
#ifdef ESP_PLATFORM
    if (!manager->started) {
        esp_sntp_config_t config = ESP_NETIF_SNTP_DEFAULT_CONFIG_MULTIPLE(
            2, ESP_SNTP_SERVER_LIST("ntp.aliyun.com", "ntp.tencent.com"));
        config.start = false;
        if (esp_netif_sntp_init(&config) != ESP_OK) return -1;
        manager->started = true;
    }
    return esp_netif_sntp_start() == ESP_OK ? 0 : -1;
#else
    manager->started = true;
    return 0;
#endif
}

bool ntp_manager_take_sync(const ntp_manager_t *manager)
{
    if (!manager || !manager->started) return false;
#ifdef ESP_PLATFORM
    return esp_netif_sntp_sync_wait(0) == ESP_OK;
#else
    return manager->synced;
#endif
}

bool ntp_manager_get_localtime(const ntp_manager_t *manager, struct tm *out)
{
    if (!manager || !out) return false;
    time_t now = time(NULL);
    if (now < NTP_MIN_VALID_UNIX) return false;
    return localtime_r(&now, out) != NULL;
}
