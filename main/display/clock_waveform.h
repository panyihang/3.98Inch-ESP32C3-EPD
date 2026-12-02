#ifndef CLOCK_WAVEFORM_H
#define CLOCK_WAVEFORM_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define CLOCK_WAVEFORM_BYTES 2048u

/* Research R21 bwpairedclean profile 27: Mode0 +6, Mode1 -12. */
bool clock_waveform_build_r27(uint8_t *lut, size_t capacity);
/* R39 applies every non-base recipe, including passes whose mask is empty. */
bool color_waveform_build_r39(uint8_t *lut, size_t capacity, unsigned recipe,
                              uint8_t *pll, uint8_t *scans);

#endif
