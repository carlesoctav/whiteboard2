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

A notebook has PDFs, notes, problems and explanations. A note has a type: note, quiz, review or missing-semester. Any note can have problems and explanations of its notebook, and one of these can be in several notes. Each problem has its own pages for the user's work.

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

## Quizzes, problems, reviews and explanations

These need `WB2_MCP_TOKEN`, and `WB2_SERVER_URL` unless this computer is paired. Before you make or mark anything, run the command that explains how:

```bash
wb quiz context        # or: wb review context
```

`wb help problem add` or `wb help explanation add` shows the arguments of one command. Give long texts from a file (`@file.typ`), or from stdin with `-`. Math and scripts stay intact that way:

```bash
wb problem add "Analysis" --title "Limits" --body @body.typ --solution @solution.typ
wb explanation add "Analysis" --title "Epsilon-Delta Explorer" --body @explorer.typ
wb create note "Analysis" --name "Quiz 1" --type quiz --items problem-1a2b,explanation-3c4d
wb item place "Limits" --note "Quiz 1"
wb problem render "Limits"
```

First add problems and explanations to a notebook. Then make a note with their ids, or put them into one that exists. The user sees every problem in the notebook's list of problems, and an explanation only in a note.

Pictures in an answer are saved, and their paths are printed. Open them. `--out <folder>` chooses the folder. `wb problem render` and the like give the handwriting. `wb problem add/edit` and `wb explanation add/edit` give the text as the student sees it in dark mode, where buttons, inputs and canvases are only boxes with their names. An error goes to stderr with exit code 1.

## Typst → HTML rendering

You write Typst, and the server turns it into **HTML** once (`--features html`). The tablet keeps that page and shows it **strictly offline** — no `@preview` packages, external URLs, or CDNs.

Colors that follow the student's dark or light mode: in CSS and scripts `var(--bg)`, `var(--fg)`, `var(--surface)`, `var(--muted)`, `var(--accent)`, `var(--border)`, and inside `#html.frame` `rgb(fg)`, `rgb(muted)`, `rgb(accent)` and so on. Outside a drawing `#text(fill: ...)` does nothing.

Shapes and layout (`line`, `rect`, `circle`, `curve`, `grid`, `align`, `place`) only work inside `#html.frame`. Drawings follow dark and light mode by themselves: leave the color out, or use `rgb(fg)`, `rgb(muted)`, `rgb(accent)`. Never black or white.

### Problems (`wb problem add` / `wb problem edit`)

Structured Typst problems (`--title`, `--body`, `--solution`, optional `--reference`, `--source-page`, and marks):

- Write math in Typst (`$x^2$` inline, `$ integral_0^1 f(x) dif x $` display → native MathML) and use `#html.frame(...)` for Typst vector diagrams/drawings (rendered as inline SVG).
- Keep problems **static and script-free** — scripts don't run in problems, and a tap on one opens the student's pages.

### Explanations (`wb explanation add` / `wb explanation edit`)

Explanations give you **full freedom** for both static Typst explanations and **interactive HTML/CSS/JS widgets, games, calculators, graphs, and simulations** right inside the tablet note (offline, and nothing is stored):

- `#html.elem("style", ...)` and ````#html.elem("script", ```js ... ```.text)```` — pass CSS/JS as a Typst string (`"..."`) or raw `.text`, **not** `[...]` content blocks (content blocks turn quotes into smart quotes and parse `#`/`$`).
- Use `#html.elem("button", attrs: (...))[...]`, `#html.elem("canvas", attrs: (...))[]`, inputs, and other HTML elements freely.
- Combine `$...$` MathML and `#html.frame(...)` vector graphics with interactive DOM/canvas controls, styled with the `--bg`, `--fg`, `--surface`, `--muted`, `--accent`, `--border` CSS variables.

````typst
Explore $f(x) = sin(k x)$ interactively:

#html.frame(circle(radius: 10pt, stroke: rgb(accent)))
#html.elem("style", "button{background:var(--surface);border:1px solid var(--border);padding:6px 12px;border-radius:6px}")
#html.elem("button", attrs: (id: "step"))[Increase k]
#html.elem("canvas", attrs: (id: "plot", width: "360", height: "160"))[]
#html.elem("script", ```js
let k = 1;
const c = document.getElementById("plot"), ctx = c.getContext("2d");
function draw() {
  ctx.clearRect(0, 0, c.width, c.height);
  ctx.strokeStyle = getComputedStyle(document.documentElement).getPropertyValue("--accent");
  ctx.beginPath();
  for (let x = 0; x < c.width; x++) {
    const y = c.height / 2 - Math.sin((x / 30) * k) * 60;
    x ? ctx.lineTo(x, y) : ctx.moveTo(x, y);
  }
  ctx.stroke();
}
document.getElementById("step").onclick = () => { k = (k % 5) + 1; draw(); };
draw();
```.text)
````

`wb skill --install` writes this text to `~/.agents/skills/whiteboard2/SKILL.md`.
