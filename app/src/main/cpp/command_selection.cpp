#include "command_selection.h"
#include <algorithm>
#include <string_view>

namespace terminal_selection {
namespace {
enum class Prompt { none, primary, continuation };

struct Line {
    GhosttySelection range{};
    GhosttyGridRef input{};
    uint32_t first = 0, last = 0;
    Prompt prompt = Prompt::none;
    bool fillsWidth = false;
    bool hasText = true;
};

bool screenPoint(GhosttyTerminal term, const GhosttyGridRef& ref, GhosttyPointCoordinate& pos) {
    return ghostty_terminal_point_from_grid_ref(term, &ref, GHOSTTY_POINT_TAG_SCREEN, &pos) == GHOSTTY_SUCCESS;
}

bool at(GhosttyTerminal term, uint16_t x, uint32_t y, GhosttyGridRef& ref) {
    GhosttyPoint p{};
    p.tag = GHOSTTY_POINT_TAG_SCREEN;
    p.value.coordinate = {x, y};
    ref.size = sizeof(ref);
    return ghostty_terminal_grid_ref(term, p, &ref) == GHOSTTY_SUCCESS;
}

// Inspect only the visible grid on long press. A T junction can continue
// a vertical wall without splitting the pane on both sides of it.
char32_t glyph(GhosttyTerminal term, uint16_t x, uint32_t y) {
    GhosttyGridRef ref{};
    GhosttyCell cell{};
    uint32_t cp = 0;
    if (at(term, x, y, ref) && ghostty_grid_ref_cell(&ref, &cell) == GHOSTTY_SUCCESS)
        ghostty_cell_get(cell, GHOSTTY_CELL_DATA_CODEPOINT, &cp);
    return cp;
}

bool vertical(char32_t cp) {
    return std::u32string_view(U"│┃║├┤┼┣┫╋╠╣╬").find(cp) != std::u32string_view::npos;
}

bool horizontal(char32_t cp) {
    return std::u32string_view(U"─━═┬┴┼┳┻╋╦╩╬").find(cp) != std::u32string_view::npos;
}

template <class ReadCell>
std::optional<Pane> inferPane(uint16_t cols, uint32_t first, uint32_t last,
                              GhosttyPointCoordinate pos, ReadCell read) {
    Pane bounds{0, static_cast<uint16_t>(cols - 1), first, last};
    bool found = false;
    for (int direction : {-1, 1}) {
        for (int x = pos.x + direction; x >= 0 && x < cols; x += direction) {
            if (!vertical(read(x, pos.y))) continue;
            uint32_t top = pos.y, bottom = pos.y;
            while (top > first && vertical(read(x, top - 1))) --top;
            while (bottom < last && vertical(read(x, bottom + 1))) ++bottom;
            // Require a repeated divider or a short wall joined at both ends.
            if (bottom - top < 2 &&
                !(top > first && bottom < last &&
                  std::u32string_view(U"┌┐┬╭╮╔╗╦┏┓┳").find(read(x, top - 1)) != std::u32string_view::npos &&
                  std::u32string_view(U"└┘┴╰╯╚╝╩┗┛┻").find(read(x, bottom + 1)) != std::u32string_view::npos))
                continue;
            if (direction < 0) bounds.left = x + 1;
            else bounds.right = x - 1;
            bounds.top = std::max(bounds.top, top);
            bounds.bottom = std::min(bounds.bottom, bottom);
            found = true;
            break;
        }
    }
    bounds.clipsColumns = found;
    // Only a rule spanning this pane counts. A horizontal split in a
    // neighboring pane or a few box characters in ordinary output do not.
    auto rule = [&](uint32_t row) {
        if (bounds.right - bounds.left < 2 || !horizontal(read(pos.x, row))) return false;
        for (int x = bounds.left; x <= bounds.right; ++x)
            if (!horizontal(read(x, row))) return false;
        return true;
    };
    for (uint32_t row = pos.y; row > bounds.top; --row) {
        if (rule(row - 1)) {
            bounds.top = row;
            found = true;
            break;
        }
    }
    for (uint32_t row = pos.y; row < bounds.bottom; ++row) {
        if (rule(row + 1)) {
            bounds.bottom = row;
            found = true;
            break;
        }
    }
    return found ? std::optional<Pane>(bounds) : std::nullopt;
}

std::optional<Pane> paneAt(GhosttyTerminal term, GhosttyPointCoordinate pos) {
    GhosttyTerminalScrollbar bar{};
    uint16_t cols = 0;
    if (ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_SCROLLBAR, &bar) != GHOSTTY_SUCCESS ||
        ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_COLS, &cols) != GHOSTTY_SUCCESS ||
        !bar.len || !cols || pos.y < bar.offset || pos.y >= bar.offset + bar.len) return {};
    const uint32_t first = bar.offset, last = bar.offset + bar.len - 1;
    return inferPane(cols, first, last, pos, [term](uint16_t x, uint32_t y) { return glyph(term, x, y); });
}

