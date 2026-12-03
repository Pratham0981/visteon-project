#include "cluster_display.h"

#include <cassert>
#include <cstdint>
#include <cstdio>
#include <vector>

namespace {

constexpr uint16_t kGuardSentinel = 0xA55AU;
constexpr size_t kGuardPixels = 4096U;

struct GuardedCanvas {
    int width{cluster_display::test_hooks::canvasWidth()};
    int height{cluster_display::test_hooks::canvasHeight()};
    std::vector<uint16_t> backing;

    GuardedCanvas()
        : backing(kGuardPixels + static_cast<size_t>(width) * static_cast<size_t>(height) + kGuardPixels,
                  kGuardSentinel) {
        clear(0x0000U);
    }

    uint16_t* data() { return backing.data() + kGuardPixels; }

    void clear(uint16_t color) {
        std::fill(data(), data() + static_cast<size_t>(width) * static_cast<size_t>(height), color);
    }

    uint16_t pixel(int x, int y) const {
        return backing[kGuardPixels + static_cast<size_t>(y) * static_cast<size_t>(width) + static_cast<size_t>(x)];
    }

    void assertGuardsIntact() const {
        for (size_t i = 0; i < kGuardPixels; ++i) {
            assert(backing[i] == kGuardSentinel);
            assert(backing[backing.size() - 1U - i] == kGuardSentinel);
        }
    }

