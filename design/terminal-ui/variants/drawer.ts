import { COLUMN, Sketch, c } from "../kit"
import type { Variant } from "../kit"

const keys = ["Esc", "Ctrl", "Tab", "←", "↓", "↑", "→"]

const output = {
  Alpine: ["~/work $ ls", "docs/   scripts/   README.md", "~/work $ rg -n 'timeout' config.toml", "12:timeout = 30", "28:connect_timeout = 10"],
  Ubuntu: ["~/work $ git status --short", " M README.md", "?? scripts/check.sh"],
}

const running: readonly [name: string, detail: string, state: string][] = [
  ["Alpine", "Alpine · this phone", "Active"],
  ["Ubuntu", "Ubuntu · this phone", "Running"],
]

const exited: readonly [name: string, detail: string, state: string][] = [
  ["Dev box", "SSH · devbox.local", "Exited (0)"],
]

/** A menu glyph in the terminal header, the tap target that opens the drawer. */
function menuButton(phone: Sketch) {
  phone.box(20, 46, 16, 2, c.ink, c.ink, false)
  phone.box(20, 51, 16, 2, c.ink, c.ink, false)
  phone.box(20, 56, 16, 2, c.ink, c.ink, false)
  phone.label(46, 42, "Alpine", 17, c.ink)
  phone.pill(246, 42, 82, "Reader", c.chrome, c.ink, 30, 12)
}

/**
 * The drawer panel: running sessions, exited sessions, then the mode shortcuts.
 * `Exit fullscreen` sits in the panel itself, so fullscreen never needs the header back.
 */
function drawerPanel(phone: Sketch) {
  phone.box(8, 8, 280, 631, c.chrome)
  phone.label(24, 26, "Sessions", 13, c.dim)
  phone.label(258, 24, "✕", 14, c.dim)
  phone.label(24, 48, "Running", 11, c.dim)
  running.forEach(([name, detail, state], index) =>
    phone.sessionRow(14, 64 + index * 60, 268, name, detail, state, index === 0, 56),
  )
  phone.label(24, 190, "Exited", 11, c.dim)
  exited.forEach(([name, detail, state], index) =>
    phone.sessionRow(14, 206 + index * 60, 268, name, detail, state, false, 56),
  )
  phone.pill(14, 276, 130, "+  New shell", c.mint, c.shell, 40, 13)
  phone.pill(152, 276, 130, "Distros", c.chrome, c.ink, 40, 13)
  phone.pill(14, 324, 268, "Exit fullscreen", c.chrome, c.mint, 36, 12)
  phone.divider(14, 372, 268)
  phone.label(20, 382, "Control · Android bridge", 11, c.dim)
  phone.label(20, 402, "Reader · snapshot", 11, c.dim)
}

/** Fullscreen keeps one exit and an edge strip, so switching never needs the drawer first. */
function fullscreen(phone: Sketch) {
  phone.terminal(40, [...output.Ubuntu, "~/work $"])
  phone.pill(236, 20, 88, "Exit", c.active, c.mint, 34, 13)
  phone.box(8, 8, 14, 631, c.active, c.active)
  phone.arrow(28, 320, 40, 0, c.mint)
  phone.label(28, 352, "drawer", 11, c.dim)
}

export const drawer: Variant = {
  id: "drawer",
  title: "Drawer",
  summary: "A modal drawer from the left edge. One surface hides the terminal until a session is picked.",
  draw(sketch) {
    const closed = sketch.phone(0, 0, "Drawer closed", "The terminal keeps one menu button beside the session name.")
    closed.statusBar()
    menuButton(closed)
    closed.divider(8, 84, 328)
    closed.terminal(100, [...output.Alpine, "~/work $"])
    closed.rail(556, keys, 1)
    closed.homeIndicator()

    const open = sketch.phone(COLUMN, 0, "Drawer open", "Swipe or tap the menu button: a scrim, then the session list.")
    open.statusBar()
    open.box(8, 8, 328, 631, c.scrim)
    open.box(288, 8, 48, 631, "#0c1013")
    drawerPanel(open)
    open.homeIndicator()

    const immersive = sketch.phone(COLUMN * 2, 0, "Fullscreen", "Bars and drawer hidden; the edge strip opens the drawer without exiting.")
    fullscreen(immersive)
    immersive.rail(556, keys, 1)
    immersive.homeIndicator()
  },
}
