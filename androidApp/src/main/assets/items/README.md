# What the items of a note need on the tablet

The server turns every Typst text into HTML once, and the tablet keeps that in its database. `ItemPage.kt` makes a page of it, and `ItemsWebView.kt` shows that page, gives it the files here and blocks everything else.

- `page.css`: how a **problem** looks. Its page has no scripts.
- `explanation.css` and `explanation.js`: a small start for an **explanation**, which can have styles and scripts of its own. The script tells the app whether a finger may swipe where it came down.
- `fonts/`: New Computer Modern Math for formulas, because Android has no math font. From github.com/typst/typst-assets v0.15.1, `files/fonts`, under the GUST Font License, see `fonts/NOTICE`.

```
c6c0e060da57d4f44274705afb956013047231dc62be5a4b02a351ab0dc43f2f  fonts/NewCMMath-Bold.otf
d66ac1cc91c55c24d3636ae2df1238076debdff51841f9893fc5419cc2df3df7  fonts/NewCMMath-Regular.otf
```
