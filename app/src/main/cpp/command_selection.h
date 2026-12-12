#pragma once
#include <ghostty/vt.h>
#include <string>

namespace terminal_selection {
std::string outside_viewport(GhosttyTerminal terminal, bool before);
bool begin(GhosttyTerminal terminal, const GhosttyGridRef& touched, GhosttySelection& selection);
std::string text(GhosttyTerminal terminal, bool automaticCommand);
}
