# Ghost Terminal UI review

Run `bun install` and `bun run dev --port 4173` in this folder. Open `http://127.0.0.1:4173`.

**Sketches** opens an editable Excalidraw comparison. Switch between Type, Fullscreen, Reader, Connections, and Navigation. Each scene saves to local browser storage and can be downloaded as an Excalidraw file.

**Navigation** compares three session-switching models — modal drawer, persistent rail, tabs — at the three states that matter: drawer closed, drawer open, and immersive fullscreen. Rows are drawn by `variants/*.ts` through the `kit.ts` surface, and composed by `navigation.ts`; a new variant is one file plus one line in `variants`.

**Try the flow** opens three interactive phone previews. The shell uses sample data. Use Reader, simulate background output, and return to the live terminal to compare the snapshot and the live buffer.