std::optional<Line> lineAt(GhosttyTerminal term, const GhosttyGridRef& ref) {
    Line line;
    GhosttyTerminalSelectLineOptions options{};
    options.size = sizeof(options);
    options.ref = ref;
    line.range.size = sizeof(line.range);
    if (ghostty_terminal_select_line(term, &options, &line.range) != GHOSTTY_SUCCESS) return {};
    GhosttyPointCoordinate start{}, end{};
    if (!screenPoint(term, line.range.start, start) || !screenPoint(term, line.range.end, end)) return {};
    line.first = start.y;
    line.last = end.y;

    uint16_t cols = 0;
    ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_COLS, &cols);
    line.fillsWidth = end.x + 1 == cols;
    // Read the first physical row. Keep column indices, including wide-cell spacers.
    std::u32string prefix;
    GhosttyRowSemanticPrompt rowType = GHOSTTY_ROW_SEMANTIC_NONE;
    for (uint16_t x = 0; x < cols; ++x) {
        GhosttyGridRef cellRef{};
        GhosttyCell cell{};
        if (!at(term, x, start.y, cellRef) || ghostty_grid_ref_cell(&cellRef, &cell) != GHOSTTY_SUCCESS) break;
        if (x == 0) {
            GhosttyRow row{};
            ghostty_grid_ref_row(&cellRef, &row);
            ghostty_row_get(row, GHOSTTY_ROW_DATA_SEMANTIC_PROMPT, &rowType);
        }
        uint32_t cp = 0;
        ghostty_cell_get(cell, GHOSTTY_CELL_DATA_CODEPOINT, &cp);
        prefix.push_back(cp ? cp : U' ');
        GhosttyCellSemanticContent type = GHOSTTY_CELL_SEMANTIC_OUTPUT;
        ghostty_cell_get(cell, GHOSTTY_CELL_DATA_SEMANTIC_CONTENT, &type);
        if (type == GHOSTTY_CELL_SEMANTIC_INPUT) {
            line.prompt = rowType == GHOSTTY_ROW_SEMANTIC_PROMPT ? Prompt::primary : Prompt::continuation;
            line.input = cellRef;
            return line;
        }
    }
    const auto sep = prefix.find_first_of(U"$#%❯>");
    if (sep == std::u32string::npos || sep + 1 >= prefix.size() || prefix[sep + 1] != U' ') return line;
    auto head = prefix.substr(0, sep);
    while (!head.empty() && head.back() == U' ') head.pop_back();
    if (prefix[sep] == U'>') {
        // Default PS2 in sh, and zsh's %_> prompt (e.g. "dquote> " or "for> ").
        if (head.find_first_not_of(U"abcdefghijklmnopqrstuvwxyz0123456789-_ ") != std::u32string::npos) return line;
        line.prompt = Prompt::continuation;
    } else {
        // Bare prompts, root@host:path#, working-directory prompts and [user@host dir]$.
        if (!head.empty() && head.front() != U'[' && head.find_first_of(U"/~@:") == std::u32string::npos) return line;
        line.prompt = Prompt::primary;
    }
    const unsigned input = sep + 2;
    const auto y = start.y + input / cols;
    line.hasText = y < end.y || (y == end.y && input % cols <= end.x);
    if (!line.hasText) {
        line.input = line.range.end;
        if (line.prompt == Prompt::primary) line.prompt = Prompt::none;
    } else if (!at(term, input % cols, y, line.input)) {
        line.prompt = Prompt::none;
    }
    return line;
}

std::optional<Line> lineAtRow(GhosttyTerminal term, uint32_t y) {
    GhosttyGridRef ref{};
    return at(term, 0, y, ref) ? lineAt(term, ref) : std::nullopt;
}

// ash can emit an explicit CRLF at the right margin while editing a long
// command. Ghostty then sees two logical lines. Only join these rows after
// finding a shell prompt at the start of the command.
bool follows(const Line& previous, const Line& current) {
    return current.prompt == Prompt::continuation ||
        (previous.fillsWidth && current.prompt == Prompt::none);
}

std::string format(GhosttyTerminal term, const GhosttySelection& range) {
    GhosttyTerminalSelectionFormatOptions options{};
    options.size = sizeof(options);
    options.emit = GHOSTTY_FORMATTER_FORMAT_PLAIN;
    options.unwrap = options.trim = true;
    options.selection = &range;
    uint8_t* bytes = nullptr;
    size_t len = 0;
    if (ghostty_terminal_selection_format_alloc(term, nullptr, options, &bytes, &len) != GHOSTTY_SUCCESS) return {};
    std::string result;
    if (len) result.assign(reinterpret_cast<char*>(bytes), len);
    ghostty_free(nullptr, bytes, len);
    return result;
}
} // namespace

