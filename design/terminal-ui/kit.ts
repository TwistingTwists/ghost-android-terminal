import { convertToExcalidrawElements } from "@excalidraw/excalidraw"

type Converted = Parameters<typeof convertToExcalidrawElements>
export type Shape = NonNullable<Converted[0]>[number]

/** The 0.1.14 graphite palette, shared with the app and the other boards. */
export const c = {
  shell: "#101418",
  chrome: "#1b2228",
  line: "#2d373f",
  ink: "#eaf0f3",
  dim: "#9caeb9",
  mint: "#a1e3cd",
  key: "#39434d",
  active: "#2b4944",
  scrim: "#0b0e11",
  paper: "#f8f7f3",
  paperInk: "#222b34",
  paperDim: "#596672",
  header: "#23323b",
} as const

/** Phone frame size and the grid the navigation board lays variants on. */
/** One comparable navigation model, drawn as a row of phones on the navigation board. */
export type Variant = {
  id: string
  title: string
  summary: string
  /** Draw one phone per column at x = 0, COLUMN, COLUMN * 2, then anything below them. */
  draw: (sketch: Sketch) => void
}

export const PHONE_WIDTH = 344
export const PHONE_HEIGHT = 647
export const COLUMN = 394
export const ROW = 840

/**
 * Drawing surface for one column of sketches.
 *
 * Coordinates are phone-local: `x` 0..344, `y` 0..647, with the content inset at
 * 8..336. `at()` returns a child surface with a translated origin, so a variant
 * can draw one phone per column without repeating offsets.
 */
export class Sketch {
  constructor(
    private readonly shapes: Shape[],
    private readonly originX = 0,
    private readonly originY = 0,
  ) {}

  at(dx: number, dy = 0): Sketch {
    return new Sketch(this.shapes, this.originX + dx, this.originY + dy)
  }

  get elements(): readonly Shape[] {
    return this.shapes
  }

  box(x: number, y: number, width: number, height: number, fill: string, stroke = fill, round = true): void {
    this.shapes.push({
      type: "rectangle",
      x: this.originX + x,
      y: this.originY + y,
      width,
      height,
      backgroundColor: fill,
      strokeColor: stroke,
      strokeWidth: 1,
      fillStyle: "solid",
      roughness: 0,
      roundness: round ? { type: 3 } : null,
    })
  }

  outline(x: number, y: number, width: number, height: number, stroke: string, strokeWidth = 1, round = true): void {
    this.shapes.push({
      type: "rectangle",
      x: this.originX + x,
      y: this.originY + y,
      width,
      height,
      backgroundColor: "transparent",
      strokeColor: stroke,
      strokeWidth,
      fillStyle: "solid",
      roughness: 0,
      roundness: round ? { type: 3 } : null,
    })
  }

  label(x: number, y: number, text: string, size = 15, color: string = c.ink, mono = false): void {
    this.shapes.push({
      type: "text",
      x: this.originX + x,
      y: this.originY + y,
      text,
      fontSize: size,
      fontFamily: mono ? 3 : 2,
      strokeColor: color,
      roughness: 0,
    })
  }

  pill(
    x: number,
    y: number,
    width: number,
    text: string,
    fill: string = c.line,
    textColor: string = c.ink,
    height = 32,
    size = 13,
  ): void {
    this.box(x, y, width, height, fill)
    this.label(x + 10, y + (height - size) / 2 - 1, text, size, textColor)
  }

  divider(x: number, y: number, width: number, color = c.line): void {
    this.box(x, y, width, 1, color, color, false)
  }

  dot(x: number, y: number, radius: number, color: string): void {
    this.shapes.push({
      type: "ellipse",
      x: this.originX + x - radius,
      y: this.originY + y - radius,
      width: radius * 2,
      height: radius * 2,
      backgroundColor: color,
      strokeColor: color,
      strokeWidth: 1,
      fillStyle: "solid",
      roughness: 0,
    })
  }

  /** A single arrow, for swipe and drag direction hints. */
  arrow(x: number, y: number, dx: number, dy: number, color = c.mint): void {
    this.shapes.push({
      type: "arrow",
      x: this.originX + x,
      y: this.originY + y,
      width: dx,
      height: dy,
      strokeColor: color,
      strokeWidth: 2,
      roughness: 0,
      endArrowhead: "arrow",
      roundness: null,
    })
  }

  /**
   * Draw a titled phone frame and return its content surface, so a variant draws
   * inside the phone with local coordinates.
   */
  phone(x: number, y: number, title: string, note: string): Sketch {
    this.label(x, y - 62, title, 23, c.header)
    // A note longer than the 344 dp column would bleed into the next phone, so it wraps here.
    wrap(note, 46).slice(0, 2).forEach((line, index) => this.label(x, y - 34 + index * 15, line, 11, c.paperDim))
    this.box(x, y, PHONE_WIDTH, PHONE_HEIGHT, c.shell, "#3d4b53")
    this.box(x + 8, y + 8, PHONE_WIDTH - 16, PHONE_HEIGHT - 16, c.shell)
    return this.at(x, y)
  }

  /** Android status row: clock on the left, signal and battery on the right. */
  statusBar(color: string = c.ink): void {
    this.label(24, 25, "10:42", 12, color)
    this.box(278, 31, 3, 4, color, color, false)
    this.box(283, 29, 3, 6, color, color, false)
    this.box(288, 26, 3, 9, color, color, false)
    this.box(299, 26, 17, 9, "transparent", color, false)
    this.box(301, 28, 12, 5, color, color, false)
  }

  homeIndicator(y = 632, color = "#788791"): void {
    this.box(126, y, 92, 4, color, color, true)
  }

  /** Monospace terminal output at the standard 24 px leading, starting under `top`. */
  terminal(top: number, lines: readonly string[], prompt = "~/work $", color: string = c.dim): void {
    lines.forEach((line, index) =>
      this.label(20, top + index * 24, line, 13, line === prompt ? c.mint : color, true),
    )
  }

  /** A session row on a drawer or sheet surface: status dot, name, detail, state. */
  sessionRow(
    x: number,
    y: number,
    width: number,
    name: string,
    detail: string,
    state: string,
    selected = false,
    height = 56,
  ): void {
    this.box(x, y, width, height, selected ? c.active : c.chrome)
    this.dot(x + 16, y + 16, 3, selected ? c.mint : c.dim)
    this.label(x + 28, y + 9, name, 15, selected ? c.mint : c.ink)
    this.label(x + 28, y + 30, detail, 11, c.dim)
    this.label(x + width - 74, y + 20, state, 11, selected ? c.mint : c.dim)
  }

  /** The thumb rail along the bottom of the terminal. */
  rail(top: number, keys: readonly string[], latched = 1): void {
    keys.forEach((key, index) =>
      this.pill(16 + index * 45, top, 42, key, index === latched ? c.active : c.chrome, index === latched ? c.mint : c.ink),
    )
  }
}

/** Greedy word wrap, used for the one-line notes under each phone. */
function wrap(text: string, width: number): readonly string[] {
  const lines: string[] = []
  let line = ""
  for (const word of text.split(" ")) {
    if (line && line.length + word.length + 1 > width) {
      lines.push(line)
      line = word
    } else {
      line = line ? `${line} ${word}` : word
    }
  }
  if (line) lines.push(line)
  return lines
}

/** Finish a sketch into Excalidraw elements. */
export function finish(shapes: readonly Shape[]) {
  return convertToExcalidrawElements([...shapes], { regenerateIds: false })
}
