import { convertToExcalidrawElements } from "@excalidraw/excalidraw"
import { concepts, letters, output, thumbKeys } from "./concepts"
import type { Concept, Mode } from "./concepts"

type Shape = NonNullable<Parameters<typeof convertToExcalidrawElements>[0]>[number]

const c = {
  shell: "#101418", chrome: "#1b2228", line: "#2d373f", ink: "#eaf0f3",
  dim: "#9caeb9", mint: "#a1e3cd", key: "#39434d", keyboard: "#242c35",
  paper: "#f8f7f3", paperInk: "#222b34", paperDim: "#596672", header: "#23323b",
}

export function makeBoard(mode: Mode) {
  const shapes: Shape[] = []
  let offset = 0
  let id = 0

  function box(x: number, y: number, w: number, h: number, fill: string, stroke = fill, round = true) {
    shapes.push({
      id: `r-${id++}`, type: "rectangle", x: offset + x, y, width: w, height: h,
      backgroundColor: fill, strokeColor: stroke, strokeWidth: 1,
      fillStyle: "solid", roughness: 0, roundness: round ? { type: 3 } : null,
    })
  }

  function label(x: number, y: number, value: string, size = 15, color = c.ink, mono = false) {
    shapes.push({
      id: `t-${id++}`, type: "text", x: offset + x, y, text: value, fontSize: size,
      fontFamily: mono ? 3 : 2, strokeColor: color, roughness: 0,
    })
  }

  function pill(x: number, y: number, w: number, value: string, fill = c.line, textColor = c.ink) {
    box(x, y, w, 32, fill)
    label(x + 10, y + 8, value, 13, textColor)
  }

  function status(light = false) {
    const color = light ? c.paperInk : c.ink
    label(24, 85, "10:42", 12, color)
    box(278, 91, 3, 4, color, color, false)
    box(283, 89, 3, 6, color, color, false)
    box(288, 86, 3, 9, color, color, false)
    box(299, 86, 17, 9, "transparent", color, false)
    box(301, 88, 12, 5, color, color, false)
  }

  function shell(top: number, isReader = false) {
    const ink = isReader ? c.paperInk : c.ink
    const dim = isReader ? c.paperDim : c.dim
    output.Alpine.forEach((line, index) =>
      label(20, top + index * 24, line, 13, line.startsWith("~/work") ? (isReader ? c.paperInk : c.mint) : dim, true)
    )
    label(20, top + 138, "~/work $", 13, isReader ? ink : c.mint, true)
    if (!isReader) box(100, top + 139, 2, 15, c.mint, c.mint, false)
  }

  function keyboard(top: number) {
    box(8, top, 328, 187, c.keyboard, c.keyboard, false)
    letters.forEach((line, row) => {
      const left = [14, 30, 53][row] ?? 14
      Array.from(line).forEach((key, col) => {
        const x = left + col * 32
        box(x, top + 10 + row * 43, 27, 35, c.key)
        label(x + 9, top + 20 + row * 43, key, 15)
      })
    })
    box(14, top + 95, 34, 35, c.key)
    label(23, top + 105, "↑", 16)
    box(293, top + 95, 36, 35, c.key)
    label(301, top + 105, "⌫", 16)
    box(14, top + 140, 52, 35, c.key)
    label(25, top + 150, "123", 13)
    box(72, top + 140, 179, 35, c.key)
    label(141, top + 150, "space", 13)
    box(257, top + 140, 72, 35, c.mint)
    label(275, top + 150, "return", 13, c.shell)
  }

  function rail(top: number) {
    thumbKeys.forEach((key, i) => pill(16 + i * 45, top, 42, key, i === 1 ? "#2b4944" : c.chrome, i === 1 ? c.mint : c.ink))
  }

  function dock(top: number, selected: string) {
    box(10, top, 324, 48, c.chrome)
    const destinations = ["Terminal", "Reader", "Connections"]
    destinations.forEach((name, i) => {
      const x = 18 + i * 104
      if (name === selected) box(x, top + 7, 100, 34, "#2a3c40")
      label(x + 13, top + 17, name, 13, name === selected ? c.mint : c.dim)
    })
  }

  function header(concept: Concept) {
    if (concept.id === "focus") pill(18, 111, 122, "●  Alpine  ⌄")
    if (concept.id === "dock") label(22, 119, "Alpine", 18)
    if (concept.id === "library") pill(18, 111, 112, "‹  Connections")
    pill(239, 111, 91, "Fullscreen", c.chrome)
    if (concept.id !== "dock") pill(166, 111, 66, "Reader", c.chrome)
  }

  function connectionRows(top: number, withLibraryActions: boolean) {
    label(20, top, "Running", 13, c.dim)
    const rows = [
      ["Alpine", "Local Linux", "Active"],
      ["Ubuntu", "Local Linux", "Running"],
      ["Dev box", "SSH · devbox.local", "Saved"],
    ]
    rows.forEach(([name, detail, state], i) => {
      const y = top + 24 + i * 67 + (i === 2 ? 25 : 0)
      if (i === 2) label(20, y - 22, "Saved connections", 13, c.dim)
      box(16, y, 311, 59, i === 0 ? "#293e40" : c.chrome)
      label(29, y + 10, name, 15)
      label(29, y + 32, detail, 11, c.dim)
      label(264, y + 21, state, 11, i === 0 ? c.mint : c.dim)
    })
    if (withLibraryActions) pill(17, top + 267, 160, "+  New connection", c.mint, c.shell)
  }

  box(0, -55, 1, 1, "transparent", "transparent", false)
  for (const [index, concept] of concepts.entries()) {
    offset = index * 394
    label(0, 0, concept.title, 25, c.header)
    label(0, 34, {
      focus: "Terminal first · switcher sheet",
      dock: "Fixed navigation · one-tap modes",
      library: "Connections first · dedicated terminal",
    }[concept.id], 13, c.paperDim)
    const reader = mode === "Reader"
    box(0, 60, 344, 647, c.shell, "#3d4b53")
    box(8, 68, 328, 631, reader ? c.paper : c.shell)
    status(reader)

    switch (mode) {
      case "Type":
        header(concept)
        shell(178)
        if (concept.id === "dock") dock(404, "Terminal")
        rail(455)
        keyboard(499)
        break
      case "Fullscreen":
        pill(212, 110, 117, "Exit fullscreen", c.chrome)
        shell(164)
        label(20, 351, "✓  config loaded", 13, c.mint, true)
        label(20, 377, "✓  local shell ready", 13, c.dim, true)
        break
      case "Reader":
        pill(18, 110, 106, "‹  Back to live", "#e2e8e4", c.paperInk)
        pill(257, 110, 71, "Copy", "#e2e8e4", c.paperInk)
        label(20, 159, "Alpine", 24, c.paperInk)
        label(22, 193, "Snapshot · 10:42", 13, c.paperDim)
        box(19, 228, 305, 1, "#d9deda", "#d9deda", false)
        shell(250, true)
        if (concept.id === "dock") dock(630, "Reader")
        break
      case "Connections":
        if (concept.id === "focus") {
          header(concept)
          shell(170)
          box(8, 318, 328, 370, "#1c252b")
          box(152, 330, 40, 4, "#56636a")
          label(20, 350, "Switch session", 21)
          connectionRows(386, true)
        } else {
          label(20, 113, "Connections", 26)
          connectionRows(171, true)
          if (concept.id === "dock") dock(630, "Connections")
          else pill(18, 620, 149, "Resume Alpine  ›")
        }
        break
    }
    box(126, 691, 92, 4, reader ? "#789086" : "#788791")
  }

  return convertToExcalidrawElements(shapes, { regenerateIds: false })
}