// Format only rows outside the viewport. The Kotlin side already owns the last
// published frame, which can differ from a partially repainted live grid.
std::string outside_viewport(GhosttyTerminal term, bool before) {
    GhosttyTerminalScrollbar bar{};
    uint16_t columns = 0;
    if (ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_SCROLLBAR, &bar) != GHOSTTY_SUCCESS ||
        ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_COLS, &columns) != GHOSTTY_SUCCESS ||
        !columns) return {};
    const auto first = before ? 0 : bar.offset + bar.len;
    const auto end = before ? bar.offset : bar.total;
    if (end <= first) return {};
    GhosttySelection range{};
    range.size = sizeof(range);
    if (!at(term, 0, first, range.start) || !at(term, columns - 1, end - 1, range.end)) return {};
    return format(term, range);
}

std::optional<Pane> Pane::frozen(const uint16_t* cells, uint16_t cols, uint32_t rows, GhosttyPointCoordinate pos) {
    if (pos.x >= cols || pos.y >= rows) return {};
    return inferPane(cols, 0, rows - 1, pos, [=](uint16_t x, uint32_t y) { return cells[y * cols + x]; });
}

std::optional<Pane> Pane::containing(GhosttyTerminal term, const GhosttyGridRef& cell) {
    GhosttyPointCoordinate pos{};
    return screenPoint(term, cell, pos) ? paneAt(term, pos) : std::nullopt;
}

bool Pane::clamp(GhosttyTerminal term, GhosttyGridRef& cell) const {
    GhosttyPointCoordinate pos{};
    return screenPoint(term, cell, pos) &&
        at(term, std::clamp(pos.x, left, right), std::clamp(pos.y, top, bottom), cell);
}

bool begin(GhosttyTerminal term, const GhosttyGridRef& touched, GhosttySelection& selection,
           std::optional<Pane>& pane) {
    GhosttyPointCoordinate pos{};
    pane = screenPoint(term, touched, pos) ? paneAt(term, pos) : std::nullopt;
    // Full-width panes retain the shell's normal prompt and wrapping
    // semantics. A side-by-side layout has no reliable per-pane wrap bit.
    selection.start = selection.end = touched;
    auto line = lineAt(term, touched);
    if (pane && (pane->clipsColumns || !line || line->first < pane->top || line->last > pane->bottom)) {
        if (at(term, pane->left, pos.y, selection.start) && at(term, pane->right, pos.y, selection.end))
            return false;
        pane.reset();
        selection.start = selection.end = touched;
    }
    if (!line) return false;
    selection = line->range;
    while (line->prompt != Prompt::primary && line->first > (pane ? pane->top : 0)) {
        auto prev = lineAtRow(term, line->first - 1);
        if (!prev || (pane && prev->first < pane->top) || prev->last >= line->first || !follows(*prev, *line)) break;
        line = prev;
    }
    if (line->prompt != Prompt::primary) return false;
    selection.start = line->input;
    selection.end = line->range.end;
    while (auto next = lineAtRow(term, line->last + 1)) {
        if ((pane && next->last > pane->bottom) || next->last <= line->last || !follows(*line, *next)) break;
        selection.end = next->range.end;
        line = next;
    }
    return true;
}

std::string text(GhosttyTerminal term, bool automaticCommand, const std::optional<Pane>& pane) {
    GhosttySelection selection{};
    selection.size = sizeof(selection);
    if (ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_SELECTION, &selection) != GHOSTTY_SUCCESS) return {};
    if (pane && pane->clipsColumns) {
        GhosttyPointCoordinate start{}, end{};
        if (!screenPoint(term, selection.start, start) || !screenPoint(term, selection.end, end)) return {};
        if (start.y > end.y || (start.y == end.y && start.x > end.x)) std::swap(start, end);
        // Keep partial first and last rows, just like a linear selection,
        // but format the intervening rows only between the two walls.
        std::string result;
        for (auto y = start.y; y <= end.y; ++y) {
            if (!at(term, y == start.y ? start.x : pane->left, y, selection.start) ||
                !at(term, y == end.y ? end.x : pane->right, y, selection.end)) return {};
            if (y != start.y) result += "\n";
            result += format(term, selection);
        }
        return result;
    }
    if (automaticCommand) {
        GhosttyPointCoordinate end{};
        auto line = lineAt(term, selection.start);
        if (line && screenPoint(term, selection.end, end) && line->last < end.y) {
            auto part = selection;
            part.end = line->range.end;
            std::string result = format(term, part);
            while (line->last < end.y) {
                auto next = lineAtRow(term, line->last + 1);
                if (!next || next->last <= line->last || !follows(*line, *next)) return format(term, selection);
                const bool continuation = next->prompt == Prompt::continuation;
                part.start = continuation ? next->input : next->range.start;
                part.end = next->last >= end.y ? selection.end : next->range.end;
                if (continuation) result += "\n";
                if (next->hasText) result += format(term, part);
                line = next;
            }
            return result;
        }
    }
    return format(term, selection);
}
} // namespace terminal_selection
