#pragma once
#include <ghostty/vt.h>
#include <optional>
#include <string>

namespace terminal_selection {
// Inclusive cell coordinates in the terminal's screen (including history).
// Keep coordinates, never borrowed grid refs, between selection edits.
struct Pane {
    uint16_t left, right;
    uint32_t top, bottom;
    bool clipsColumns = false;
    static std::optional<Pane> containing(GhosttyTerminal terminal, const GhosttyGridRef& cell);
    static std::optional<Pane> frozen(const uint16_t* cells, uint16_t cols, uint32_t rows, GhosttyPointCoordinate pos);
    bool clamp(GhosttyTerminal terminal, GhosttyGridRef& cell) const;
};
std::string outside_viewport(GhosttyTerminal terminal, bool before);
bool begin(GhosttyTerminal terminal, const GhosttyGridRef& touched, GhosttySelection& selection,
           std::optional<Pane>& pane);
std::string text(GhosttyTerminal terminal, bool automaticCommand, const std::optional<Pane>& pane);
}
