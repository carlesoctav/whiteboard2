---
name: whiteboard2-course
description: |
  Make, verify, publish and check courses in Whiteboard2, the user's tablet
  app for learning math from a book. Use when the user asks to turn a book or
  chapter into a course, add or fix kps, problems, a quiz or a "missing
  semester" chapter, publish a chapter to the tablet, or check their
  handwritten answers to a kp or quiz. Works through the Whiteboard2 MCP
  server (course_* tools) or the `wb2 course` command.
---

# Whiteboard2 courses

A course teaches one book: **course → chapter → kp → steps and problems**. A chapter becomes a note on the tablet. A kp is a list of pages, like Markdown files, that the student swipes through: read, worked example, problem, read, ... The student solves by hand, you check the handwriting, and your check unlocks the solutions.

## Start here

**Read the full guide before you write or check anything.** It holds the rules and the reasons:

- MCP: call `course_guide`
- Shell: `wb2 course guide`

To see which commands the server has right now, with their fields, run `wb2 course commands`.

## Limits

The server refuses to publish a chapter that breaks one of these:

- At least one `read` step and one `example` step per kp.
- A figure is shown with `![[figure-id]]` on its own line, and its code can't load anything.
- 3 to 6 problems per kp with `use: kp` (4 is best), with at least one `do` and at least one `why`, `break`, `connect` or `prove`.
- 3 to 8 `quiz` problems per chapter (5 or 6 is best), mixing `do` with understanding.
- `key_points` on every problem that isn't `do`.
- Every `needs` id exists, with no loops.
- Ids are lowercase words joined by `-`, unique in the course.
- Markdown with `$...$` and `$$...$$` math that KaTeX can show. No raw HTML.
- **Every item verified**: problems and worked examples by solving them without seeing the solution, figures by looking at them.

Also expected:

- At least one figure per kp, drawn or interactive.
- One idea per page, explained fully. There is no length limit, because pages scroll.
- The first page of a kp says why the idea is needed and where it leads.
- At least 2 `review` problems per kp.
- No hints and no multiple choice.

## Making a chapter

1. Read the chapter in the book, with its exercises (`wb_read_source_pages`).
2. Plan the kps, and show the user the plan.
3. Write the chapter, its kps, its figures and its problems.
4. Validate and fix.
5. Verify: get the next unverified item. Solve a question, submit your answer, compare with the stored solution, confirm. For a figure, look at its image, submit what you see and what you checked, confirm.
6. Publish. It appears on the tablet by itself.

Finish one chapter before you start the next.

| Step | MCP tool | Shell |
|---|---|---|
| See courses | `course_list`, `course_get` | `wb2 course list`, `wb2 course get` |
| Create | `course_create` | `wb2 course create` |
| Write | `course_put_chapter`, `course_put_kp`, `course_put_step`, `course_put_figure`, `course_put_problems` | `wb2 course put-chapter`, `put-kp`, `put-step`, `put-figure`, `put-problems` |
| Edit as files | | `wb2 course pull`, then `wb2 course push` |
| Look at a figure | `course_get_figure` | `wb2 course figure ... --out <dir>`, then open the images |
| Delete from the draft | `course_delete_item`, `course_delete_chapter`, `course_delete` | `wb2 course delete`, `delete-chapter`, `delete-course` |
| Validate | `course_validate` | `wb2 course validate` |
| Verify | `course_next_unverified`, `course_submit_answer`, `course_confirm` | `wb2 course next --out <dir>`, `answer`, `confirm` |
| Publish | `course_publish` | `wb2 course publish` |
| Take off the tablet | `course_unpublish` | `wb2 course unpublish` |

Unpublish or delete a chapter or a course only when the user asks for it.

The shell needs `WB2_MCP_TOKEN`, the server's MCP token. If it is missing, ask the user to set it. Never print it or ask them to paste it in the chat. `WB2_SERVER_URL` is optional and defaults to the paired server.

In the shell, the `put-*` commands read JSON from `--file <path>` or from stdin with `-`. The fields have the same names as in the MCP tools. Run `wb2 course --help` for the exact syntax. Every problem needs `key_points`, and an empty list is fine for `do`.

## Checking the student's work

1. Get the work: `course_get_work`, or `wb2 course work` and then open the images it saves.
2. Judge each problem on **all** of its scratches. Ask when you can't read something.
3. Save the result: `course_save_check`, or `wb2 course save-check`. This shows the student the solutions, so do it last.

The student may argue. Change the result when the argument is right, not because they insist.
