#ifndef WEATHER_CLIENT_H
#define WEATHER_CLIENT_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define WEATHER_UPDATE_INTERVAL_SEC (6u * 60u * 60u)
#define WEATHER_RETRY_INTERVAL_SEC (5u * 60u)
#define WEATHER_HOST_MAX 96
#define WEATHER_KEY_MAX 64

typedef struct {
    char host[WEATHER_HOST_MAX + 1];
    char key[WEATHER_KEY_MAX + 1];
} weather_credentials_t;

typedef enum {
    WEATHER_UNKNOWN = 0,
    WEATHER_CLEAR,
    WEATHER_PARTLY_CLOUDY,
    WEATHER_OVERCAST,
    WEATHER_RAIN,
    WEATHER_THUNDER,
    WEATHER_SNOW,
    WEATHER_HAZE,
} weather_condition_t;

typedef struct {
    int32_t latitude_e7;
    int32_t longitude_e7;
    int16_t temperature_c10;
    char summary[48];
    weather_condition_t condition;
    uint64_t updated_unix;
    bool valid;
    bool stale;
} weather_data_t;

typedef struct {
    int32_t latitude_e7;
    int32_t longitude_e7;
    weather_data_t last;
    uint64_t last_failure_unix;
} weather_client_t;

void weather_client_init(weather_client_t *client, int32_t latitude_e7,
                         int32_t longitude_e7);
void weather_client_set_location(weather_client_t *client, int32_t latitude_e7,
                                 int32_t longitude_e7);
bool weather_client_due(const weather_client_t *client, uint64_t now_unix);
const weather_data_t *weather_client_data(const weather_client_t *client);
void weather_client_mark_failure(weather_client_t *client, uint64_t now_unix);
void weather_client_mark_success(weather_client_t *client,
                                 const weather_data_t *data);
/* An all-empty credential clears the configured provider. */
bool weather_credentials_valid(const weather_credentials_t *credentials);
bool weather_qweather_url(char *url, size_t capacity, int32_t latitude_e7,
                          int32_t longitude_e7, const char *host);
bool weather_qweather_parse(const void *body, size_t length, weather_data_t *data);

#endif
