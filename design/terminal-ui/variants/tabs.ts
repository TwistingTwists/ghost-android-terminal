import { COLUMN, Sketch, c } from "../kit"
import type { Variant } from "../kit"

const keys = ["Esc", "Ctrl", "Tab", "←", "↓", "↑", "→"]

const tabNames = ["Alpine", "Ubuntu", "Dev box"] as const

const output = {
  Alpine: ["~/work $ ls", "docs/   scripts/   README.md"],
  Ubuntu: ["~/work $ git status", " M README.md"],
  "Dev box": ["~/service $ tail app.log", "10:42  Queue empty"],
}

/** Card previews stay inside the 146 px card; the terminal keeps the full lines. */
const preview = {
  Alpine: ["~/work $ ls", "docs/  scripts/"],
  Ubuntu: ["~/work $ git", " M README.md"],
  "Dev box": ["~/service $ tail", "10:42  Queue empty"],
}

/** The tab strip: three live sessions and one new-tab action, with the active tab raised. */
function tabStrip(phone: Sketch) {
  phone.box(8, 36, 328, 42, c.chrome)
  tabNames.forEach((name, index) => {
    const x = 16 + index * 76
    const active = index === 0
    if (active) phone.box(x - 6, 40, 70, 34, c.active)
    phone.label(x, 48, name, 13, active ? c.mint : c.dim)
  })
  phone.label(288, 46, "+", 16, c.mint)
  phone.label(314, 48, "⋯", 14, c.dim)
}

/** One tab preview card: a title, a status dot, two snapshot lines and the state. */
function card(phone: Sketch, x: number, y: number, name: string, state: string, lines: readonly string[]) {
  const active = state === "Active"
  phone.box(x, y, 146, 110, active ? c.active : c.shell, c.line)
  phone.dot(x + 12, y + 16, 3, state.startsWith("Exited") ? c.dim : active ? c.mint : c.dim)
  phone.label(x + 23, y + 9, name, 13, active ? c.mint : c.ink)
  lines.slice(0, 2).forEach((line, index) => phone.label(x + 12, y + 38 + index * 20, line, 10, c.dim, true))
  phone.label(x + 12, y + 88, state, 10, active ? c.mint : c.dim)
}

/** Fullscreen hides the tab strip; a swipe from the top edge brings the tabs back. */
function fullscreen(phone: Sketch) {
  phone.box(8, 8, 328, 14, c.active, c.active)
  phone.label(20, 10, "tabs", 11, c.mint)
  phone.arrow(172, 22, 0, 12, c.mint)
  phone.pill(236, 30, 88, "Exit", c.active, c.mint, 32, 13)
  phone.terminal(76, [...output["Dev box"], "~/service $"])
}

export const tabs: Variant = {
  id: "tabs",
  title: "Tabs",
  summary: "Sessions as tabs across the top; the tab overview keeps a live preview of each, over the page.",
  draw(sketch) {
    const closed = sketch.phone(0, 0, "Tabs closed", "A tab strip sits over the terminal; the active tab owns the page.")
    closed.statusBar()
    tabStrip(closed)
    closed.pill(166, 86, 66, "Reader", c.chrome, c.ink, 30, 12)
    closed.pill(238, 86, 90, "Fullscreen", c.chrome, c.ink, 30, 12)
    closed.divider(8, 124, 328)
    closed.terminal(140, [...output.Alpine, "~/work $"])
    closed.rail(556, keys, 1)
    closed.homeIndicator()

    const open = sketch.phone(COLUMN, 0, "Tab overview", "Tap a tab for its card; the overflow holds the mode shortcuts.")
    open.statusBar()
    tabStrip(open)
    open.terminal(100, [...output.Alpine, "~/work $"])
    open.box(228, 78, 100, 100, c.chrome, c.line)
    open.label(240, 86, "Distros", 11, c.ink)
    open.label(240, 116, "Control", 11, c.ink)
    open.label(240, 146, "Exit fullscreen", 11, c.mint)
    open.box(8, 300, 328, 324, c.chrome, c.line)
    open.box(152, 310, 40, 4, c.line, c.line)
    open.label(24, 324, "Tabs", 18, c.ink)
    open.label(306, 326, "✕", 14, c.dim)
    card(open, 20, 360, "Alpine", "Active", preview.Alpine)
    card(open, 178, 360, "Ubuntu", "Running", preview.Ubuntu)
    card(open, 20, 480, "Dev box", "Exited (0)", preview["Dev box"])
    open.outline(178, 480, 146, 110, c.line)
    open.label(234, 500, "+", 22, c.mint)
    open.label(216, 532, "New tab", 13, c.dim)
    open.homeIndicator()

    const immersive = sketch.phone(COLUMN * 2, 0, "Fullscreen", "The tab strip is hidden; a downward swipe from the top edge reveals it.")
    fullscreen(immersive)
    immersive.rail(556, keys, 1)
    immersive.homeIndicator()
  },
}
