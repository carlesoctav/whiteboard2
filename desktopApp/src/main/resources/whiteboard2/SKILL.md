---
name: whiteboard2
description: |
  Read and inspect the user's Whiteboard2 handwritten notes (from their synced
  Android tablet or local desktop notebooks) by inspecting recent context with
  `wb2 context`, listing notebooks/sections/pages with `wb2 ls`, and rendering
  pages to PNG with `wb2 render`, then viewing the PNG with `read_file`. Use
  whenever the user asks to read, look at, check, or transcribe their
  whiteboard, tablet notes, or a specific notebook/section/page.
---

## Overview

`wb2` is a headless CLI for inspecting Whiteboard2 SQLite notebooks stored under
`~/.local/share/whiteboard2/` (both the synced Android tablet mirror and local
desktop notebooks).

## Commands

### 1. Get recent context

```bash
wb2 context [--source android|local]
```

- Defaults to `android` if a synced tablet DB exists, else `local`.
- Shows the source/device name, the last 5 most recently updated pages (with active `*` marker, notebook/section/page number, stroke count, and exact `wb2 render ...` command), `active pdf:` (the active notebook's active PDF marked with `*`) and stacked `other pdfs:` across notebooks (each showing filename, page count, last 5 opened 1-based PDF page numbers, and the synced local PDF file path under `~/.local/share/whiteboard2/pdfs/<sha256>.pdf` which you can inspect directly with `read_file`), and the `.qalc` companion folder (`/home/carlesoctav/personal/wb2`) with up to 10 most recently modified `.qalc` files.

### 2. List notebooks, sections, and pages

```bash
wb2 ls [--source android|local]
```

- Lists available sources (`android` if a synced tablet DB exists, plus `local`),
  all notebooks and sections with their IDs, page counts, and active markers (`*`,
  1-based page numbers).

### 3. Render page(s) to PNG

```bash
wb2 render [--source android|local] \
           [--notebook <name|id>] \
           [--section <name|id>] \
           [--page <N|start-end|a,b-c>] \
           [--theme dark|light] \
           [-o <path.png>]
```

- Defaults:
  - `--source`: `android` if a synced tablet DB exists, else `local`
  - `--notebook` / `--section`: active notebook and section in that DB (matches exact ID or case-insensitive name)
  - `--page`: active page (1-based)
  - `--theme`: `dark`
  - `-o`: `/tmp/wb2-page.png`
- Multi-page `--page` specs:
  - Single page: `--page 5` (writes to `-o`, e.g. `/tmp/wb2-page.png`)
  - Inclusive range: `--page 10-13`
  - Comma-separated mix: `--page 2,5-7,12` (deduplicated in order)
  - When rendering multiple pages, numbered filenames are derived from `-o` (e.g. `/tmp/wb2-page-p10.png`, `/tmp/wb2-page-p11.png`, ...) and each absolute path is printed on its own line to stdout.

### 4. Print or install this skill

```bash
wb2 skill [--install]
```

- Prints the bundled `SKILL.md` to stdout, or with `--install` / `install` writes it to `~/.agents/skills/whiteboard2/SKILL.md`.

## Workflow

1. For a quick overview of recent pages, attached notebook PDFs, and companion `.qalc` files, run:
   ```bash
   wb2 context
   ```
   Then run the printed `wb2 render ...` command (or a range like `wb2 render --page 10-13` or `--page 2,5-7`), inspect the `active pdf:` or any stacked `other pdfs:` directly with `read_file` on their printed `~/.local/share/whiteboard2/pdfs/<sha256>.pdf` path (using the printed last 5 PDF pages for context), or read any relevant `.qalc` file under `/home/carlesoctav/personal/wb2`.
2. If the user asks about "my whiteboard" or "current page", render directly:
   ```bash
   wb2 render -o /tmp/wb2-page.png
   ```
   Then call `read_file` on `/tmp/wb2-page.png` to visually inspect the notes.
3. If the user names a notebook, section, or page (or wants to browse what exists),
   run `wb2 ls` first to see exact names/IDs and page counts, then render the
   target page(s) and call `read_file` on each rendered PNG.
4. For light-mode contrast or if dark ink is hard to read, pass `--theme light`.
