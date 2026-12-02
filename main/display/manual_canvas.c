#include "manual_canvas.h"

#include <stddef.h>

#include "display_driver.h"
#include "font_bitmap.h"

#ifdef ESP_PLATFORM
#include "epd_panel.h"
#endif

static int map_point(const manual_canvas_t *canvas, int32_t x, int32_t y,
                     display_point_t *native)
{
    if (!canvas || !native || x < canvas->clip.x || y < canvas->clip.y ||
        x >= canvas->clip.x + canvas->clip.width ||
        y >= canvas->clip.y + canvas->clip.height) {
        return 0;
    }
    return display_rotation_map_point(canvas->rotation, DISPLAY_EPD_WIDTH,
                                      DISPLAY_EPD_HEIGHT, x, y,
                                      native) ? 1 : 0;
}

int manual_canvas_init(manual_canvas_t *canvas, display_rotation_t rotation)
{
    if (!canvas || !display_rotation_valid(rotation)) {
        return 0;
    }
    display_rotation_dimensions(rotation, DISPLAY_EPD_WIDTH, DISPLAY_EPD_HEIGHT,
                                &canvas->width, &canvas->height);
    canvas->rotation = rotation;
    canvas->clip = (display_rect_t){0, 0, canvas->width, canvas->height};
    return canvas->width > 0 && canvas->height > 0;
}

void manual_canvas_clip_rows(manual_canvas_t *canvas, int32_t y0, int32_t rows)
{
    if (rows > DISPLAY_EPD_HEIGHT - y0) rows = DISPLAY_EPD_HEIGHT - y0;
    display_point_t a, b;
    if (rows <= 0 || !display_rotation_unmap_point(canvas->rotation,
            DISPLAY_EPD_WIDTH, DISPLAY_EPD_HEIGHT, 0, y0, &a) ||
        !display_rotation_unmap_point(canvas->rotation,
            DISPLAY_EPD_WIDTH, DISPLAY_EPD_HEIGHT, DISPLAY_EPD_WIDTH - 1,
            y0 + rows - 1, &b)) {
        canvas->clip = (display_rect_t){0};
        return;
    }
    canvas->clip = (display_rect_t){
        .x = a.x < b.x ? a.x : b.x,
        .y = a.y < b.y ? a.y : b.y,
        .width = (a.x < b.x ? b.x - a.x : a.x - b.x) + 1,
        .height = (a.y < b.y ? b.y - a.y : a.y - b.y) + 1,
    };
}

void manual_canvas_clip_rect(manual_canvas_t *canvas, int32_t x, int32_t y,
                             int32_t width, int32_t height)
{
    const int32_t right = canvas->clip.x + canvas->clip.width;
    const int32_t bottom = canvas->clip.y + canvas->clip.height;
    const int32_t left = x > canvas->clip.x ? x : canvas->clip.x;
    const int32_t top = y > canvas->clip.y ? y : canvas->clip.y;
    const int32_t end_x = x + width < right ? x + width : right;
    const int32_t end_y = y + height < bottom ? y + height : bottom;
    canvas->clip = (display_rect_t){left, top, end_x > left ? end_x - left : 0,
                                   end_y > top ? end_y - top : 0};
}

void manual_canvas_clear(const manual_canvas_t *canvas, uint8_t color)
{
    (void)canvas;
#ifdef ESP_PLATFORM
    epd_fb_fill(color & 0x03u);
#else
    (void)color;
#endif
}

void manual_canvas_pixel(const manual_canvas_t *canvas, int32_t x, int32_t y,
                         uint8_t color)
{
    display_point_t native;
    if (!map_point(canvas, x, y, &native)) {
        return;
    }
#ifdef ESP_PLATFORM
    epd_fb_set_pixel(native.x, native.y, color & 0x03u);
#else
    (void)native;
    (void)color;
#endif
}

