#include "cluster_display.h"

#if (defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD) || \
    (defined(CLUSTER_DISPLAY_HOST_TEST) && CLUSTER_DISPLAY_HOST_TEST)

#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <new>

#if defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD
#include <Arduino.h>
#include <esp_display_panel.hpp>
#include <freertos/FreeRTOS.h>
#include <freertos/semphr.h>
#endif

namespace cluster_display {
namespace {

constexpr int kDefaultWidth = 800;
constexpr int kDefaultHeight = 480;
int g_width = kDefaultWidth;
int g_height = kDefaultHeight;

// Automotive dark RGB565 palette.
constexpr uint16_t kBgColor = 0x0883;      // #0A1018
constexpr uint16_t kHeaderColor = 0x10C5;  // #101828
constexpr uint16_t kCardColor = 0x10E6;    // #121C30
constexpr uint16_t kBorderColor = 0x298A;  // #2A3250
constexpr uint16_t kTextPrimary = 0xFFFF;  // White
constexpr uint16_t kTextMuted = 0x9CF3;    // Slate gray
constexpr uint16_t kGreen = 0x2EEB;        // Emerald
constexpr uint16_t kAmber = 0xFD20;        // Amber
constexpr uint16_t kRed = 0xF9A6;          // Alert red
constexpr uint16_t kCyan = 0x3E7F;         // Accent cyan
constexpr uint16_t kBarTrack = 0x2127;     // Dark track

// Standard 5x7 ASCII font (0x20..0x7E), column-major 5 bytes per glyph, LSB = top row.
constexpr uint8_t kFont5x7[][5] = {
    {0x00, 0x00, 0x00, 0x00, 0x00}, // ' '
    {0x00, 0x00, 0x5F, 0x00, 0x00}, // '!'
    {0x00, 0x07, 0x00, 0x07, 0x00}, // '"'
    {0x14, 0x7F, 0x14, 0x7F, 0x14}, // '#'
    {0x24, 0x2A, 0x7F, 0x2A, 0x12}, // '$'
    {0x23, 0x13, 0x08, 0x64, 0x62}, // '%'
    {0x36, 0x49, 0x55, 0x22, 0x50}, // '&'
    {0x00, 0x05, 0x03, 0x00, 0x00}, // '''
    {0x00, 0x1C, 0x22, 0x41, 0x00}, // '('
    {0x00, 0x41, 0x22, 0x1C, 0x00}, // ')'
    {0x08, 0x2A, 0x1C, 0x2A, 0x08}, // '*'
    {0x08, 0x08, 0x3E, 0x08, 0x08}, // '+'
    {0x00, 0x50, 0x30, 0x00, 0x00}, // ','
    {0x08, 0x08, 0x08, 0x08, 0x08}, // '-'
    {0x00, 0x60, 0x60, 0x00, 0x00}, // '.'
    {0x20, 0x10, 0x08, 0x04, 0x02}, // '/'
    {0x3E, 0x51, 0x49, 0x45, 0x3E}, // '0'
    {0x00, 0x42, 0x7F, 0x40, 0x00}, // '1'
    {0x42, 0x61, 0x51, 0x49, 0x46}, // '2'
    {0x21, 0x41, 0x45, 0x4B, 0x31}, // '3'
    {0x18, 0x14, 0x12, 0x7F, 0x10}, // '4'
    {0x27, 0x45, 0x45, 0x45, 0x39}, // '5'
    {0x3C, 0x4A, 0x49, 0x49, 0x30}, // '6'
    {0x01, 0x71, 0x09, 0x05, 0x03}, // '7'
    {0x36, 0x49, 0x49, 0x49, 0x36}, // '8'
    {0x06, 0x49, 0x49, 0x29, 0x1E}, // '9'
    {0x00, 0x36, 0x36, 0x00, 0x00}, // ':'
    {0x00, 0x56, 0x36, 0x00, 0x00}, // ';'
    {0x00, 0x08, 0x14, 0x22, 0x41}, // '<'
    {0x14, 0x14, 0x14, 0x14, 0x14}, // '='
    {0x41, 0x22, 0x14, 0x08, 0x00}, // '>'
    {0x02, 0x01, 0x51, 0x09, 0x06}, // '?'
    {0x32, 0x49, 0x79, 0x41, 0x3E}, // '@'
    {0x7E, 0x11, 0x11, 0x11, 0x7E}, // 'A'
    {0x7F, 0x49, 0x49, 0x49, 0x36}, // 'B'
    {0x3E, 0x41, 0x41, 0x41, 0x22}, // 'C'
    {0x7F, 0x41, 0x41, 0x22, 0x1C}, // 'D'
    {0x7F, 0x49, 0x49, 0x49, 0x41}, // 'E'
    {0x7F, 0x09, 0x09, 0x01, 0x01}, // 'F'
    {0x3E, 0x41, 0x41, 0x51, 0x32}, // 'G'
    {0x7F, 0x08, 0x08, 0x08, 0x7F}, // 'H'
    {0x00, 0x41, 0x7F, 0x41, 0x00}, // 'I'
    {0x20, 0x40, 0x41, 0x3F, 0x01}, // 'J'
    {0x7F, 0x08, 0x14, 0x22, 0x41}, // 'K'
    {0x7F, 0x40, 0x40, 0x40, 0x40}, // 'L'
    {0x7F, 0x02, 0x04, 0x02, 0x7F}, // 'M'
    {0x7F, 0x04, 0x08, 0x10, 0x7F}, // 'N'
    {0x3E, 0x41, 0x41, 0x41, 0x3E}, // 'O'
    {0x7F, 0x09, 0x09, 0x09, 0x06}, // 'P'
    {0x3E, 0x41, 0x51, 0x21, 0x5E}, // 'Q'
    {0x7F, 0x09, 0x19, 0x29, 0x46}, // 'R'
    {0x46, 0x49, 0x49, 0x49, 0x31}, // 'S'
    {0x01, 0x01, 0x7F, 0x01, 0x01}, // 'T'
    {0x3F, 0x40, 0x40, 0x40, 0x3F}, // 'U'
    {0x1F, 0x20, 0x40, 0x20, 0x1F}, // 'V'
    {0x7F, 0x20, 0x18, 0x20, 0x7F}, // 'W'
    {0x63, 0x14, 0x08, 0x14, 0x63}, // 'X'
    {0x03, 0x04, 0x78, 0x04, 0x03}, // 'Y'
    {0x61, 0x51, 0x49, 0x45, 0x43}, // 'Z'
    {0x00, 0x00, 0x7F, 0x41, 0x41}, // '['
    {0x02, 0x04, 0x08, 0x10, 0x20}, // '\'
    {0x41, 0x41, 0x7F, 0x00, 0x00}, // ']'
    {0x04, 0x02, 0x01, 0x02, 0x04}, // '^'
    {0x40, 0x40, 0x40, 0x40, 0x40}, // '_'
    {0x00, 0x01, 0x02, 0x04, 0x00}, // '`'
    {0x20, 0x54, 0x54, 0x54, 0x78}, // 'a'
    {0x7F, 0x48, 0x44, 0x44, 0x38}, // 'b'
    {0x38, 0x44, 0x44, 0x44, 0x20}, // 'c'
    {0x38, 0x44, 0x44, 0x48, 0x7F}, // 'd'
    {0x38, 0x54, 0x54, 0x54, 0x18}, // 'e'
    {0x08, 0x7E, 0x09, 0x01, 0x02}, // 'f'
    {0x08, 0x14, 0x54, 0x54, 0x3C}, // 'g'
    {0x7F, 0x08, 0x04, 0x04, 0x78}, // 'h'
    {0x00, 0x44, 0x7D, 0x40, 0x00}, // 'i'
    {0x20, 0x40, 0x44, 0x3D, 0x00}, // 'j'
    {0x00, 0x7F, 0x10, 0x28, 0x44}, // 'k'
    {0x00, 0x41, 0x7F, 0x40, 0x00}, // 'l'
    {0x7C, 0x04, 0x18, 0x04, 0x78}, // 'm'
    {0x7C, 0x08, 0x04, 0x04, 0x78}, // 'n'
    {0x38, 0x44, 0x44, 0x44, 0x38}, // 'o'
    {0x7C, 0x14, 0x14, 0x14, 0x08}, // 'p'
    {0x08, 0x14, 0x14, 0x18, 0x7C}, // 'q'
    {0x7C, 0x08, 0x04, 0x04, 0x08}, // 'r'
    {0x48, 0x54, 0x54, 0x54, 0x20}, // 's'
    {0x04, 0x3F, 0x44, 0x40, 0x20}, // 't'
    {0x3C, 0x40, 0x40, 0x20, 0x7C}, // 'u'
    {0x1C, 0x20, 0x40, 0x20, 0x1C}, // 'v'
    {0x3C, 0x40, 0x30, 0x40, 0x3C}, // 'w'
    {0x44, 0x28, 0x10, 0x28, 0x44}, // 'x'
    {0x0C, 0x50, 0x50, 0x50, 0x3C}, // 'y'
    {0x44, 0x64, 0x54, 0x4C, 0x44}, // 'z'
    {0x00, 0x08, 0x36, 0x41, 0x00}, // '{'
    {0x00, 0x00, 0x7F, 0x00, 0x00}, // '|'
    {0x00, 0x41, 0x36, 0x08, 0x00}, // '}'
    {0x08, 0x08, 0x2A, 0x1C, 0x08}, // '~'
};

#if defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD
esp_panel::board::Board* g_board = nullptr;
esp_panel::drivers::LCD* g_lcd = nullptr;
uint16_t* g_fb[2]{nullptr, nullptr};
uint8_t g_backFbIndex = 1;
DRAM_ATTR SemaphoreHandle_t g_vsyncSem = nullptr;
bool g_ready = false;
bool g_backlightOn = false;
ViewState g_lastRendered{};
bool g_hasRendered = false;

bool IRAM_ATTR onRefreshFinishCallback(void* userData) {
    auto* semPtr = static_cast<SemaphoreHandle_t*>(userData);
    BaseType_t highTaskWoken = pdFALSE;
    if (semPtr != nullptr && *semPtr != nullptr) {
        xSemaphoreGiveFromISR(*semPtr, &highTaskWoken);
    }
    return highTaskWoken == pdTRUE;
}

void cleanupInit() {
    delete g_board;
    g_board = nullptr;
    g_lcd = nullptr;
    g_fb[0] = nullptr;
    g_fb[1] = nullptr;
    g_backFbIndex = 1;
    if (g_vsyncSem != nullptr) {
        vSemaphoreDelete(g_vsyncSem);
        g_vsyncSem = nullptr;
    }
    g_ready = false;
    g_backlightOn = false;
    g_hasRendered = false;
}
#endif
uint16_t* g_canvas = nullptr;

void fillRect(int x, int y, int w, int h, uint16_t color) {
    if (g_canvas == nullptr || w <= 0 || h <= 0) {
        return;
    }
    const int x0 = std::max(0, x);
    const int y0 = std::max(0, y);
    const int x1 = std::min(g_width, x + w);
    const int y1 = std::min(g_height, y + h);
    if (x0 >= x1 || y0 >= y1) {
        return;
    }
    for (int row = y0; row < y1; ++row) {
        uint16_t* dst = g_canvas + row * g_width + x0;
        std::fill(dst, dst + (x1 - x0), color);
    }
}

void drawRectBorder(int x, int y, int w, int h, int thickness, uint16_t color) {
    fillRect(x, y, w, thickness, color);
    fillRect(x, y + h - thickness, w, thickness, color);
    fillRect(x, y, thickness, h, color);
    fillRect(x + w - thickness, y, thickness, h, color);
}

void drawLineThick(int x0, int y0, int x1, int y1, int radius, uint16_t color) {
    const int dx = std::abs(x1 - x0);
    const int sx = (x0 < x1) ? 1 : -1;
    const int dy = -std::abs(y1 - y0);
    const int sy = (y0 < y1) ? 1 : -1;
    int err = dx + dy;
    int cx = x0;
    int cy = y0;
    for (;;) {
        fillRect(cx - radius, cy - radius, radius * 2 + 1, radius * 2 + 1, color);
        if (cx == x1 && cy == y1) {
            break;
        }
        const int e2 = 2 * err;
        if (e2 >= dy) {
            err += dy;
            cx += sx;
        }
        if (e2 <= dx) {
            err += dx;
            cy += sy;
        }
    }
}

void drawChar(int x, int y, char c, int scale, uint16_t color) {
    const unsigned char uc = static_cast<unsigned char>(c);
    const uint8_t idx = (uc >= 0x20U && uc <= 0x7EU)
                            ? static_cast<uint8_t>(uc - 0x20U)
                            : static_cast<uint8_t>('?' - 0x20U);
    const uint8_t* glyph = kFont5x7[idx];
    for (int col = 0; col < 5; ++col) {
        const uint8_t bits = glyph[col];
        for (int row = 0; row < 7; ++row) {
            if ((bits >> row) & 0x01U) {
                fillRect(x + col * scale, y + row * scale, scale, scale, color);
            }
        }
    }
}

uint32_t nextUtf8Codepoint(const char*& p) {
    const unsigned char b0 = static_cast<unsigned char>(*p++);
    if (b0 < 0x80U) {
        return b0;
    }
    if ((b0 & 0xE0U) == 0xC0U && b0 >= 0xC2U) {
        const unsigned char b1 = static_cast<unsigned char>(p[0]);
        if ((b1 & 0xC0U) == 0x80U) {
            ++p;
            return (static_cast<uint32_t>(b0 & 0x1FU) << 6) |
                   static_cast<uint32_t>(b1 & 0x3FU);
        }
        return 0xFFFDULL;
    }
    if ((b0 & 0xF0U) == 0xE0U) {
        const unsigned char b1 = static_cast<unsigned char>(p[0]);
        if ((b1 & 0xC0U) == 0x80U) {
            const unsigned char b2 = static_cast<unsigned char>(p[1]);
            if ((b2 & 0xC0U) == 0x80U) {
                const uint32_t cp = (static_cast<uint32_t>(b0 & 0x0FU) << 12) |
                                    (static_cast<uint32_t>(b1 & 0x3FU) << 6) |
                                    static_cast<uint32_t>(b2 & 0x3FU);
                if (cp >= 0x0800U && (cp < 0xD800U || cp > 0xDFFFU)) {
                    p += 2;
                    return cp;
                }
            }
        }
        return 0xFFFDULL;
    }
    if ((b0 & 0xF8U) == 0xF0U && b0 <= 0xF4U) {
        const unsigned char b1 = static_cast<unsigned char>(p[0]);
        if ((b1 & 0xC0U) == 0x80U) {
            const unsigned char b2 = static_cast<unsigned char>(p[1]);
            if ((b2 & 0xC0U) == 0x80U) {
                const unsigned char b3 = static_cast<unsigned char>(p[2]);
                if ((b3 & 0xC0U) == 0x80U) {
                    const uint32_t cp = (static_cast<uint32_t>(b0 & 0x07U) << 18) |
                                        (static_cast<uint32_t>(b1 & 0x3FU) << 12) |
                                        (static_cast<uint32_t>(b2 & 0x3FU) << 6) |
                                        static_cast<uint32_t>(b3 & 0x3FU);
                    if (cp >= 0x10000U && cp <= 0x10FFFFU) {
                        p += 3;
                        return cp;
                    }
                }
            }
        }
        return 0xFFFDULL;
    }
    return 0xFFFDULL;
}

char mapCodepointToAscii(uint32_t cp) {
    if (cp >= 0x20U && cp <= 0x7EU) {
        return static_cast<char>(cp);
    }
    if (cp == 0x00A0U) {
        return ' ';
    }
    if (cp >= 0x00C0U && cp <= 0x00C5U) return 'A';
    if (cp == 0x00C7U) return 'C';
    if (cp >= 0x00C8U && cp <= 0x00CBU) return 'E';
    if (cp >= 0x00CCU && cp <= 0x00CFU) return 'I';
    if (cp == 0x00D1U) return 'N';
    if ((cp >= 0x00D2U && cp <= 0x00D6U) || cp == 0x00D8U) return 'O';
    if (cp >= 0x00D9U && cp <= 0x00DCU) return 'U';
    if (cp == 0x00DDU) return 'Y';
    if (cp == 0x00DFU) return 's';
    if (cp >= 0x00E0U && cp <= 0x00E5U) return 'a';
    if (cp == 0x00E7U) return 'c';
    if (cp >= 0x00E8U && cp <= 0x00EBU) return 'e';
    if (cp >= 0x00ECU && cp <= 0x00EFU) return 'i';
    if (cp == 0x00F1U) return 'n';
    if ((cp >= 0x00F2U && cp <= 0x00F6U) || cp == 0x00F8U) return 'o';
    if (cp >= 0x00F9U && cp <= 0x00FCU) return 'u';
    if (cp == 0x00FDU || cp == 0x00FFU) return 'y';
    if (cp >= 0x2010U && cp <= 0x2015U) return '-';
    if (cp >= 0x2018U && cp <= 0x201AU) return '\'';
    if (cp >= 0x201CU && cp <= 0x201EU) return '"';
    if (cp == 0x2022U) return '*';
    if (cp == 0x2026U) return '.';
    return '?';
}

void drawText(int x, int y, const char* text, int scale, uint16_t color, int maxWidthPx = -1) {
    if (text == nullptr || scale <= 0 || x >= g_width || y >= g_height) {
        return;
    }
    if (maxWidthPx < 0) {
        maxWidthPx = g_width;
    }
    maxWidthPx = std::min(maxWidthPx, g_width - x);
    if (maxWidthPx <= 0) {
        return;
    }
    const int step = 6 * scale;
    int cx = x;
    const char* p = text;
    while (*p != '\0') {
        if ((cx + 5 * scale - x) > maxWidthPx) {
            break;
        }
        const uint32_t cp = nextUtf8Codepoint(p);
        drawChar(cx, y, mapCodepointToAscii(cp), scale, color);
        cx += step;
    }
}

void drawTextWrapped2Lines(int x,
                           int y,
                           int lineStepY,
                           const char* text,
                           int scale,
                           uint16_t color,
                           int maxWidthPx) {
    if (text == nullptr || scale <= 0 || x >= g_width || y >= g_height) {
        return;
    }
    const int clippedW = std::min(maxWidthPx, g_width - x);
    const int glyphW = 5 * scale;
    const int step = 6 * scale;
    if (clippedW < glyphW) {
        return;
    }
    const int maxCols = 1 + (clippedW - glyphW) / step;

    char glyphs[96]{};
    int count = 0;
    const char* p = text;
    while (*p != '\0' && count < static_cast<int>(sizeof(glyphs) - 1)) {
        glyphs[count++] = mapCodepointToAscii(nextUtf8Codepoint(p));
    }
    const bool truncatedInput = (*p != '\0');
    if (count == 0) {
        return;
    }

    if (count <= maxCols && !truncatedInput) {
        glyphs[count] = '\0';
        drawText(x, y, glyphs, scale, color, clippedW);
        return;
    }

    int split = maxCols;
    for (int i = maxCols; i >= maxCols / 2; --i) {
        if (glyphs[i] == ' ') {
            split = i;
            break;
        }
    }

    char line1[96]{};
    std::memcpy(line1, glyphs, static_cast<size_t>(split));
    line1[split] = '\0';
    drawText(x, y, line1, scale, color, clippedW);

    int line2Start = split;
    while (line2Start < count && glyphs[line2Start] == ' ') {
        ++line2Start;
    }
    const int rem = count - line2Start;
    if (rem <= 0) {
        return;
    }

    char line2[96]{};
    if (rem <= maxCols && !truncatedInput) {
        std::memcpy(line2, glyphs + line2Start, static_cast<size_t>(rem));
        line2[rem] = '\0';
    } else if (maxCols >= 3) {
        const int keep = maxCols - 3;
        std::memcpy(line2, glyphs + line2Start, static_cast<size_t>(keep));
        std::memcpy(line2 + keep, "...", 3);
        line2[keep + 3] = '\0';
    } else {
        std::memcpy(line2, glyphs + line2Start, static_cast<size_t>(maxCols));
        line2[maxCols] = '\0';
    }
    drawText(x, y + lineStepY, line2, scale, color, clippedW);
}

void drawBadge(int x, int y, const char* label, uint16_t bgColor, uint16_t fgColor) {
    const int len = static_cast<int>(std::strlen(label));
    const int w = len * 12 + 24;
    const int h = 30;
    fillRect(x, y, w, h, bgColor);
    drawText(x + 12, y + 8, label, 2, fgColor, w - 16);
}

void drawManeuverIcon(int boxX, int boxY, int boxSize, nav_proto::NavManeuver maneuver, nav_proto::NavStatus status) {
    fillRect(boxX, boxY, boxSize, boxSize, kHeaderColor);
    drawRectBorder(boxX, boxY, boxSize, boxSize, 2, kBorderColor);

    const int cx = boxX + boxSize / 2;
    const int cy = boxY + boxSize / 2;
    const uint16_t accent = (status == nav_proto::NavStatus::REROUTING)
                                ? kAmber
                                : ((status == nav_proto::NavStatus::ARRIVED) ? kGreen : kCyan);

    if (status == nav_proto::NavStatus::IDLE || maneuver == nav_proto::NavManeuver::NONE) {
        drawRectBorder(cx - 26, cy - 26, 52, 52, 4, kTextMuted);
        fillRect(cx - 6, cy - 6, 12, 12, kTextMuted);
        return;
    }

    switch (maneuver) {
        case nav_proto::NavManeuver::ARRIVE:
            fillRect(cx - 24, cy - 24, 48, 48, accent);
            fillRect(cx - 12, cy - 12, 24, 24, kHeaderColor);
            break;
        case nav_proto::NavManeuver::LEFT:
        case nav_proto::NavManeuver::SHARP_LEFT:
        case nav_proto::NavManeuver::SLIGHT_LEFT:
        case nav_proto::NavManeuver::KEEP_LEFT:
        case nav_proto::NavManeuver::EXIT_LEFT:
            drawLineThick(cx + 22, cy + 36, cx + 22, cy, 4, accent);
            drawLineThick(cx + 22, cy, cx - 28, cy, 4, accent);
            drawLineThick(cx - 28, cy, cx - 10, cy - 16, 4, accent);
            drawLineThick(cx - 28, cy, cx - 10, cy + 16, 4, accent);
            break;
        case nav_proto::NavManeuver::RIGHT:
        case nav_proto::NavManeuver::SHARP_RIGHT:
        case nav_proto::NavManeuver::SLIGHT_RIGHT:
        case nav_proto::NavManeuver::KEEP_RIGHT:
        case nav_proto::NavManeuver::EXIT_RIGHT:
            drawLineThick(cx - 22, cy + 36, cx - 22, cy, 4, accent);
            drawLineThick(cx - 22, cy, cx + 28, cy, 4, accent);
            drawLineThick(cx + 28, cy, cx + 10, cy - 16, 4, accent);
            drawLineThick(cx + 28, cy, cx + 10, cy + 16, 4, accent);
            break;
        case nav_proto::NavManeuver::UTURN_LEFT:
            drawLineThick(cx + 18, cy + 34, cx + 18, cy - 18, 4, accent);
            drawLineThick(cx + 18, cy - 18, cx - 18, cy - 18, 4, accent);
            drawLineThick(cx - 18, cy - 18, cx - 18, cy + 22, 4, accent);
            drawLineThick(cx - 18, cy + 22, cx - 32, cy + 6, 4, accent);
            drawLineThick(cx - 18, cy + 22, cx - 4, cy + 6, 4, accent);
            break;
        case nav_proto::NavManeuver::UTURN_RIGHT:
            drawLineThick(cx - 18, cy + 34, cx - 18, cy - 18, 4, accent);
            drawLineThick(cx - 18, cy - 18, cx + 18, cy - 18, 4, accent);
            drawLineThick(cx + 18, cy - 18, cx + 18, cy + 22, 4, accent);
            drawLineThick(cx + 18, cy + 22, cx + 32, cy + 6, 4, accent);
            drawLineThick(cx + 18, cy + 22, cx + 4, cy + 6, 4, accent);
            break;
        case nav_proto::NavManeuver::ROUNDABOUT:
            drawRectBorder(cx - 24, cy - 24, 48, 48, 6, accent);
            drawLineThick(cx, cy - 24, cx, cy - 44, 4, accent);
            drawLineThick(cx, cy - 44, cx - 12, cy - 30, 4, accent);
            drawLineThick(cx, cy - 44, cx + 12, cy - 30, 4, accent);
            break;
        default:
            drawLineThick(cx, cy + 36, cx, cy - 34, 4, accent);
            drawLineThick(cx, cy - 34, cx - 18, cy - 14, 4, accent);
            drawLineThick(cx, cy - 34, cx + 18, cy - 14, 4, accent);
            break;
    }
}

void drawProgressBar(int x, int y, int w, int h, uint8_t pct, uint16_t fillColor) {
    fillRect(x, y, w, h, kBarTrack);
    drawRectBorder(x, y, w, h, 2, kBorderColor);
    const uint8_t clamped = std::min<uint8_t>(pct, 100U);
    const int innerW = ((w - 8) * clamped) / 100;
    if (innerW > 0) {
        fillRect(x + 4, y + 4, innerW, h - 8, fillColor);
    }
}

#if defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD
bool viewEquals(const ViewState& a, const ViewState& b) {
    return a.ble_ready == b.ble_ready &&
           a.ble_connected == b.ble_connected &&
           a.advertising == b.advertising &&
           a.rx_ok == b.rx_ok &&
           a.tx_ntf == b.tx_ntf &&
           std::strcmp(a.device_name, b.device_name) == 0 &&
           std::strcmp(a.mac_addr, b.mac_addr) == 0 &&
           a.nav.seq == b.nav.seq &&
           a.nav.status == b.nav.status &&
           a.nav.maneuver == b.nav.maneuver &&
           a.nav.roundabout_exit == b.nav.roundabout_exit &&
           a.nav.dist_to_turn_m == b.nav.dist_to_turn_m &&
           a.nav.eta_min == b.nav.eta_min &&
           a.nav.rem_dist_100m == b.nav.rem_dist_100m &&
           std::strcmp(a.nav.street, b.nav.street) == 0 &&
           a.tel.batt_mv == b.tel.batt_mv &&
           a.tel.batt_pct == b.tel.batt_pct &&
           a.tel.fuel_mv == b.tel.fuel_mv &&
           a.tel.fuel_pct == b.tel.fuel_pct &&
           a.tel.flags == b.tel.flags;
}
#endif

void formatDistance(uint32_t meters, char* out, size_t outLen) {
    if (meters >= 1000U) {
        const unsigned whole = meters / 1000U;
        const unsigned tenth = (meters % 1000U) / 100U;
        std::snprintf(out, outLen, "%u.%u km", whole, tenth);
    } else {
        std::snprintf(out, outLen, "%lu m", static_cast<unsigned long>(meters));
    }
}

void renderToCanvas(const ViewState& state) {
    fillRect(0, 0, g_width, g_height, kBgColor);

    // Header bar.
    fillRect(0, 0, g_width, 66, kHeaderColor);
    fillRect(0, 64, g_width, 2, kBorderColor);
    drawText(20, 20, "DIGITAL CLUSTER", 3, kTextPrimary);

    const char* bleLabel = "BLE ERROR";
    uint16_t bleBg = kRed;
    uint16_t bleFg = kTextPrimary;
    if (state.ble_ready) {
        if (state.ble_connected) {
            bleLabel = "CONNECTED";
            bleBg = kGreen;
            bleFg = 0x0000;
        } else if (state.advertising) {
            bleLabel = "ADVERTISING";
            bleBg = kAmber;
            bleFg = 0x0000;
        } else {
            bleLabel = "BLE IDLE";
            bleBg = kBorderColor;
        }
    }
    drawBadge(360, 18, bleLabel, bleBg, bleFg);

    char idLine[48]{};
    std::snprintf(idLine, sizeof(idLine), "%s", state.device_name[0] ? state.device_name : "Cluster-BLE");
    drawText(545, 14, idLine, 2, kTextPrimary, 240);
    drawText(545, 38, state.mac_addr[0] ? state.mac_addr : "--:--:--:--:--:--", 2, kTextMuted, 240);

    // Left panel: Navigation.
    fillRect(20, 82, 452, 348, kCardColor);
    drawRectBorder(20, 82, 452, 348, 2, kBorderColor);
    drawText(38, 98, "NAVIGATION", 2, kTextMuted);

    const uint16_t navPillBg = (state.nav.status == nav_proto::NavStatus::NAVIGATING)
                                   ? kCyan
                                   : ((state.nav.status == nav_proto::NavStatus::ARRIVED)
                                          ? kGreen
                                          : ((state.nav.status == nav_proto::NavStatus::REROUTING) ? kAmber : kBorderColor));
    const uint16_t navPillFg = (state.nav.status == nav_proto::NavStatus::IDLE) ? kTextPrimary : 0x0000;
    drawBadge(314, 92, nav_proto::statusName(state.nav.status), navPillBg, navPillFg);

    drawManeuverIcon(38, 136, 128, state.nav.maneuver, state.nav.status);

    char distBuf[24]{};
    if (state.nav.status == nav_proto::NavStatus::IDLE) {
        std::snprintf(distBuf, sizeof(distBuf), "---");
    } else {
        formatDistance(state.nav.dist_to_turn_m, distBuf, sizeof(distBuf));
    }
    drawText(184, 144, distBuf, 4, kTextPrimary, 272);

    char manBuf[40]{};
    if (state.nav.roundabout_exit > 0) {
        std::snprintf(manBuf, sizeof(manBuf), "%s EX %u",
                      nav_proto::maneuverName(state.nav.maneuver),
                      state.nav.roundabout_exit);
    } else {
        std::snprintf(manBuf, sizeof(manBuf), "%s", nav_proto::maneuverName(state.nav.maneuver));
    }
    drawText(184, 196, manBuf, 2, kCyan, 272);

    const char* streetText = state.nav.street;
    if (streetText[0] == '\0') {
        switch (state.nav.status) {
            case nav_proto::NavStatus::NAVIGATING:
                streetText = "Unnamed road";
                break;
            case nav_proto::NavStatus::REROUTING:
                streetText = "Recalculating...";
                break;
            case nav_proto::NavStatus::ARRIVED:
                streetText = "Destination reached";
                break;
            case nav_proto::NavStatus::IDLE:
            default:
                streetText = state.ble_connected ? "Waiting for route..." : "Connect Android Companion";
                break;
        }
    }
    drawTextWrapped2Lines(38, 286, 26, streetText, 2, kTextPrimary, 416);

    char navStats[64]{};
    std::snprintf(navStats, sizeof(navStats), "ETA %um REM %u.%ukm RX %lu",
                  state.nav.eta_min,
                  static_cast<unsigned>(state.nav.rem_dist_100m / 10U),
                  static_cast<unsigned>(state.nav.rem_dist_100m % 10U),
                  static_cast<unsigned long>(state.rx_ok));
    drawText(38, 392, navStats, 2, kTextMuted, 416);

    // Right panel: Vehicle Telemetry.
    fillRect(488, 82, 292, 348, kCardColor);
    drawRectBorder(488, 82, 292, 348, 2, kBorderColor);
    drawText(506, 98, "TELEMETRY", 2, kTextMuted);

    const bool isSim = (state.tel.flags & telemetry_proto::kFlagSimulated) != 0U;
    drawBadge(692, 92, isSim ? "SIM" : "ADC", isSim ? kAmber : kCyan, 0x0000);

    // Battery block.
    char pctBuf[16]{};
    char mvBuf[24]{};
    const bool lowBatt = (state.tel.flags & telemetry_proto::kFlagLowBattery) != 0U;
    const uint16_t battColor = lowBatt ? kRed : ((state.tel.batt_pct <= 35U) ? kAmber : kGreen);
    drawText(506, 144, "BATTERY", 2, kTextMuted);
    std::snprintf(pctBuf, sizeof(pctBuf), "%u%%", state.tel.batt_pct);
    drawText(506, 170, pctBuf, 4, battColor, 130);
    std::snprintf(mvBuf, sizeof(mvBuf), "%u mV", state.tel.batt_mv);
    drawText(642, 182, mvBuf, 2, kTextPrimary, 128);
    drawProgressBar(506, 214, 256, 24, state.tel.batt_pct, battColor);
    if (lowBatt) {
        drawText(506, 244, "! LOW BATTERY", 2, kRed, 256);
    }

    // Fuel block.
    const bool lowFuel = (state.tel.flags & telemetry_proto::kFlagLowFuel) != 0U;
    const uint16_t fuelColor = lowFuel ? kRed : ((state.tel.fuel_pct <= 30U) ? kAmber : kCyan);
    drawText(506, 274, "FUEL", 2, kTextMuted);
    std::snprintf(pctBuf, sizeof(pctBuf), "%u%%", state.tel.fuel_pct);
    drawText(506, 300, pctBuf, 4, fuelColor, 130);
    std::snprintf(mvBuf, sizeof(mvBuf), "%u mV", state.tel.fuel_mv);
    drawText(642, 312, mvBuf, 2, kTextPrimary, 128);
    drawProgressBar(506, 344, 256, 24, state.tel.fuel_pct, fuelColor);
    if (lowFuel) {
        drawText(506, 374, "! LOW FUEL", 2, kRed, 256);
    }

    char telStats[32]{};
    std::snprintf(telStats, sizeof(telStats), "TX NTF %lu", static_cast<unsigned long>(state.tx_ntf));
    drawText(506, 400, telStats, 2, kTextMuted, 256);

    // Footer + compact RGB color check strip.
    drawText(20, 448, "Waveshare 5\" 800x480 ST7262 + NimBLE", 2, kTextMuted, 540);
    fillRect(580, 444, 44, 22, 0xF800); // Red
    fillRect(630, 444, 44, 22, 0x07E0); // Green
    fillRect(680, 444, 44, 22, 0x001F); // Blue
    fillRect(730, 444, 44, 22, 0xFFFF); // White
}

} // namespace

#if defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD

bool init() {
    if (g_ready) {
        return true;
    }

    g_board = new (std::nothrow) esp_panel::board::Board();
    if (g_board == nullptr || !g_board->init()) {
        Serial.println("[LCD] ERROR: Waveshare Board init() failed");
        cleanupInit();
        return false;
    }

    g_lcd = g_board->getLCD();
    if (g_lcd == nullptr) {
        Serial.println("[LCD] ERROR: Board LCD handle is null");
        cleanupInit();
        return false;
    }

    const int panelW = g_lcd->getFrameWidth();
    const int panelH = g_lcd->getFrameHeight();
    if (panelW <= 0 || panelH <= 0) {
        Serial.println("[LCD] ERROR: Invalid LCD dimensions");
        cleanupInit();
        return false;
    }
    g_width = panelW;
    g_height = panelH;

    if (!g_lcd->configFrameBufferNumber(2)) {
        Serial.println("[LCD] ERROR: Failed to configure 2 RGB framebuffers");
        cleanupInit();
        return false;
    }

    auto* lcdBus = g_lcd->getBus();
    if (lcdBus != nullptr && lcdBus->getBasicAttributes().type == ESP_PANEL_BUS_TYPE_RGB) {
        static_cast<esp_panel::drivers::BusRGB*>(lcdBus)->configRGB_BounceBufferSize(g_width * 10);
    }

    g_vsyncSem = xSemaphoreCreateBinary();
    if (g_vsyncSem == nullptr ||
        !g_lcd->attachRefreshFinishCallback(&onRefreshFinishCallback, &g_vsyncSem)) {
        Serial.println("[LCD] ERROR: Failed to attach VSYNC refresh callback");
        cleanupInit();
        return false;
    }

    if (!g_board->begin()) {
        Serial.println("[LCD] ERROR: Waveshare Board begin() failed");
        cleanupInit();
        return false;
    }

    g_fb[0] = static_cast<uint16_t*>(g_lcd->getFrameBufferByIndex(0));
    g_fb[1] = static_cast<uint16_t*>(g_lcd->getFrameBufferByIndex(1));
    if (g_fb[0] == nullptr || g_fb[1] == nullptr) {
        Serial.println("[LCD] ERROR: Failed to acquire double hardware framebuffers");
        cleanupInit();
        return false;
    }

    g_backFbIndex = 1;
    g_canvas = g_fb[g_backFbIndex];
    g_ready = true;
    g_backlightOn = false;
    g_hasRendered = false;
    Serial.printf("[LCD] Ready: %dx%d RGB565 double-FB (PSRAM total=%u B, free=%u B)\n",
                  g_width,
                  g_height,
                  static_cast<unsigned>(ESP.getPsramSize()),
                  static_cast<unsigned>(ESP.getFreePsram()));
    return true;
}

bool isReady() {
    return g_ready;
}

void render(const ViewState& state, bool force) {
    if (!g_ready || g_lcd == nullptr || g_fb[0] == nullptr || g_fb[1] == nullptr) {
        return;
    }
    if (!force && g_hasRendered && viewEquals(state, g_lastRendered)) {
        return;
    }
    g_lastRendered = state;
    g_hasRendered = true;

    g_canvas = g_fb[g_backFbIndex];
    renderToCanvas(state);

    if (g_vsyncSem != nullptr) {
        xSemaphoreTake(g_vsyncSem, 0);
    }
    if (g_lcd->switchFrameBufferTo(g_fb[g_backFbIndex])) {
        if (g_vsyncSem != nullptr) {
            xSemaphoreTake(g_vsyncSem, pdMS_TO_TICKS(50));
        }
        g_backFbIndex ^= 1U;
    }
    if (!g_backlightOn && g_board != nullptr) {
        if (auto* bl = g_board->getBacklight()) {
            bl->on();
        }
        g_backlightOn = true;
    }
    g_canvas = g_fb[g_backFbIndex];
}

#endif // CLUSTER_HAS_LCD

#if defined(CLUSTER_DISPLAY_HOST_TEST) && CLUSTER_DISPLAY_HOST_TEST
namespace test_hooks {

int canvasWidth() { return g_width; }
int canvasHeight() { return g_height; }
void setCanvas(uint16_t* canvas) { g_canvas = canvas; }
void drawFilledRect(int x, int y, int w, int h, uint16_t color) { fillRect(x, y, w, h, color); }
void drawTextLine(int x, int y, const char* text, int scale, uint16_t color, int maxWidthPx) {
    drawText(x, y, text, scale, color, maxWidthPx);
}
void drawManeuver(int boxX, int boxY, int boxSize, nav_proto::NavManeuver maneuver, nav_proto::NavStatus status) {
    drawManeuverIcon(boxX, boxY, boxSize, maneuver, status);
}
void renderFrame(const ViewState& state) {
    if (g_canvas != nullptr) {
        renderToCanvas(state);
    }
}

} // namespace test_hooks
#endif

} // namespace cluster_display

#else

namespace cluster_display {

bool init() {
    return true;
}

bool isReady() {
    return false;
}

void render(const ViewState&, bool) {}

} // namespace cluster_display

#endif
