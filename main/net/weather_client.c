#include "weather_client.h"

#include <stdlib.h>
#include <stdio.h>
#include <string.h>

#ifdef ESP_PLATFORM
#include "cJSON.h"
#include "esp_rom_crc.h"
#include "miniz.h"
#endif

void weather_client_init(weather_client_t *client, int32_t latitude_e7,
                         int32_t longitude_e7)
{
    if (!client) return;
    memset(client, 0, sizeof(*client));
    client->latitude_e7 = latitude_e7;
    client->longitude_e7 = longitude_e7;
}

void weather_client_set_location(weather_client_t *client, int32_t latitude_e7,
                                 int32_t longitude_e7)
{
    if (!client) return;
    if (client->latitude_e7 == latitude_e7 && client->longitude_e7 == longitude_e7) return;
    client->latitude_e7 = latitude_e7;
    client->longitude_e7 = longitude_e7;
    client->last = (weather_data_t){0};
    client->last_failure_unix = 0;
}

bool weather_client_due(const weather_client_t *client, uint64_t now_unix)
{
    if (!client || (client->latitude_e7 == 0 && client->longitude_e7 == 0)) return false;
    if (client->last_failure_unix != 0 && now_unix >= client->last_failure_unix) {
        return now_unix - client->last_failure_unix >= WEATHER_RETRY_INTERVAL_SEC;
    }
    return !client->last.valid || now_unix < client->last.updated_unix ||
           now_unix - client->last.updated_unix >= WEATHER_UPDATE_INTERVAL_SEC;
}

const weather_data_t *weather_client_data(const weather_client_t *client)
{
    return client ? &client->last : NULL;
}

void weather_client_mark_failure(weather_client_t *client, uint64_t now_unix)
{
    if (!client) return;
    client->last_failure_unix = now_unix;
    if (client->last.valid) client->last.stale = true;
}

void weather_client_mark_success(weather_client_t *client,
                                 const weather_data_t *data)
{
    if (!client || !data) return;
    client->last = *data;
    client->last.stale = false;
    client->last.valid = true;
    client->last_failure_unix = 0;
}

