# 2Sigma server

One program that keeps a copy of the tablet's notes, sends them to the other devices, and gives a chat AI its tools over MCP (`/mcp`).

## Run

```
./gradlew :server:shadowJar
java -jar server/build/libs/wb2-server.jar
java -jar server/build/libs/wb2-server.jar setup   # a code to connect the first tablet
```

It needs Java 21 and **Typst 0.15.1**. The tablet has 0.15.0 (`typst-wasm`); keep the first two numbers the same. Typst validates problems, solutions, explanations (static or interactive HTML/CSS/JS widgets) and marks by compiling them to HTML (`typst compile --format html --features html`) inside a sandboxed temp directory with no packages or network access, and draws a picture of each text for the AI. A release is one file: https://github.com/typst/typst/releases/tag/v0.15.1. Put it on the `PATH` of the server, or name it in `WB2_TYPST`. Without it the texts are saved unchecked, and the log says so at the start.

## Settings

| Variable | Default | |
|---|---|---|
| `WB2_DATA_DIR` | `~/.local/state/wb2-server` | All data. Back this up. |
| `WB2_BIND_HOST`, `WB2_BIND_PORT` | `127.0.0.1`, `8080` | |
| `WB2_PUBLIC_ORIGIN` | `http://127.0.0.1:8080` | The address that others use |
| `WB2_ADMIN_PASSWORD` | none | Asked when an AI connects with OAuth |
| `WB2_MCP_PAT` | none | A fixed token for `/mcp`, with all rights |
| `WB2_HMAC_SECRET` | made once, in the data folder | Signs links and tokens |
| `WB2_TYPST` | `typst` | The Typst program |

## Update from the version with courses

Copy the data folder first. A mirror with the old tables is moved to the new ones when it is first opened, in one transaction. The old server can't open it after that. The `courses` folder isn't used any more and isn't deleted.

## Rights of an AI

`wb:read` sees notes, problems and PDFs. `wb:sources` also adds and changes notebooks, PDFs, notes, problems, explanations and marks. No tool changes handwriting.
