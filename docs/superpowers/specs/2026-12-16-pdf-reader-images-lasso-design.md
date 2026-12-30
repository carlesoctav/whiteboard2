# Whiteboard 2: ReadEra-Style PDF Reader, Screenshot-to-Canvas, Image Drag/Resize, Lasso & `wb2` PDF Context

> **Changed since this was written.** The app is now called 2Sigma, and the command `wb` (`wb2` still works). A section is now a *note*, which has a type (note, quiz, review, missing semester) and can hold problems and explanations. Each problem has its own pages. Ink and pictures belong to a page by its id alone, so `section_id` is gone from their tables, and sync messages name a note or problem with `doc_id`. The tables are in `core/src/commonMain/kotlin/com/whiteboard2/db/WhiteboardSchema.kt`. The AI courses that came later were removed.

**Date:** 2026-12-16  
**Repo:** `/home/carlesoctav/personal/whiteboard2/`

## 1. Intent & Goals
Turn Whiteboard 2 into an integrated tablet study workspace where each notebook can hold one reference PDF (e.g., a textbook or paper), read comfortably with ReadEra-style page swiping and color themes, crop any theorem/diagram directly onto the active whiteboard page, rearrange pasted images and handwritten strokes with drag/resize and lasso tools, and give the local `wb2` CLI / AI agent full access to both the handwritten pages and the synced PDF + last 5 opened PDF pages.

### Goals
- **One PDF per notebook:** Swipe up from the canvas (`onSwipeUpRequested`) to open the attached PDF, or prompt to pick/attach a PDF if none is attached yet.
- **ReadEra-style reading experience on Android:**
  - Horizontal left/right swipe between PDF pages (`HorizontalPager` + pinch-zoom/pan when zoomed in).
  - Compact toggleable top/bottom reader toolbar with **6 ReadEra color modes**:
    1. **Day** (original white page, dark ink)
    2. **Night** (inverted dark `#121212` background, light text)
    3. **Night Contrast** (pure `#000000` background, high-contrast crisp white text)
    4. **Sepia** (warm `#F4ECD8` paper tint)
    5. **Twilight** (low-blue-light `#1E1B24` warm dark tint)
    6. **Console** (high-contrast terminal `#0D1117` with crisp green/cyan-tinted text)
  - Page scrubber / indicator + replace/detach PDF action + quick close back to canvas.
- **Screenshot Crop → Paste to Canvas:**
  - Tap the **Crop / Screenshot** button in the PDF toolbar → drag a resizable crop rectangle over the rendered PDF page → tap **Paste**.
  - Encodes the cropped region as PNG (~30–100 KB), inserts it into `page_images` on the last open whiteboard page (drawn *behind* ink strokes), syncs live to Desktop, and returns straight to the whiteboard.
- **One-Time PDF Sync + `wb2 context`:**
  - `whiteboard.db` stays lightweight (PDF metadata + recent 5 opened pages + `page_images` PNG blobs).
  - Raw PDF bytes sync **once per unique SHA-256** over WebSocket to Desktop (`~/.local/share/whiteboard2/pdfs/<sha256>.pdf`), skipped on reconnects if already cached on Desktop.
  - `wb2 context` prints the last 5 whiteboard pages, any notebook `.qalc` folders, **plus** the active notebook's PDF filename, local synced path, and **last 5 opened PDF pages** (1-based).
- **Canvas Object Manipulation (Part 2):**
  - Tap/drag/resize/delete pasted images on the canvas (`UpdateImage` / `DeleteImage` synced live).
  - **Lasso tool** in the canvas toolbar: draw a freehand loop to select enclosed strokes (and images), drag the selection smoothly to a new position, or delete it, synced live to Desktop (`TransformStrokes` / `UpdateImage` / `EraseStrokes`).

### Non-Goals
- Multi-PDF per notebook (strictly 1 PDF per notebook).
- Direct pen annotation *inside* the PDF file itself (annotations live on the whiteboard canvas, including on top of cropped PDF screenshots).
- Full interactive PDF reader UI on Desktop (Desktop renders pasted screenshots on the canvas and caches the synced PDF file for `wb2` / AI access).

## 2. Chosen Approach (Hybrid Approach 1 + Approach 2)
- **Evaluated:**
  - *Pure Approach 1 (no PDF file sync):* Fast reconnects, but local AI on PC can't read PDF pages unless the user manually copies the PDF to the PC folder.
  - *Full PDF inside SQLite:* Breaks fast reconnects (50–100 MB transferred every time).
  - *Hybrid (Selected):* Lightweight SQLite metadata + `page_images` for instant (<0.2s) reconnects, paired with **hash-deduplicated one-time chunked PDF transfer** from Android → Desktop (`~/.local/share/whiteboard2/pdfs/<sha256>.pdf`).

