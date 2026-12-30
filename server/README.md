# 2Sigma server

One program that keeps a copy of the tablet's notes, sends them to the other devices, and gives a chat AI its tools over MCP (`/mcp`).

## Run

```
./gradlew :server:shadowJar
java -jar server/build/libs/wb2-server.jar
java -jar server/build/libs/wb2-server.jar setup   # a code to connect the first tablet
```

It needs Java 21 and **Typst 0.15.1**. The AI writes every problem, solution, mark and explanation in Typst, and the server turns each into HTML once (`typst compile --format html --features html`, in an empty folder, without packages or network). That page is stored with the text and sent to the tablet, which has no Typst and shows it offline. The server also draws a picture of each text for the AI. A release is one file: https://github.com/typst/typst/releases/tag/v0.15.1. Put it on the `PATH` of the server, or name it in `WB2_TYPST`. Without it the AI can't add or change texts, and the log says so at the start. Texts from before the server made pages get theirs when it starts.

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

## Update from an older version

Copy the data folder first, install Typst, and update the server before the tablet. The new tablet app doesn't sync with an older server, and an older tablet app gets nothing that the AI adds until it is updated. A mirror with the old tables is moved to the new ones when it is first opened, in one transaction. The old server can't open it after that. Since version 4 of the tables a problem or explanation belongs to one notebook. One that was in a note gets the notebook of that note, and any other goes into the first notebook. The `courses` folder isn't used any more and isn't deleted.

## Rights of an AI

`wb:read` sees notes, problems and PDFs. `wb:sources` also adds and changes notebooks, PDFs, notes, problems, explanations and marks. No tool changes handwriting.
