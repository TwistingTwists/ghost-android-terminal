import React, { useCallback, useLayoutEffect, useMemo, useRef, useState } from "react"
import type { ComponentProps } from "react"
import { createRoot } from "react-dom/client"
import { Excalidraw, loadFromBlob, serializeAsJSON } from "@excalidraw/excalidraw"
import "@excalidraw/excalidraw/index.css"
import { makeBoard } from "./board"
import { makeNavigationBoard } from "./navigation"
import { concepts, letters, modes, output, reviewNotes, sessionNames, thumbKeys } from "./concepts"
import type { Concept, Mode, Session } from "./concepts"
import "./style.css"

type Editor = Parameters<NonNullable<ComponentProps<typeof Excalidraw>["excalidrawAPI"]>>[0]

function Board({ mode }: { mode: Mode }) {
  const [editor, setEditor] = useState<Editor | null>(null)
  const [revision, setRevision] = useState(0)
  const storageKey = `ghost-terminal-review-v2-${mode}`
  const initialData = useMemo(async () => {
    await document.fonts.load("13px Cascadia")
    const original = {
      elements: mode === "Navigation" ? makeNavigationBoard() : makeBoard(mode),
      appState: { viewBackgroundColor: "#e9edec" },
    }
    const saved = localStorage.getItem(storageKey)
    if (saved) {
      try {
        return await loadFromBlob(new Blob([saved], { type: "application/json" }), null, null)
      } catch {
        return original
      }
    }
    return original
  }, [mode, storageKey, revision])

  const fit = useCallback((api: Editor) => {
    api.scrollToContent(api.getSceneElements(), { fitToViewport: true, viewportZoomFactor: 0.82, animate: false })
  }, [])

  const handleEditor = useCallback((api: Editor) => {
    setEditor(api)
    void initialData.then(() => document.fonts.ready).then(() => {
      window.setTimeout(() => fit(api), 180)
    })
  }, [fit, initialData])

  function download() {
    if (!editor) return
    const data = serializeAsJSON(editor.getSceneElements(), editor.getAppState(), editor.getFiles(), "local")
    const href = URL.createObjectURL(new Blob([data], { type: "application/json" }))
    const link = document.createElement("a")
    link.href = href
    link.download = `ghost-terminal-${mode.toLowerCase()}.excalidraw`
    link.click()
    window.setTimeout(() => URL.revokeObjectURL(href), 1000)
  }

  return <section className="board-area" aria-label={`Editable ${mode} Excalidraw board`}>
    <div className="board-tools">
      <span>Edits stay in this browser</span>
      <div>
        <button onClick={() => editor && fit(editor)}>Fit sketches</button>
        <button onClick={download}>Download scene</button>
        <button onClick={() => {
          localStorage.removeItem(storageKey)
          setRevision(revision + 1)
        }}>Reset board</button>
      </div>
    </div>
    <div className="editor">
      <Excalidraw
        key={revision}
        theme="light"
        name={`Ghost Terminal · ${mode}`}
        initialData={initialData}
        excalidrawAPI={handleEditor}
        onChange={(elements, state, files) => {
          if (elements.length) localStorage.setItem(storageKey, serializeAsJSON(elements, state, files, "local"))
        }}
        UIOptions={{ canvasActions: { export: false, loadScene: false, toggleTheme: false }, tools: { image: false } }}
      />
    </div>
  </section>
}

type LiveMode = "Type" | "Fullscreen"

type TerminalView = { kind: "terminal"; mode: LiveMode; keyboard: boolean }

type View =
  | TerminalView
  | { kind: "reader"; lines: string[]; returnTo: TerminalView }
  | { kind: "connections"; returnTo: TerminalView }

const standardTerminal: TerminalView = { kind: "terminal", mode: "Type", keyboard: true }