void manual_canvas_line(const manual_canvas_t *canvas, int32_t x0, int32_t y0,
                        int32_t x1, int32_t y1, uint8_t color)
{
    /* Bresenham keeps diagonal markers useful without a temporary line. */
    int32_t dx = x1 >= x0 ? x1 - x0 : x0 - x1;
    int32_t sx = x0 < x1 ? 1 : -1;
    int32_t dy = y1 >= y0 ? y0 - y1 : y1 - y0;
    int32_t sy = y0 < y1 ? 1 : -1;
    int32_t error = dx + dy;
    while (1) {
        manual_canvas_pixel(canvas, x0, y0, color);
        if (x0 == x1 && y0 == y1) break;
        const int32_t twice = 2 * error;
        if (twice >= dy) {
            error += dy;
            x0 += sx;
        }
        if (twice <= dx) {
            error += dx;
            y0 += sy;
        }
    }
}

void manual_canvas_rect(const manual_canvas_t *canvas, int32_t x, int32_t y,
                        int32_t width, int32_t height, uint8_t color)
{
    if (width <= 0 || height <= 0) return;
    manual_canvas_line(canvas, x, y, x + width - 1, y, color);
    manual_canvas_line(canvas, x, y + height - 1, x + width - 1,
                       y + height - 1, color);
    manual_canvas_line(canvas, x, y, x, y + height - 1, color);
    manual_canvas_line(canvas, x + width - 1, y, x + width - 1,
                       y + height - 1, color);
}

void manual_canvas_rect_fill(const manual_canvas_t *canvas, int32_t x,
                             int32_t y, int32_t width, int32_t height,
                             uint8_t color)
{
    if (!canvas || width <= 0 || height <= 0) return;
    /* Clip before entering the per-pixel path; this also prevents integer
     * overflow from a malformed status rectangle. */
    if (x < canvas->clip.x) {
        width -= canvas->clip.x - x;
        x = canvas->clip.x;
    }
    if (y < canvas->clip.y) {
        height -= canvas->clip.y - y;
        y = canvas->clip.y;
    }
    const int32_t right = canvas->clip.x + canvas->clip.width;
    const int32_t bottom = canvas->clip.y + canvas->clip.height;
    if (width > right - x) width = right - x;
    if (height > bottom - y) height = bottom - y;
    if (width <= 0 || height <= 0) return;
    for (int32_t row = 0; row < height; ++row) {
        for (int32_t col = 0; col < width; ++col) {
            manual_canvas_pixel(canvas, x + col, y + row, color);
        }
    }
}

static uint32_t utf8_next(const char **text)
{
    const uint8_t *p = (const uint8_t *)*text;
    if (*p == 0) return 0;
    uint32_t codepoint = *p++;
    if (codepoint < 0x80u) {
        *text = (const char *)p;
        return codepoint;
    }
    if ((codepoint & 0xe0u) == 0xc0u && p[0]) {
        const uint8_t b1 = *p++;
        codepoint = ((codepoint & 0x1fu) << 6) | (b1 & 0x3fu);
    } else if ((codepoint & 0xf0u) == 0xe0u && p[0] && p[1]) {
        const uint8_t b1 = *p++;
        const uint8_t b2 = *p++;
        codepoint = ((codepoint & 0x0fu) << 12) | ((b1 & 0x3fu) << 6) |
                    (b2 & 0x3fu);
    } else if ((codepoint & 0xf8u) == 0xf0u && p[0] && p[1] && p[2]) {
        const uint8_t b1 = *p++;
        const uint8_t b2 = *p++;
        const uint8_t b3 = *p++;
        codepoint = ((codepoint & 0x07u) << 18) | ((b1 & 0x3fu) << 12) |
                    ((b2 & 0x3fu) << 6) | (b3 & 0x3fu);
    } else {
        codepoint = '?';
    }
    *text = (const char *)p;
    return codepoint;
}

static void draw_bitmap(const manual_canvas_t *canvas, int32_t x, int32_t y,
                        const uint8_t *rows, int width, int height,
                        int row_bytes, uint8_t color, int scale)
{
    if (!canvas || !rows || scale < 1) return;
    if (x >= canvas->clip.x + canvas->clip.width || x + width * scale <= canvas->clip.x ||
        y >= canvas->clip.y + canvas->clip.height || y + height * scale <= canvas->clip.y) {
        return;
    }
    for (int row = 0; row < height; ++row) {
        for (int col = 0; col < width; ++col) {
            const uint8_t value = rows[row * row_bytes + (col >> 3)];
            if ((value & (uint8_t)(1u << (7 - (col & 7)))) == 0) continue;
            manual_canvas_rect_fill(canvas, x + col * scale, y + row * scale,
                                    scale, scale, color);
        }
    }
}

