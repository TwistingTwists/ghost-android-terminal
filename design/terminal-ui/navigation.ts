import { COLUMN, ROW, Sketch, c, finish } from "./kit"
import type { Shape, Variant } from "./kit"
import { rail } from "./variants/rail"
import { drawer } from "./variants/drawer"
import { tabs } from "./variants/tabs"
import { landscape } from "./variants/landscape"

/** Row order on the board. Each row is one navigation model, drawn at three states. */
export const variants: readonly Variant[] = [drawer, rail, tabs, landscape]

const columnTitles = [
  "Terminal · drawer closed",
  "Drawer open · swipe or tap",
  "Fullscreen · edge swipe",
]

/**
 * Three navigation models for switching sessions, compared at the three states that
 * matter: the idle terminal, the open sidebar, and immersive fullscreen.
 */
export function makeNavigationBoard() {
  const shapes: Shape[] = []
  const root = new Sketch(shapes)
  columnTitles.forEach((title, column) => root.label(column * COLUMN, 0, title, 22, c.header))
  variants.forEach((variant, row) => {
    const top = row * ROW + 54
    root.label(0, top, variant.title, 25, c.header)
    root.label(0, top + 32, variant.summary, 12, c.paperDim)
    variant.draw(root.at(0, top + 150))
  })
  return finish(shapes)
}
