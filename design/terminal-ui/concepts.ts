export const concepts = [
  {
    id: "focus", title: "Focus", summary: "The terminal stays open. A session pill opens a switcher sheet.",
  },
  {
    id: "dock", title: "Dock", summary: "Terminal, Reader, and Connections have fixed places along the bottom.",
  },
  {
    id: "library", title: "Library", summary: "A connection library is home. Opening a shell pushes into a dedicated terminal.",
  },
] as const

export type Concept = (typeof concepts)[number]
export type Mode = "Type" | "Fullscreen" | "Reader" | "Connections" | "Navigation"

export const modes: readonly Mode[] = ["Type", "Fullscreen", "Reader", "Connections", "Navigation"]

export const reviewNotes: Record<Mode, string> = {
  Type: "Tap the terminal for the system keyboard. The thumb row keeps Esc, Ctrl, Tab, and arrows within reach.",
  Fullscreen: "Hide the regular navigation and leave one way back. Tapping the terminal brings up the keyboard.",
  Reader: "Open a frozen, selectable snapshot at the current viewport. Keep the live session, its grid, and its scroll position independent.",
  Connections: "Separate running sessions from saved connections. Reopen an existing shell by default, with a separate action to start another.",
  Navigation: "Three session-switching models at the three states that matter: drawer closed, drawer open, and fullscreen. Swipe from the left edge to open; fullscreen keeps a drawer so switching never needs an exit first.",
}

export const sessionNames = ["Alpine", "Ubuntu", "Dev box"] as const
export type Session = (typeof sessionNames)[number]

export const output: Record<Session, string[]> = {
  Alpine: ["~/work $ ls", "docs/   scripts/   README.md", "~/work $ rg -n 'timeout' config.toml", "12:timeout = 30", "28:connect_timeout = 10"],
  Ubuntu: ["~/work $ git status --short", " M README.md", "?? scripts/check.sh"],
  "Dev box": ["~/service $ tail -n 3 app.log", "10:41  Worker started", "10:42  Queue empty"],
}

export const letters = ["qwertyuiop", "asdfghjkl", "zxcvbnm"]
export const thumbKeys = ["Esc", "Ctrl", "Tab", "←", "↓", "↑", "→"]
