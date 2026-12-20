#pragma once
#include <ghostty/vt.h>
#include <optional>
#include <string>
#include <vector>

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

// One visible row of a selection after ordering the endpoints and clipping
// both axes to the pane. Columns are inclusive cell columns.
struct RowSpan {
    uint32_t row;
    uint16_t start;
    uint16_t end;
};

std::vector<RowSpan> rowSpans(uint16_t columns, uint16_t startColumn, uint32_t startRow,
                              uint16_t endColumn, uint32_t endRow, const Pane* pane);
std::string outside_viewport(GhosttyTerminal terminal, bool before);
bool begin(GhosttyTerminal terminal, const GhosttyGridRef& touched, GhosttySelection& selection,
           std::optional<Pane>& pane);
std::string text(GhosttyTerminal terminal, bool automaticCommand, const std::optional<Pane>& pane);
}