    void assertAllPixelsEqual(uint16_t expected) const {
        const size_t total = static_cast<size_t>(width) * static_cast<size_t>(height);
        for (size_t i = 0; i < total; ++i) {
            assert(backing[kGuardPixels + i] == expected);
        }
    }
};

void testFillRectOffscreenDoesNotCorruptMemory() {
    GuardedCanvas canvas;
    cluster_display::test_hooks::setCanvas(canvas.data());

    // Previously each of these produced x0 > x1 or y0 > y1 and passed a negative
    // span to std::fill(), corrupting memory before/after the canvas.
    cluster_display::test_hooks::drawFilledRect(canvas.width, 10, 50, 20, 0xFFFFU);
    cluster_display::test_hooks::drawFilledRect(canvas.width + 100, 10, 50, 20, 0xFFFFU);
    cluster_display::test_hooks::drawFilledRect(10, canvas.height, 50, 20, 0xFFFFU);
    cluster_display::test_hooks::drawFilledRect(10, canvas.height + 100, 50, 20, 0xFFFFU);
    cluster_display::test_hooks::drawFilledRect(-100, 10, 50, 20, 0xFFFFU);
    cluster_display::test_hooks::drawFilledRect(10, -100, 50, 20, 0xFFFFU);

    canvas.assertGuardsIntact();
    canvas.assertAllPixelsEqual(0x0000U);

    // Partial overlap at right/bottom edge clips cleanly without touching guards.
    cluster_display::test_hooks::drawFilledRect(canvas.width - 5, canvas.height - 3, 20, 10, 0x1234U);
    canvas.assertGuardsIntact();
    assert(canvas.pixel(canvas.width - 1, canvas.height - 1) == 0x1234U);
    assert(canvas.pixel(canvas.width - 6, canvas.height - 1) == 0x0000U);
    assert(canvas.pixel(canvas.width - 1, canvas.height - 4) == 0x0000U);

    cluster_display::test_hooks::setCanvas(nullptr);
}

void testDrawTextClampsAndRejectsOffscreenOrigin() {
    GuardedCanvas canvas;
    cluster_display::test_hooks::setCanvas(canvas.data());

    // Offscreen origin returns early without drawing.
    cluster_display::test_hooks::drawTextLine(canvas.width, 10, "OFFSCREEN", 2, 0xFFFFU, canvas.width);
    cluster_display::test_hooks::drawTextLine(10, canvas.height, "OFFSCREEN", 2, 0xFFFFU, canvas.width);
    canvas.assertGuardsIntact();
    canvas.assertAllPixelsEqual(0x0000U);

    // Default maxWidthPx = kWidth when x > 0 previously allowed characters beyond kWidth.
    cluster_display::test_hooks::drawTextLine(canvas.width - 12, 10, "ABCDEFGHIJ", 2, 0xF800U, canvas.width);
    canvas.assertGuardsIntact();

    // Only the first character ('A', 10 px wide at scale 2) fits within kWidth - (kWidth - 12) = 12 px.
    bool drewFirstChar = false;
    for (int y = 10; y < 24; ++y) {
        for (int x = canvas.width - 12; x < canvas.width - 2; ++x) {
            if (canvas.pixel(x, y) == 0xF800U) {
                drewFirstChar = true;
            }
        }
        for (int x = canvas.width - 2; x < canvas.width; ++x) {
            assert(canvas.pixel(x, y) == 0x0000U);
        }
    }
    assert(drewFirstChar);

    cluster_display::test_hooks::setCanvas(nullptr);
}

void testUturnRightMirrorsUturnLeft() {
    GuardedCanvas leftCanvas;
    GuardedCanvas rightCanvas;

    const int boxX = 100;
    const int boxY = 120;
    const int boxSize = 128;
    const int cx = boxX + boxSize / 2;

    cluster_display::test_hooks::setCanvas(leftCanvas.data());
    cluster_display::test_hooks::drawManeuver(
        boxX, boxY, boxSize, nav_proto::NavManeuver::UTURN_LEFT, nav_proto::NavStatus::NAVIGATING);

    cluster_display::test_hooks::setCanvas(rightCanvas.data());
    cluster_display::test_hooks::drawManeuver(
        boxX, boxY, boxSize, nav_proto::NavManeuver::UTURN_RIGHT, nav_proto::NavStatus::NAVIGATING);

    leftCanvas.assertGuardsIntact();
    rightCanvas.assertGuardsIntact();

    bool differs = false;
    for (int y = boxY; y < boxY + boxSize; ++y) {
        for (int x = boxX; x < boxX + boxSize; ++x) {
            if (leftCanvas.pixel(x, y) != rightCanvas.pixel(x, y)) {
                differs = true;
                break;
            }
        }
        if (differs) {
            break;
        }
    }
    assert(differs);

    // Every pixel inside the symmetric icon region around cx must match its horizontal reflection.
    for (int y = boxY + 4; y < boxY + boxSize - 4; ++y) {
        for (int dx = -(boxSize / 2 - 4); dx <= (boxSize / 2 - 4); ++dx) {
            assert(rightCanvas.pixel(cx + dx, y) == leftCanvas.pixel(cx - dx, y));
        }
    }

    cluster_display::test_hooks::setCanvas(nullptr);
}

void testUtf8TransliterationAndFallbackGlyphs() {
    GuardedCanvas utf8Canvas;
    GuardedCanvas asciiCanvas;

    cluster_display::test_hooks::setCanvas(utf8Canvas.data());
    cluster_display::test_hooks::drawTextLine(
        20, 20, "Caf\xC3\xA9 \xE2\x80\x93 St. Mary\xE2\x80\x99s", 2, 0xFFFFU, utf8Canvas.width);

    cluster_display::test_hooks::setCanvas(asciiCanvas.data());
    cluster_display::test_hooks::drawTextLine(
        20, 20, "Cafe - St. Mary's", 2, 0xFFFFU, asciiCanvas.width);

    utf8Canvas.assertGuardsIntact();
    asciiCanvas.assertGuardsIntact();

    const size_t total = static_cast<size_t>(utf8Canvas.width) * static_cast<size_t>(utf8Canvas.height);
    for (size_t i = 0; i < total; ++i) {
        assert(utf8Canvas.data()[i] == asciiCanvas.data()[i]);
    }

    // Two 3-byte CJK codepoints must render as two '?' glyphs (not six blank spaces).
    utf8Canvas.clear(0x0000U);
    asciiCanvas.clear(0x0000U);

    cluster_display::test_hooks::setCanvas(utf8Canvas.data());
    cluster_display::test_hooks::drawTextLine(
        40, 60, "\xE6\x9D\xB1\xE4\xBA\xAC", 2, 0x3E7FU, utf8Canvas.width);

    cluster_display::test_hooks::setCanvas(asciiCanvas.data());
    cluster_display::test_hooks::drawTextLine(40, 60, "??", 2, 0x3E7FU, asciiCanvas.width);

    for (size_t i = 0; i < total; ++i) {
        assert(utf8Canvas.data()[i] == asciiCanvas.data()[i]);
    }

    // Malformed / truncated bytes advance cleanly and render '?' per bad sequence.
    utf8Canvas.clear(0x0000U);
    cluster_display::test_hooks::setCanvas(utf8Canvas.data());
    cluster_display::test_hooks::drawTextLine(40, 60, "\xFF\xC2", 2, 0x3E7FU, utf8Canvas.width);
    for (size_t i = 0; i < total; ++i) {
        assert(utf8Canvas.data()[i] == asciiCanvas.data()[i]);
    }

    cluster_display::test_hooks::setCanvas(nullptr);
}

void testStreetWrapAndNavStatsRender() {
    GuardedCanvas cLong;
    GuardedCanvas cExpected;

    cluster_display::ViewState vs{};
    vs.ble_ready = true;
    vs.ble_connected = true;
    vs.nav.status = nav_proto::NavStatus::NAVIGATING;
    vs.nav.maneuver = nav_proto::NavManeuver::RIGHT;
    vs.nav.dist_to_turn_m = 450;
    vs.nav.eta_min = 999;
    vs.nav.rem_dist_100m = 9999;
    vs.rx_ok = 99999;
    // Line 1 breaks at space index 18 (>= maxCols/2 == 17), leaving 40 chars on line 2
    // which exceeds maxCols (34) and truncates to 31 chars + "...".
    std::snprintf(vs.nav.street, sizeof(vs.nav.street),
                  "Old Country Avenue 1234567890123456789012345678901234567890");

    cluster_display::ViewState vsExpected = vs;
    std::snprintf(vsExpected.nav.street, sizeof(vsExpected.nav.street),
                  "Old Country Avenue 1234567890123456789012345678901...");

    cluster_display::test_hooks::setCanvas(cLong.data());
    cluster_display::test_hooks::renderFrame(vs);
    cluster_display::test_hooks::setCanvas(cExpected.data());
    cluster_display::test_hooks::renderFrame(vsExpected);
    cluster_display::test_hooks::setCanvas(nullptr);

    cLong.assertGuardsIntact();
    cExpected.assertGuardsIntact();

    const size_t total = static_cast<size_t>(cLong.width) * static_cast<size_t>(cLong.height);
    for (size_t i = 0; i < total; ++i) {
        assert(cLong.data()[i] == cExpected.data()[i]);
    }

    // Verify pixels exist on both wrapped street lines (y=286 and y=312 at scale=2) and navStats (y=392).
    bool hasLine1 = false;
    bool hasLine2 = false;
    bool hasStatsRightEdge = false;
    for (int x = 38; x < 454; ++x) {
        for (int y = 286; y < 300; ++y) {
            if (cLong.pixel(x, y) == 0xFFFFU) hasLine1 = true;
        }
        for (int y = 312; y < 326; ++y) {
            if (cLong.pixel(x, y) == 0xFFFFU) hasLine2 = true;
        }
        if (x > 300) {
            for (int y = 392; y < 406; ++y) {
                if (cLong.pixel(x, y) != 0x0863U && cLong.pixel(x, y) != 0x0000U) {
                    hasStatsRightEdge = true;
                }
            }
        }
    }
    assert(hasLine1);
    assert(hasLine2);
    assert(hasStatsRightEdge);
}

} // namespace

int main() {
    testFillRectOffscreenDoesNotCorruptMemory();
    testDrawTextClampsAndRejectsOffscreenOrigin();
    testUturnRightMirrorsUturnLeft();
    testUtf8TransliterationAndFallbackGlyphs();
    testStreetWrapAndNavStatsRender();
    std::printf("test_cluster_display: all checks passed (5/5).\n");
    return 0;
}