static bool bitmap_pixel(const uint8_t *rows, int row_bytes, int x, int y)
{
    return (rows[y * row_bytes + (x >> 3)] &
            (uint8_t)(1u << (7 - (x & 7)))) != 0;
}

static void downsample_bitmap_2x(const uint8_t *source, int width, int height,
                                 int source_row_bytes, uint8_t *destination)
{
    const int output_width = width / 2;
    const int output_height = height / 2;
    const int output_row_bytes = output_width / 8;
    const size_t output_size = (size_t)output_row_bytes * output_height;
    for (size_t i = 0; i < output_size; ++i) destination[i] = 0;
    for (int y = 0; y < output_height; ++y) {
        for (int x = 0; x < output_width; ++x) {
            const int source_x = x * 2;
            const int source_y = y * 2;
            const bool ink = bitmap_pixel(source, source_row_bytes,
                                          source_x, source_y) ||
                             bitmap_pixel(source, source_row_bytes,
                                          source_x + 1, source_y) ||
                             bitmap_pixel(source, source_row_bytes,
                                          source_x, source_y + 1) ||
                             bitmap_pixel(source, source_row_bytes,
                                          source_x + 1, source_y + 1);
            if (ink) {
                destination[y * output_row_bytes + (x >> 3)] |=
                    (uint8_t)(1u << (7 - (x & 7)));
            }
        }
    }
}

static void draw_bitmap_resampled(const manual_canvas_t *canvas, int32_t x,
                                  int32_t y, const uint8_t *source,
                                  int width, int height, int source_row_bytes,
                                  int output_width, int output_height,
                                  uint8_t color)
{
    const int from_x = canvas->clip.x > x ? canvas->clip.x - x : 0;
    const int from_y = canvas->clip.y > y ? canvas->clip.y - y : 0;
    const int clip_right = canvas->clip.x + canvas->clip.width - x;
    const int clip_bottom = canvas->clip.y + canvas->clip.height - y;
    const int to_x = clip_right < output_width ? clip_right : output_width;
    const int to_y = clip_bottom < output_height ? clip_bottom : output_height;
    if (from_x >= to_x || from_y >= to_y) return;
    for (int out_y = from_y; out_y < to_y; ++out_y) {
        const int source_y = out_y * height / output_height;
        for (int out_x = from_x; out_x < to_x; ++out_x) {
            const int source_x = out_x * width / output_width;
            if (bitmap_pixel(source, source_row_bytes, source_x, source_y)) {
                manual_canvas_pixel(canvas, x + out_x, y + out_y, color);
            }
        }
    }
}

void manual_canvas_text_utf8(const manual_canvas_t *canvas, int32_t x,
                             int32_t y, const char *text, uint8_t color,
                             int scale)
{
    if (!canvas || !text) return;
    if (scale < 1) scale = 1;
    int32_t cursor_x = x;
    int32_t cursor_y = y;
    const char *p = text;
    while (*p) {
        if (*p == '\n') {
            ++p;
            cursor_x = x;
            cursor_y += (MANUAL_ASCII_HEIGHT + 2) * scale;
            continue;
        }
        const uint32_t codepoint = utf8_next(&p);
        if (codepoint < 0x80u) {
            draw_bitmap(canvas, cursor_x, cursor_y,
                        manual_font_ascii_rows((uint8_t)codepoint),
                        MANUAL_ASCII_WIDTH, MANUAL_ASCII_HEIGHT, 2, color,
                        scale);
            cursor_x += (MANUAL_ASCII_WIDTH + 2) * scale;
        } else {
            draw_bitmap(canvas, cursor_x, cursor_y,
                        manual_font_cjk_rows(codepoint), MANUAL_CJK_WIDTH,
                        MANUAL_CJK_HEIGHT, 4, color, scale);
            cursor_x += (MANUAL_CJK_WIDTH + 2) * scale;
        }
        if (cursor_x >= canvas->width + MANUAL_CJK_WIDTH * scale) break;
    }
}