## 3. Data Model, Schema & Protocol

### 3.1 SQLite Schema (`WhiteboardSchema.kt` + safe `PRAGMA table_info` migrations)
- **`notebooks` new columns** (all `DEFAULT ''` / `0` for zero-friction migration):
  - `pdf_name TEXT NOT NULL DEFAULT ''`
  - `pdf_sha256 TEXT NOT NULL DEFAULT ''`
  - `pdf_page_count INTEGER NOT NULL DEFAULT 0`
  - `pdf_last_page INTEGER NOT NULL DEFAULT 0` (0-based)
  - `pdf_recent_pages TEXT NOT NULL DEFAULT ''` (comma-separated 0-based page indices, most recent first, max 5)
- **New table `page_images`:**
  ```sql
  CREATE TABLE IF NOT EXISTS page_images (
      source TEXT NOT NULL DEFAULT 'local',
      section_id TEXT NOT NULL,
      page_id TEXT NOT NULL,
      id TEXT NOT NULL,
      x REAL NOT NULL,
      y REAL NOT NULL,
      width REAL NOT NULL,
      height REAL NOT NULL,
      z_order INTEGER NOT NULL,
      png_blob BLOB NOT NULL,
      PRIMARY KEY (source, section_id, id)
  );
  ```
- **Android local PDF file path:** `<appFilesDir>/pdfs/<notebook_id>.pdf` (copied from SAF `Uri` via `ContentResolver` on attach so permissions never expire).
- **Desktop cached PDF file path:** `~/.local/share/whiteboard2/pdfs/<pdf_sha256>.pdf`.

### 3.2 Shared Models & Sync Protocol (`:shared`)
- `WbImage(id, x, y, width, height, pngBase64)` on `WbPage(id, background, strokes, images)`.
- `NotebookMeta` adds `pdfName`, `pdfSha256`, `pdfPageCount`, `pdfLastPage`, `pdfRecentPages: List<Int>`.
- New `SyncMessage` variants:
  - `AddImage(sectionId, pageIndex, image: WbImage)`
  - `UpdateImage(sectionId, pageIndex, imageId, x, y, width, height)`
  - `DeleteImage(sectionId, pageIndex, imageId)`
  - `UpdatePdfState(notebookId, pdfName, pdfSha256, pdfPageCount, pdfLastPage, pdfRecentPages)`
  - `RequestPdf(notebookId, pdfSha256)` (Desktop → Android when `~/.local/share/whiteboard2/pdfs/<sha256>.pdf` is missing)
  - `PdfChunk(pdfSha256, chunkIndex, totalChunks, dataBase64)` (Android → Desktop, 256 KB raw chunks)
  - *(Part 2)* `MoveStrokes(sectionId, pageIndex, strokeIds, dx, dy)` (or updated `SyncStroke`s via `ReplaceStrokes` so `encodedInputs` stay exact in C++ Jetpack Ink!).

## 4. Two-Milestone Delivery Plan
1. **Milestone 1 — PDF Reader + Screenshot Paste + One-Time PDF Sync + `wb2 context`:**
   - `:shared`: schema, models, `SyncProtocol` messages.
   - `:androidApp`: `PdfReaderOverlay` (Android `PdfRenderer`, `HorizontalPager`, 6 ReadEra `ColorMatrix` filters, interactive crop overlay → PNG paste), swipe-up wiring (`"Swipe up · PDF"`), `page_images` persistence & rendering behind ink strokes in `InkCanvasView`, one-time `RequestPdf` chunk responder.
   - `:desktopApp`: `page_images` persistence & rendering behind ink in `DesktopInkCanvas` + `Wb2Cli`, one-time PDF requester/assembler into `~/.local/share/whiteboard2/pdfs/<sha256>.pdf`, `wb2 context` showing last 5 PDF pages + synced PDF path, update `SKILL.md`.
   - Build both, verify `wb2 context` + `wb2 render`, commit, push, and silent `pm install -r -t` to Xiaomi Pad.
2. **Milestone 2 — Canvas Image Drag/Resize + Lasso Tool:**
   - `:androidApp`: Image selection handles (drag to move, corner handle to resize, delete button) + Lasso tool in `CanvasToolbar` & `InkCanvasView` (freehand polygon selection of strokes + images, drag to translate, delete selection, undo/redo support, live sync to Desktop).
   - `:desktopApp`: Handle `UpdateImage` / `DeleteImage` / moved strokes live on Desktop.
   - Build both, commit, push, and silent `pm install -r -t` to Xiaomi Pad.