function Phone({ concept }: { concept: Concept }) {
  const [session, setSession] = useState<Session>("Alpine")
  const [buffers, setBuffers] = useState<Record<Session, string[]>>(() => ({ ...output }))
  const [drafts, setDrafts] = useState<Record<Session, string>>({ Alpine: "", Ubuntu: "", "Dev box": "" })
  const [view, setView] = useState<View>(() => concept.id === "library"
    ? { kind: "connections", returnTo: standardTerminal }
    : standardTerminal)
  const [control, setControl] = useState(false)
  const [feedback, setFeedback] = useState("")
  const scrollPositions = useRef<Record<Session, number>>({ Alpine: 0, Ubuntu: 0, "Dev box": 0 })
  const terminal = useRef<HTMLDivElement>(null)
  useLayoutEffect(() => {
    if (view.kind === "terminal" && terminal.current) {
      terminal.current.scrollTop = scrollPositions.current[session]
    }
  }, [view.kind, session])
  const draft = drafts[session]
  const live = view.kind === "terminal" ? view : view.returnTo
  const fullscreen = live.mode === "Fullscreen"
  const keyboard = view.kind === "terminal" && view.keyboard
  const listOnly = view.kind === "connections" && concept.id !== "focus"
  const reader = view.kind === "reader"
  const shellPath = session === "Dev box" ? "~/service" : "~/work"

  function type(value: string) {
    setDrafts(previous => ({ ...previous, [session]: value }))
  }

  function report(value: string) {
    setFeedback(value)
    window.setTimeout(() => setFeedback(current => current === value ? "" : current), 1800)
  }

  function submit() {
    const command = draft.trim()
    if (!command) return
    const responses = new Map([
      ["ls", "docs/   scripts/   README.md"],
      ["pwd", session === "Dev box" ? "/home/dev/service" : "/root/work"],
      ["whoami", session === "Dev box" ? "dev" : "root"],
    ])
    const response = responses.get(command)
    setBuffers(previous => ({
      ...previous,
      [session]: command === "clear" ? [] : [...previous[session], shellPath + " $ " + command, response ?? "Preview command received."],
    }))
    type("")
  }

  function showReader() {
    const lines = [...buffers[session], shellPath + " $ " + draft]
    const panel = terminal.current
    if (panel) {
      const rowHeight = Number.parseFloat(getComputedStyle(panel).lineHeight)
      const first = Math.floor(panel.scrollTop / rowHeight)
      const count = Math.ceil(panel.clientHeight / rowHeight)
      if (Number.isFinite(first) && count > 0) {
        setView({ kind: "reader", lines: lines.slice(first, first + count), returnTo: live })
        return
      }
    }
    setView({ kind: "reader", lines, returnTo: live })
  }

  function showConnections() {
    setView({ kind: "connections", returnTo: live })
  }

  function choose(next: Session) {
    setSession(next)
    setView(standardTerminal)
    setControl(false)
  }

  function shell(changeKeyboard: boolean) {
    return <div ref={terminal} className="terminal-output"
      onScroll={event => { scrollPositions.current[session] = event.currentTarget.scrollTop }}
      onClick={() => changeKeyboard && setView({ ...live, keyboard: true })}>
      <pre>{buffers[session].join("\n")}</pre>
      <form onSubmit={event => { event.preventDefault(); submit() }} className="prompt">
        <span>{shellPath} $</span>
        <input aria-label={`${concept.title} terminal input`} value={draft} onChange={event => type(event.target.value)} spellCheck={false} autoComplete="off" />
      </form>
    </div>
  }

  function connections(sheet: boolean) {
    return <div className={sheet ? "sheet" : "connection-page"}>
      <div className="connections-title"><strong>{sheet ? "Switch session" : "Connections"}</strong>
        {sheet && <button onClick={() => setView(live)} aria-label="Close switcher">×</button>}
      </div>
      <small>Running</small>
      {sessionNames.map((name, index) => <React.Fragment key={name}>
        {index === 2 && <small>Saved connections</small>}
        <button className="connection" onClick={() => choose(name)} aria-label={`Open ${name}`}>
          <span><strong>{name}</strong><small>{index === 2 ? "SSH · devbox.local" : "Local Linux"}</small></span>
          <span>{session === name ? "Active" : index === 2 ? "Saved" : "Running"}</span>
        </button>
      </React.Fragment>)}
      <button className="add" onClick={() => report("New connection setup · preview")}>+ New connection</button>
    </div>
  }

  return <article>
    <header className="concept-title"><h2>{concept.title}</h2><p>{concept.summary}</p></header>
    <div className={`phone ${reader ? "paper" : ""}`} data-concept={concept.id}>
      <div className="status"><span>10:42</span><span>▂ ▄ ▆ ▰</span></div>
      {reader && <div className="reader">
        <div className="phone-toolbar"><button onClick={() => setView(view.returnTo)}>‹ Back to live</button>
          <button onClick={async () => {
            await navigator.clipboard.writeText(view.lines.join("\n"))
            report("Snapshot copied")
          }}>Copy</button></div>
        <h3>{session}</h3><small>Snapshot · 10:42</small>
        <pre data-testid="frozen-snapshot">{view.lines.join("\n")}</pre>
      </div>}
      {listOnly && connections(false)}
      {!reader && !listOnly && <>
        <div className="phone-toolbar">
          {!fullscreen && (concept.id === "dock"
            ? <strong>{session}</strong>
            : <button onClick={showConnections}>{concept.id === "library" ? "‹ Connections" : `●  ${session}  ⌄`}</button>
          )}
          <div className="terminal-actions">
            {!fullscreen && concept.id !== "dock" && <button onClick={showReader}>Reader</button>}
            <button onClick={() => setView(fullscreen
              ? { ...standardTerminal, keyboard: live.keyboard }
              : { kind: "terminal", mode: "Fullscreen", keyboard: false })}>
              {fullscreen ? "Exit fullscreen" : "Fullscreen"}
            </button>
          </div>
        </div>
        {shell(view.kind === "terminal")}
      </>}
      {concept.id === "dock" && !fullscreen && (!keyboard || view.kind === "terminal") &&
        <nav className="dock">
          <button aria-pressed={view.kind === "terminal"} onClick={() => setView(live)}>Terminal</button>
          <button aria-pressed={reader} onClick={showReader}>Reader</button>
          <button aria-pressed={view.kind === "connections"} onClick={showConnections}>Connections</button>
        </nav>}
      {keyboard && <>
        <div className="thumb-row">
          {thumbKeys.map(key => <button key={key} aria-pressed={key === "Ctrl" ? control : undefined}
            onClick={() => key === "Ctrl" ? setControl(!control) : report(`${control ? "Ctrl + " : ""}${key}`)}>
            {key}
          </button>)}
          <button aria-label="Hide keyboard" onClick={() => setView({ ...live, keyboard: false })}>⌄</button>
        </div>
        <div className="keyboard" aria-label="Touch keyboard preview">
          {letters.map((row, i) => <div key={row}>
            {i === 2 && <button onClick={() => report("Shift")}>⇧</button>}
            {Array.from(row).map(letter => <button key={letter} onClick={() => type(draft + letter)}>{letter}</button>)}
            {i === 2 && <button aria-label="Backspace" onClick={() => type(draft.slice(0, -1))}>⌫</button>}
          </div>)}
          <div><button onClick={() => report("Number layout · preview")}>123</button>
            <button className="space" onClick={() => type(draft + " ")}>space</button>
            <button className="return" onClick={submit}>return</button></div>
        </div>
      </>}
      {view.kind === "connections" && concept.id === "focus" && <>
        <button className="scrim" aria-label="Dismiss switcher" onClick={() => setView(live)} />
        {connections(true)}
      </>}
      {feedback && <div className="feedback" role="status">{feedback}</div>}
      <div className="home-indicator" aria-hidden="true" />
    </div>
    {reader && <button className="background-output" onClick={() => setBuffers(previous => ({
      ...previous, [session]: [...previous[session], "[background] Build finished."],
    }))}>Simulate background output</button>}
  </article>
}