void manual_canvas_text_compact(const manual_canvas_t *canvas, int32_t x,
                                int32_t y, const char *text, uint8_t color)
{
    uint8_t compact_ascii[12];
    uint8_t compact_cjk[32];
    if (!canvas || !text) return;
    int32_t cursor_x = x;
    const char *p = text;
    while (*p) {
        const uint32_t codepoint = utf8_next(&p);
        if (codepoint < 0x80u) {
            downsample_bitmap_2x(manual_font_ascii_rows((uint8_t)codepoint),
                                 MANUAL_ASCII_WIDTH, MANUAL_ASCII_HEIGHT, 2,
                                 compact_ascii);
            draw_bitmap(canvas, cursor_x, y, compact_ascii, 8, 12, 1, color, 1);
            cursor_x += 10;
        } else {
            downsample_bitmap_2x(manual_font_cjk_rows(codepoint),
                                 MANUAL_CJK_WIDTH, MANUAL_CJK_HEIGHT, 4,
                                 compact_cjk);
            draw_bitmap(canvas, cursor_x, y, compact_cjk, 16, 16, 2, color, 1);
            cursor_x += 18;
        }
        if (cursor_x >= canvas->width + 16) break;
    }
}

void manual_canvas_text_medium(const manual_canvas_t *canvas, int32_t x,
                               int32_t y, const char *text, uint8_t color)
{
    if (!canvas || !text) return;
    int32_t cursor_x = x;
    const char *p = text;
    while (*p) {
        const uint32_t codepoint = utf8_next(&p);
        if (codepoint < 0x80u) {
            draw_bitmap_resampled(canvas, cursor_x, y,
                                  manual_font_ascii_rows((uint8_t)codepoint),
                                  MANUAL_ASCII_WIDTH, MANUAL_ASCII_HEIGHT, 2,
                                  10, 15, color);
            cursor_x += 12;
        } else {
            draw_bitmap_resampled(canvas, cursor_x, y,
                                  manual_font_cjk_rows(codepoint),
                                  MANUAL_CJK_WIDTH, MANUAL_CJK_HEIGHT, 4,
                                  20, 20, color);
            cursor_x += 22;
        }
        if (cursor_x >= canvas->width + 20) break;
    }
}

int manual_canvas_digit_advance(int height)
{
    return height * MANUAL_DATE_DIGIT_WIDTH / MANUAL_DATE_DIGIT_HEIGHT + height / 14;
}

int32_t manual_canvas_number(const manual_canvas_t *canvas, int32_t x,
                             int32_t y, const char *text, int height, uint8_t color)
{
    if (!canvas || !text || height < 12) return x;
    const int advance = manual_canvas_digit_advance(height);
    const int thickness = height / 14;
    const int width = advance - thickness;
    for (const char *p = text; *p; ++p) {
        if (*p >= '0' && *p <= '9') {
            draw_bitmap_resampled(canvas, x, y, manual_font_date_digit_rows((uint8_t)(*p - '0')),
                                   MANUAL_DATE_DIGIT_WIDTH, MANUAL_DATE_DIGIT_HEIGHT, 6,
                                   width, height, color);
            x += advance;
        } else if (*p == '-') {
            manual_canvas_rect_fill(canvas, x, y + height / 2, width / 2, thickness, color);
            x += width * 2 / 3;
        } else if (*p == '.') {
            manual_canvas_rect_fill(canvas, x, y + height - thickness, thickness, thickness, color);
            x += thickness * 3;
        }
    }
    return x;
}

void manual_canvas_text(const manual_canvas_t *canvas, int32_t x, int32_t y,
                        const char *text, uint8_t color, int scale)
{
    manual_canvas_text_utf8(canvas, x, y, text, color, scale);
}

