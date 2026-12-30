# Typst on the tablet

`page.html` shows the items of a note. Their Typst is compiled to HTML in `worker.js`, inside the app's WebView and without a network. `ItemsWebView.kt` serves these files and nothing else.

- **Problems** (`ItemType.PROBLEM`) compile via `typst-wasm` (`format: "html"`), pass through the DOM allowlist sanitizer in `page.js` (stripping scripts/iframes/forms/event handlers while keeping native MathML and `#html.frame` SVG), and stay tappable to open scratch pages.
- **Explanations** (`ItemType.EXPLANATION`) compile via `typst-wasm` (`format: "html"`) and run inside `<iframe sandbox="allow-scripts" srcdoc="...">` so interactive widgets, games, canvases, and simulations work offline.

| Folder | From | License |
|---|---|---|
| `typst-wasm/` | npm `typst-wasm` 1.0.0 (JSPI backend, contains **Typst 0.15.0**) | MIT, `typst-wasm/LICENSE` |
| `fonts/` | the fonts built into Typst, from github.com/typst/typst-assets v0.15.1, `files/fonts` | OFL, GUST and Bitstream Vera, `fonts/NOTICE` |

One intentional 1-line edit in `typst-wasm/index.js`: line 1 changes `import { parseTarGzip } from "nanotar";` to `import { parseTarGzip } from "./nanotar.js";` (a 4-line offline stub that rejects `@preview` packages without needing an import map inside a module Web Worker). All WASM binaries and fonts are unchanged.

sha256 of the upstream tarball:

```
e56879d24b8f897900276bdaec797411f0798490ae9c26524d2442832d901ef0  typst-wasm-1.0.0.tgz
```

and of the packaged files:

```
7ba5446213016d153dc1c96ef348ba6a012214a0af5007342bf1c5de336ae40f  typst-wasm/index.js
4e660f1b8afcedbe8171e303f9f1d8dbd74ae372d08b63854d1e6a2b0e93df8c  typst-wasm/nanotar.js
d88e986c1772b86b5efd947050fdc77c295f239991c2911dec649ea83f15ddeb  typst-wasm/engine/engine.core.wasm
3d10dc591b72766b312aaaed1bd92beb51c5158213e868855ea048a918fe2528  typst-wasm/engine/engine.core2.wasm
bc8dc07aa6fe0b0ee564cff611529a7bac78102672a6fc22b70d360a8768fa9b  typst-wasm/engine/engine.core3.wasm
91713a71d550bba22c2a6b2bb2a9ad8f9a159e12e4e9f0a5b2677998ba21213e  fonts/DejaVuSansMono-BoldOblique.ttf
bce60f1b4421acd9ea51ba6623d7024ecbe6817a953e3654df62a5e6bdf8f769  fonts/DejaVuSansMono-Bold.ttf
742097840c541870e8d6dc5c9b37bb1ceeea6c0dedd1d475faf903ef9df734b0  fonts/DejaVuSansMono-Oblique.ttf
b4a6c3e4faab8773f4ff761d56451646409f29abedd68f05d38c2df667d3c582  fonts/DejaVuSansMono.ttf
47a665259f09f554f5d133d7718cdad43ff462c6a6b2328f38023465e62d57ce  fonts/LibertinusSerif-BoldItalic.otf
0264914210ed51b3231ebc92ce529e9f2e166ba9eebf0cd4a579558690a27b64  fonts/LibertinusSerif-Bold.otf
9a393d63d6e05f620d3dc0190dfd35a8ede58c0808cf0fc9de7fcb9c723e4c24  fonts/LibertinusSerif-Italic.otf
fcf06307a77367394fcb0ccb241e59eea70dba3d732be309647611224679c733  fonts/LibertinusSerif-Regular.otf
397f0d7aba35ae6a988948ae046c14c6b1e0d270fcc6e292b8bc29fd625c6101  fonts/LibertinusSerif-SemiboldItalic.otf
a4b3f28e85881db34695c1f005e4c79233a6caf3a2bd286c9b418c025fb99308  fonts/LibertinusSerif-Semibold.otf
fb53f43500c8ffbcc6dfdea5a519961d475543174ea2a0dcbe16c08510299fdf  fonts/NewCM10-BoldItalic.otf
40b0b32b63655fe802679ee4a14adb29c762a4712095d9c84cf7df7852b5152e  fonts/NewCM10-Bold.otf
a55d07607eec48889b6e7e7d51d7703c3beb915a39690f34fe01b4e2a744a9d6  fonts/NewCM10-Italic.otf
328698d764ccdf7acf6bc1088aefd83a237f6a1d8b812de1e77ac5e4483bf3d1  fonts/NewCM10-Regular.otf
c6c0e060da57d4f44274705afb956013047231dc62be5a4b02a351ab0dc43f2f  fonts/NewCMMath-Bold.otf
2ea09ebc9167b1e1a66f31390dc917f2d4004ecfca72d51b28010e4ad6becd95  fonts/NewCMMath-Book.otf
d66ac1cc91c55c24d3636ae2df1238076debdff51841f9893fc5419cc2df3df7  fonts/NewCMMath-Regular.otf
```

## Updating

Keep the Typst minor version matched with `TypstPage.TYPST_VERSION` on the server (`0.15.x`). Get `typst-wasm` with `npm pack`, copy `LICENSE`, `dist/index.js`, and `dist/engine/engine.core*.wasm`, patch the `nanotar` import to `./nanotar.js`, keep `FONTS` in `page.js` in the order of `typst_assets::fonts()`, and bump `COMPILER_VERSION` in `ItemPage.kt` so old cached HTML is ignored.
