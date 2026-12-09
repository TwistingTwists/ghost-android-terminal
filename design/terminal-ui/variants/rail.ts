import { COLUMN, Sketch, c } from "../kit"
import type { Variant } from "../kit"
import { thumbKeys } from "../concepts"

/** Session icons in rail order. The glyph stands in for the session's terminal. */
const sessions = [
  { name: "Alpine", glyph: "A", detail: "Alpine · local", state: "Active" },
  { name: "Ubuntu", glyph: "U", detail: "Ubuntu · local", state: "Running" },
  { name: "Dev box", glyph: "D", detail: "SSH · devbox", state: "Exited (0)" },
] as const

/** One icon in the collapsed rail: 40 dp square, the active session in mint. */
function sessionIcon(phone: Sketch, y: number, glyph: string, active: boolean) {
  phone.box(12, y, 40, 40, active ? c.active : c.line, active ? c.mint : c.line)
  phone.label(27, y + 12, glyph, 15, active ? c.mint : c.ink)
}

/** Collapsed: a 48 dp strip of session icons that costs the terminal nothing once you stop looking. */
function collapsed(phone: Sketch) {
  phone.box(8, 44, 48, 526, c.chrome)
  sessions.forEach((session, index) => sessionIcon(phone, 56 + index * 52, session.glyph, index === 0))
  phone.box(20, 224, 24, 1, c.line, c.line, false)
  phone.box(12, 236, 40, 40, c.chrome, c.line)
  phone.label(27, 248, "+", 16, c.mint)
  phone.box(12, 508, 40, 40, c.chrome, c.line)
  phone.label(27, 520, "›", 16, c.dim)
}

/** Open: the same strip widens in place, so names, status and mode shortcuts are one tap away. */
function expanded(phone: Sketch) {
  phone.box(8, 44, 216, 580, c.chrome)
  phone.label(20, 58, "Sessions", 13, c.dim)
  phone.label(198, 56, "‹", 14, c.dim)
  phone.label(20, 70, "Running", 11, c.dim)
  sessions.slice(0, 2).forEach((session, index) =>
    phone.sessionRow(14, 84 + index * 56, 204, session.name, session.detail, session.state, index === 0, 50),
  )
  phone.label(20, 202, "Exited", 11, c.dim)
  sessions.slice(2).forEach((session) =>
    phone.sessionRow(14, 216, 204, session.name, session.detail, session.state, false, 50),
  )
  phone.pill(14, 280, 96, "+  New", c.mint, c.shell, 38, 12)
  phone.pill(118, 280, 100, "Distros", c.chrome, c.ink, 38, 12)
  phone.divider(14, 332, 204)
  phone.label(20, 342, "Reader · snapshot", 11, c.dim)
  phone.label(20, 362, "Control · bridge", 11, c.dim)
  phone.label(20, 382, "Manage · hosts", 11, c.dim)
  phone.label(20, 600, "Collapse  ‹", 12, c.mint)
}

export const rail: Variant = {
  id: "rail",
  title: "Rail",
  summary: "A persistent strip of session icons on the left edge. One tap switches; opening it widens the strip in place.",
  draw(sketch) {
    const idle = sketch.phone(0, 0, "Rail closed", "Every session is an icon in the strip; the active one is mint.")
    idle.statusBar()
    collapsed(idle)
    idle.divider(64, 68, 264)
    idle.at(56).terminal(88, ["~/work $ ls", "docs/   scripts/", "~/work $ rg timeout", "12:timeout = 30", "~/work $"])
    idle.box(142, 186, 2, 15, c.mint, c.mint, false)
    idle.rail(584, thumbKeys, 1)
    idle.homeIndicator()

    const open = sketch.phone(COLUMN, 0, "Rail open", "The strip widens in place: names, status, mode shortcuts. The terminal pays 108 dp.")
    open.statusBar()
    expanded(open)
    open.at(208).terminal(84, ["~/work $ ls", "docs/", "scripts/", "~/work $"])
    open.box(308, 158, 2, 15, c.mint, c.mint, false)
    open.homeIndicator()

    const immersive = sketch.phone(COLUMN * 2, 0, "Fullscreen", "The rail stays slim when the bars go, so a switch never needs an exit first.")
    immersive.box(8, 8, 48, 540, c.chrome)
    sessions.forEach((session, index) => sessionIcon(immersive, 64 + index * 52, session.glyph, index === 0))
    immersive.box(12, 500, 40, 40, c.chrome, c.line)
    immersive.label(27, 512, "›", 16, c.dim)
    immersive.pill(250, 18, 74, "Exit", c.active, c.mint, 30, 12)
    immersive.at(56).terminal(64, ["~/work $ ls", "docs/", "scripts/", "~/work $"], "~/work $ ls")
    immersive.box(156, 138, 2, 15, c.mint, c.mint, false)
    immersive.rail(556, thumbKeys, 1)
    immersive.homeIndicator()
  },
}