static void icon_disc(const manual_canvas_t *canvas, int x, int y, int radius, uint8_t ink)
{
    int half_width = radius;
    for (int row = 0; row <= radius; ++row) {
        while (half_width * half_width + row * row > radius * radius) --half_width;
        manual_canvas_rect_fill(canvas, x - half_width, y + row, half_width * 2 + 1, 1, ink);
        if (row != 0) {
            manual_canvas_rect_fill(canvas, x - half_width, y - row, half_width * 2 + 1, 1, ink);
        }
    }
}

static void icon_stroke(const manual_canvas_t *canvas, int x0, int y0, int x1, int y1, uint8_t ink)
{
    manual_canvas_line(canvas, x0, y0, x1, y1, ink);
    manual_canvas_line(canvas, x0 + 1, y0, x1 + 1, y1, ink);
}

static void icon_sun(const manual_canvas_t *canvas, int x, int y, int radius)
{
    static const int8_t rays[][2] = {
        {0, -4}, {3, -3}, {4, 0}, {3, 3}, {0, 4}, {-3, 3}, {-4, 0}, {-3, -3},
    };
    for (size_t n = 0; n < sizeof(rays) / sizeof(rays[0]); ++n) {
        const int dx = rays[n][0], dy = rays[n][1];
        const int inner = radius + 4;
        const int outer = radius + 10;
        icon_stroke(canvas, x + dx * inner / 4, y + dy * inner / 4,
                    x + dx * outer / 4, y + dy * outer / 4, MANUAL_COLOR_RED);
    }
    icon_disc(canvas, x, y, radius, MANUAL_COLOR_BLACK);
    icon_disc(canvas, x, y, radius - 2, MANUAL_COLOR_YELLOW);
    manual_canvas_line(canvas, x - radius / 3, y - radius / 2,
                      x + radius / 4, y - radius / 2, MANUAL_COLOR_WHITE);
    manual_canvas_pixel(canvas, x - radius / 2, y - radius / 3, MANUAL_COLOR_WHITE);
}

static void icon_cloud(const manual_canvas_t *canvas, int x, int y)
{
    /* Draw all silhouette pieces first, then inset each piece in white. */
    for (int inset = 0; inset <= 2; inset += 2) {
        const uint8_t ink = inset == 0 ? MANUAL_COLOR_BLACK : MANUAL_COLOR_WHITE;
        icon_disc(canvas, x + 13, y + 21, 11 - inset, ink);
        icon_disc(canvas, x + 27, y + 14, 14 - inset, ink);
        icon_disc(canvas, x + 43, y + 21, 11 - inset, ink);
        manual_canvas_rect_fill(canvas, x + 13, y + 19, 31, 13 - inset, ink);
    }
    manual_canvas_rect_fill(canvas, x + 21, y + 27, 22, 2, MANUAL_COLOR_YELLOW);
    manual_canvas_rect_fill(canvas, x + 42, y + 25, 5, 2, MANUAL_COLOR_YELLOW);
}

static void icon_snowflake(const manual_canvas_t *canvas, int x, int y, uint8_t ink)
{
    manual_canvas_line(canvas, x - 4, y, x + 4, y, ink);
    manual_canvas_line(canvas, x - 2, y - 4, x + 2, y + 4, ink);
    manual_canvas_line(canvas, x - 2, y + 4, x + 2, y - 4, ink);
    manual_canvas_pixel(canvas, x, y, MANUAL_COLOR_YELLOW);
}

