#include "clock_waveform.h"

#include <string.h>

#define LUT_HEADER 7u
#define LUT_LANE_BYTES 88u
#define LUT_STATE_BYTES 11u

static uint8_t encode(uint8_t logical)
{
    static const uint8_t position[8] = {4, 7, 6, 1, 0, 3, 2, 5};
    uint8_t wire = 0xff;
    for (unsigned bit = 0; bit < 8; ++bit) {
        if (logical & (1u << bit)) wire ^= (uint8_t)(1u << position[bit]);
    }
    return wire;
}

static void write_lane(uint8_t *lut, unsigned lane, uint8_t image0,
                       uint8_t image1, uint8_t dark,
                       uint8_t light, uint8_t phase)
{
    const uint8_t logical[LUT_STATE_BYTES] = {
        1, image0, image1, dark, 0, 0, 1, light, 0, 0, phase
    };
    const size_t offset = LUT_HEADER + lane * LUT_LANE_BYTES;
    for (size_t i = 0; i < sizeof(logical); ++i) {
        lut[offset + i] = encode(logical[i]);
    }
}

bool clock_waveform_build_r27(uint8_t *lut, size_t capacity)
{
    if (!lut || capacity != CLOCK_WAVEFORM_BYTES) return false;
    memset(lut, 0xff, capacity);
    lut[6] = encode(1);
    write_lane(lut, 0, 0, 0, 18, 0, 0);
    write_lane(lut, 2, 0x40, 0, 6, 12, 1);
    write_lane(lut, 3, 0, 0x80, 6, 12, 1);
    write_lane(lut, 5, 0, 0x40, 6, 12, 1);
    return true;
}

bool color_waveform_build_r39(uint8_t *lut, size_t capacity, unsigned recipe,
                              uint8_t *pll, uint8_t *scans)
{
    static const uint8_t positive[] = {0,4,8,12,16,20,24,28,32,40,48,56,64,80,96,128};
    static const uint8_t negative[] = {0,1,2,3,4,5,6,7,8,10,12,16,20,24,32,48};
    static const uint8_t weak[] = {0,4,6,8,10,12,16,20,24,28,32,40,48,56,72,96};
    if (!lut || capacity != CLOCK_WAVEFORM_BYTES || !pll || !scans ||
        recipe >= 64 || (recipe % 16) == 0) return false;
    const unsigned family = recipe / 16;
    const unsigned step = recipe % 16;
    const uint8_t source = family == 0 ? 1 : family == 2 ? 3 : 2;
    *pll = (family == 0 || family == 2) ? 2 : 7;
    *scans = family == 0 ? positive[step] : family == 2 ? weak[step] : negative[step];
    memset(lut, 0xff, capacity);
    lut[6] = encode(1);
    write_lane(lut, 0, 0, 0, *scans, 0, 0);
    write_lane(lut, 2, source << 6, 0, *scans, 0, 0);
    write_lane(lut, 5, family == 0 ? 0x40 : 0, 0, *scans, 0, 0);
    return true;
}
