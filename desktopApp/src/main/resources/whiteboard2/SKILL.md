---
name: whiteboard2
description: |
  Read the user's handwritten notes in 2Sigma (their tablet notebook, once
  called Whiteboard2) with the `wb` command, and make quizzes, problems,
  reviews and explanations there. Start with `wb context`, render pages to PNG
  with `wb render`, then look at the PNG. Use whenever the user asks to read,
  look at, check, mark or transcribe their notes, whiteboard, quiz or problems,
  or asks for a quiz, a review or problems in their notebook.
---

`wb` (also installed as `wb2`) works in two ways:

- `wb context`, `wb ls` and `wb render` read the copy on this computer. They work offline.
- All other commands run on the user's 2Sigma server. `wb help` lists them.

A notebook has PDFs and notes. A note has a type: note, quiz, review or missing-semester. It can have problems and explanations, and each problem has its own pages for the user's work.

## Look at the handwriting

```bash
wb context [--source android|local]
wb ls [--source android|local]
wb render [--source android|local] [--notebook <name|id>] [--note <name|id>] [--problem <title|id>] \
          [--page <N|start-end|a,b-c|all>] [--theme dark|light] [-o <path.png>]
```

- `android` is the tablet's copy, and the default when there is one. `local` is the desktop's own notebooks.
- `wb context` shows the last pages with the `wb render` command for each, the open PDF and the other PDFs with their file paths and last pages, and the newest `.qalc` files.
- `wb ls` shows all notebooks, notes and problems with their ids. `*` marks what is open.
- `wb render` without options draws the open page of the open note. Pages count from 1. It prints the path of each PNG, by default `/tmp/wb2-page.png`, or `/tmp/wb2-page-p10.png` and so on for several pages. Open the PNG to see the page. Try `--theme light` when it is hard to read.

## Quizzes, problems and reviews

These need `WB2_MCP_TOKEN`, and `WB2_SERVER_URL` unless this computer is paired. Before you make or mark anything, run the command that explains how:

```bash
wb quiz context        # or: wb review context
```

`wb help problem add` shows the arguments of one command. Give long texts from a file, or from stdin with `-`. Math stays intact that way:

```bash
wb problem add "Quiz 1" --title "Limits" --body @body.typ --solution @solution.typ
wb problem render "Limits"
```

Pictures in an answer are saved, and their paths are printed. Open them. `--out <folder>` chooses the folder. An error goes to stderr with exit code 1.

`wb skill --install` writes this text to `~/.agents/skills/whiteboard2/SKILL.md`.
