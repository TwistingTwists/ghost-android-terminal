#pragma once
#include <ghostty/vt.h>
#include <string>

namespace terminal_selection {
bool begin(GhosttyTerminal terminal, const GhosttyGridRef& touched, GhosttySelection& selection);
std::string text(GhosttyTerminal terminal, bool automaticCommand);
}