void manual_canvas_weather_icon(const manual_canvas_t *canvas, int32_t x,
                                int32_t y, weather_condition_t condition)
{
    manual_canvas_t icon = *canvas;
    manual_canvas_clip_rect(&icon, x, y, 64, 64);
    if (icon.clip.width == 0 || icon.clip.height == 0) return;

    switch (condition) {
    case WEATHER_CLEAR:
        icon_sun(&icon, x + 31, y + 31, 17);
        break;
    case WEATHER_PARTLY_CLOUDY:
        icon_sun(&icon, x + 24, y + 23, 12);
        icon_cloud(&icon, x + 9, y + 21);
        break;
    case WEATHER_OVERCAST:
        icon_cloud(&icon, x + 8, y + 12);
        icon_cloud(&icon, x + 3, y + 22);
        break;
    case WEATHER_RAIN:
        icon_cloud(&icon, x + 4, y + 7);
        for (int drop = 0; drop < 4; ++drop) {
            const int dx = x + 17 + 11 * drop;
            const int dy = y + 43 + (drop & 1) * 3;
            icon_stroke(&icon, dx, dy, dx - 4, dy + 8,
                        (drop & 1) ? MANUAL_COLOR_BLACK : MANUAL_COLOR_RED);
            manual_canvas_pixel(&icon, dx - 3, dy + 10, MANUAL_COLOR_YELLOW);
        }
        break;
    case WEATHER_THUNDER:
        icon_cloud(&icon, x + 4, y + 6);
        /* Fill the lightning bolt by scanline and give it a red outline. */
        for (int row = 0; row < 23; ++row) {
            const int left = row < 11 ? 32 - row / 2 : 32 - (row - 11) / 3;
            const int right = row < 9 ? 39 - row / 3 :
                row < 11 ? 44 : 44 - (row - 11) * 3 / 2;
            const int width = right - left + 1;
            if (width <= 0) break;
            manual_canvas_rect_fill(&icon, x + left, y + 37 + row, width, 1, MANUAL_COLOR_RED);
            if (row > 0 && width > 3) {
                manual_canvas_rect_fill(&icon, x + left + 1, y + 37 + row,
                                        width - 2, 1, MANUAL_COLOR_YELLOW);
            }
        }
        icon_stroke(&icon, x + 19, y + 43, x + 15, y + 50, MANUAL_COLOR_BLACK);
        icon_stroke(&icon, x + 53, y + 43, x + 49, y + 50, MANUAL_COLOR_BLACK);
        break;
    case WEATHER_SNOW:
        icon_cloud(&icon, x + 4, y + 6);
        icon_snowflake(&icon, x + 18, y + 47, MANUAL_COLOR_BLACK);
        icon_snowflake(&icon, x + 33, y + 54, MANUAL_COLOR_RED);
        icon_snowflake(&icon, x + 49, y + 46, MANUAL_COLOR_BLACK);
        break;
    case WEATHER_HAZE:
        icon_sun(&icon, x + 37, y + 24, 12);
        for (int layer = 0; layer < 3; ++layer) {
            const int left = x + 6 + 5 * layer;
            const int top = y + 37 + 7 * layer;
            manual_canvas_rect_fill(&icon, left - 1, top - 1, 47, 5, MANUAL_COLOR_WHITE);
            manual_canvas_rect_fill(&icon, left, top, 33 - 2 * layer, 2, MANUAL_COLOR_BLACK);
            manual_canvas_rect_fill(&icon, left + 36 - 2 * layer, top, 8, 2,
                                    layer == 1 ? MANUAL_COLOR_RED : MANUAL_COLOR_YELLOW);
        }
        break;
    default:
        icon_cloud(&icon, x + 4, y + 11);
        for (int dot = 0; dot < 3; ++dot) {
            icon_disc(&icon, x + 23 + 9 * dot, y + 49, 2, MANUAL_COLOR_BLACK);
        }
        break;
    }
}

void manual_canvas_wifi_icon(const manual_canvas_t *canvas, int32_t x,
                             int32_t y, bool connected, uint8_t color,
                             int scale)
{
    if (!canvas || scale < 1) return;
    const int s = scale;
    manual_canvas_line(canvas, x + 1 * s, y + 5 * s, x + 8 * s,
                       y + 1 * s, color);
    manual_canvas_line(canvas, x + 8 * s, y + 1 * s, x + 15 * s,
                       y + 5 * s, color);
    manual_canvas_line(canvas, x + 4 * s, y + 9 * s, x + 8 * s,
                       y + 6 * s, color);
    manual_canvas_line(canvas, x + 8 * s, y + 6 * s, x + 12 * s,
                       y + 9 * s, color);
    manual_canvas_rect_fill(canvas, x + 7 * s, y + 12 * s, 3 * s, 3 * s,
                            connected ? color : MANUAL_COLOR_WHITE);
    if (!connected) {
        manual_canvas_line(canvas, x + 1 * s, y + 15 * s, x + 15 * s,
                           y + 1 * s, color);
    }
}