function App() {
  const [surface, setSurface] = useState<"Sketches" | "Try the flow">("Sketches")
  // `#Navigation` (or any mode name) opens that board directly, which keeps a link shareable.
  const [mode, setMode] = useState<Mode>(() => {
    const requested = window.location.hash.slice(1)
    return (modes as readonly string[]).includes(requested) ? (requested as Mode) : "Type"
  })
  return <main className="page">
    <header className="masthead">
      <div><span className="wordmark">Ghost Terminal</span><h1>Terminal UI studies</h1></div>
      <div className="segmented" aria-label="Review views">
        {(["Sketches", "Try the flow"] as const).map(view =>
          <button key={view} aria-pressed={view === surface} onClick={() => setSurface(view)}>{view}</button>)}
      </div>
    </header>
    {surface === "Sketches" ? <>
      <nav className="mode-tabs" aria-label="Terminal states">{modes.map(next =>
        <button key={next} aria-pressed={next === mode} onClick={() => {
          setMode(next)
          window.history.replaceState(null, "", `#${next}`)
        }}>{next}</button>)}</nav>
      <p className="mode-note">{reviewNotes[mode]}</p>
      <Board key={mode} mode={mode} />
    </> : <>
      <p className="mode-note">Type <code>ls</code>, open Reader, simulate background output, then return to the live terminal. Each phone keeps its own sessions.</p>
      <section className="prototypes">{concepts.map(concept => <Phone key={concept.id} concept={concept} />)}</section>
    </>}
  </main>
}

const root = document.getElementById("root")
if (root) createRoot(root).render(<App />)
