import { Sketch, c } from "../kit"
import type { Variant } from "../kit"

const WIDE_WIDTH = 647
const WIDE_HEIGHT = 344
/** Rail keys and their geometry, matching the portrait boards. */
const KEYS = ["Esc", "Ctrl", "Tab", "←", "↓", "↑", "→"]

/** A landscape phone frame, returned as a surface with local 0..647 x 0..344 coordinates. */
function wide(sketch: Sketch, column: number, title: string, note: string): Sketch {
  const x = column * 394
  sketch.label(x, -62, title, 23, c.header)
  sketch.label(x, -30, note, 12, c.paperDim)
  sketch.box(x, 0, WIDE_WIDTH, WIDE_HEIGHT, c.shell, "#3d4b53")
  sketch.box(x + 8, 8, WIDE_WIDTH - 16, WIDE_HEIGHT - 16, c.shell)
  return sketch.at(x, 0)
}

function landscapeStatusRow(phone: Sketch, color: string = c.ink) {
  phone.label(608, 16, "10:42", 12, color)
}

function landscapeRail(phone: Sketch, top: number) {
  KEYS.forEach((key, index) =>
    phone.pill(296 + index * 45, top, 42, key, index === 1 ? c.active : c.chrome, index === 1 ? c.mint : c.ink),
  )
}

function landscapeDrawer(phone: Sketch, current: string) {
  phone.box(8, 40, 280, WIDE_HEIGHT - 48, c.chrome)
  phone.label(20, 50, "Sessions", 13, c.dim)
  phone.sessionRow(12, 74, 268, "Alpine", "Alpine · this phone", "Active", current === "Alpine", 48)
  phone.sessionRow(12, 128, 268, "Ubuntu", "Ubuntu · this phone", "Running", current === "Ubuntu", 48)
  phone.sessionRow(12, 182, 268, "Dev box", "SSH · devbox.local", "Exited (0)", false, 48)
  phone.pill(12, 240, 130, "+  New shell", c.mint, c.shell, 38, 13)
  phone.pill(150, 240, 130, "Distros", c.chrome, c.ink, 38, 13)
  phone.pill(12, 286, 268, "Exit fullscreen", c.chrome, c.mint, 34, 12)
  phone.label(20, 320, "Control · bridge", 11, c.dim)
}

export const landscape: Variant = {
  id: "landscape",
  title: "Landscape",
  summary: "At 600 dp the drawer is permanent and the terminal takes the rest of the width; fullscreen hides both.",
  draw(sketch) {
    const permanent = wide(sketch, 0, "Permanent drawer", "600 dp and wider: no gesture, the list is always there.")
    landscapeStatusRow(permanent)
    landscapeDrawer(permanent, "Alpine")
    permanent.label(296, 208, "~/work $ git status --short", 13, c.mint, true)
    permanent.label(296, 232, " M README.md", 13, c.dim, true)
    landscapeRail(permanent, 288)

    const switching = wide(sketch, 1, "Switching session", "Tap a row: the terminal swaps in place, grid resized.")
    landscapeStatusRow(switching)
    landscapeDrawer(switching, "Ubuntu")
    switching.label(296, 208, "~/work $ make -j4", 13, c.mint, true)
    switching.label(296, 232, "[3/12] linking ghostterm", 13, c.dim, true)
    landscapeRail(switching, 288)

    const immersive = wide(sketch, 2, "Fullscreen", "Bars hidden, drawer hidden, 24 dp edge strip brings it back.")
    immersive.label(296, 120, "~/work $ ls", 13, c.mint, true)
    immersive.label(296, 144, "docs/   scripts/   README.md", 13, c.dim, true)
    immersive.pill(34, 24, 132, "Exit", c.active, c.mint, 34, 13)
    immersive.box(8, 40, 16, WIDE_HEIGHT - 56, c.active, c.active)
    immersive.arrow(30, 170, 54, 0, c.mint)
    landscapeRail(immersive, 288)
  },
}