static bool ascii_alnum(char c)
{
    return (c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
}

static bool qweather_host_valid(const char *host)
{
    static const char suffix[] = ".qweatherapi.com";
    const size_t length = strnlen(host, WEATHER_HOST_MAX + 1);
    if (length > WEATHER_HOST_MAX || length < sizeof(suffix) ||
        strcmp(host + length - sizeof(suffix) + 1, suffix) != 0) return false;
    size_t label = 0;
    for (size_t i = 0; i <= length; ++i) {
        const char c = host[i];
        if (c == '.' || c == '\0') {
            if (label == 0 || label > 63 || host[i - 1] == '-') return false;
            label = 0;
        } else {
            if (!(ascii_alnum(c) || (c == '-' && label != 0))) return false;
            ++label;
        }
    }
    return true;
}

bool weather_credentials_valid(const weather_credentials_t *credentials)
{
    if (!credentials->host[0] && !credentials->key[0]) return true;
    if (!qweather_host_valid(credentials->host) || !credentials->key[0]) return false;
    for (size_t i = 0; i <= WEATHER_KEY_MAX; ++i) {
        const char c = credentials->key[i];
        if (c == '\0') return true;
        if (!(ascii_alnum(c) || c == '-' || c == '_')) return false;
    }
    return false;
}

bool weather_qweather_url(char *url, size_t capacity, int32_t latitude_e7,
                          int32_t longitude_e7, const char *host)
{
    if (!qweather_host_valid(host)) return false;
    const int written = snprintf(url, capacity,
        "https://%s/weather/v1/current/%.2f/%.2f?lang=zh",
        host, (double)latitude_e7 / 1e7, (double)longitude_e7 / 1e7);
    return written > 0 && (size_t)written < capacity;
}

#ifdef ESP_PLATFORM
static weather_condition_t condition_for_code(const char *code)
{
    if (!code || strlen(code) != 3) return WEATHER_UNKNOWN;
    for (size_t i = 0; i < 3; ++i) {
        if (code[i] < '0' || code[i] > '9') return WEATHER_UNKNOWN;
    }
    const int kind = (code[0] - '0') * 100 + (code[1] - '0') * 10 + code[2] - '0';
    if (kind == 100 || kind == 150) return WEATHER_CLEAR;
    if ((kind >= 101 && kind <= 103) || (kind >= 151 && kind <= 153)) return WEATHER_PARTLY_CLOUDY;
    if (kind == 104) return WEATHER_OVERCAST;
    if (kind >= 302 && kind <= 304) return WEATHER_THUNDER;
    if (kind == 313 || (kind >= 400 && kind < 500)) return WEATHER_SNOW;
    if (kind >= 300 && kind < 400) return WEATHER_RAIN;
    if (kind >= 500 && kind < 600) return WEATHER_HAZE;
    return WEATHER_UNKNOWN;
}

static bool parse_json(const char *body, size_t length, weather_data_t *data)
{
    const char *end = NULL;
    cJSON *root = cJSON_ParseWithLengthOpts(body, length, &end, false);
    if (!root) return false;
    while (end < body + length && (*end == ' ' || *end == '\t' || *end == '\r' || *end == '\n')) ++end;
    const cJSON *condition = cJSON_GetObjectItemCaseSensitive(root, "condition");
    const cJSON *temp = cJSON_GetObjectItemCaseSensitive(root, "temperature");
    const char *summary = cJSON_GetStringValue(cJSON_GetObjectItemCaseSensitive(condition, "text"));
    const char *code = cJSON_GetStringValue(cJSON_GetObjectItemCaseSensitive(condition, "code"));
    const char *unit = cJSON_GetStringValue(cJSON_GetObjectItemCaseSensitive(temp, "unit"));
    const double value = cJSON_GetNumberValue(cJSON_GetObjectItemCaseSensitive(temp, "value"));
    const bool valid = end == body + length && value >= -100.0 && value <= 100.0 &&
        unit && strcmp(unit, "°C") == 0 && summary && summary[0] &&
        strlen(summary) < sizeof(data->summary);
    if (valid) {
        data->temperature_c10 = (int16_t)(value * 10.0 + (value < 0 ? -0.5 : 0.5));
        strcpy(data->summary, summary);
        data->condition = condition_for_code(code);
    }
    cJSON_Delete(root);
    return valid;
}

static uint32_t read_le32(const uint8_t *p)
{
    return p[0] | (uint32_t)p[1] << 8 | (uint32_t)p[2] << 16 | (uint32_t)p[3] << 24;
}

static bool parse_gzip(const uint8_t *body, size_t length, weather_data_t *data)
{
    if (length < 18 || body[2] != 8 || (body[3] & 0xe0)) return false;
    const uint8_t flags = body[3];
    const uint8_t *stream = body + 10;
    const uint8_t *trailer = body + length - 8;
    if (flags & 4) {
        if (trailer - stream < 2) return false;
        const size_t extra = stream[0] | (size_t)stream[1] << 8;
        stream += 2;
        if (extra > (size_t)(trailer - stream)) return false;
        stream += extra;
    }
    for (uint8_t field = 8; field <= 16; field <<= 1) {
        if (!(flags & field)) continue;
        const uint8_t *terminator = memchr(stream, '\0', trailer - stream);
        if (!terminator) return false;
        stream = terminator + 1;
    }
    if (flags & 2) {
        if (trailer - stream < 2) return false;
        const uint32_t crc = esp_rom_crc32_le(0, body, stream - body);
        if ((crc & 0xffff) != (stream[0] | (uint32_t)stream[1] << 8)) return false;
        stream += 2;
    }
    const size_t expected = read_le32(trailer + 4);
    if (stream >= trailer || expected == 0 || expected > 4096) return false;
    /* The ROM inflater's dictionary state is large. Keep it off the weather task stack. */
    tinfl_decompressor *inflater = malloc(sizeof(*inflater));
    uint8_t *json = malloc(expected);
    bool valid = false;
    if (inflater && json) {
        size_t input = trailer - stream, output = expected;
        tinfl_init(inflater);
        const tinfl_status status = tinfl_decompress(inflater, stream, &input, json, json,
            &output, TINFL_FLAG_USING_NON_WRAPPING_OUTPUT_BUF);
        if (status == TINFL_STATUS_DONE && input == (size_t)(trailer - stream) &&
            output == expected && esp_rom_crc32_le(0, json, output) == read_le32(trailer)) {
            valid = parse_json((const char *)json, output, data);
        }
    }
    free(json);
    free(inflater);
    return valid;
}

bool weather_qweather_parse(const void *body, size_t length, weather_data_t *data)
{
    const uint8_t *bytes = body;
    return length >= 2 && bytes[0] == 0x1f && bytes[1] == 0x8b
        ? parse_gzip(bytes, length, data)
        : parse_json(body, length, data);
}
#endif
