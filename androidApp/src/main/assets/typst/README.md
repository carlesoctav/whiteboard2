# Typst on the tablet

`page.html` shows the items of a note. Their Typst is compiled in `worker.js`, inside the app's web view and without a network. `ItemsWebView.kt` serves these files and nothing else.

| Folder | From | License |
|---|---|---|
| `compiler/` | npm `@myriaddreamin/typst-ts-web-compiler` 0.8.0-rc4, which contains **Typst 0.15.1** | Apache-2.0, `compiler/LICENSE` |
| `renderer/` | npm `@myriaddreamin/typst-ts-renderer` 0.8.0-rc4, makes the SVG | Apache-2.0, the same text |
| `fonts/` | the fonts built into Typst, from github.com/typst/typst-assets v0.15.1, `files/fonts` | OFL, GUST and Bitstream Vera, `fonts/NOTICE` |

All files are as published, nothing is changed. sha256 of the packages:

```
e726bf44140be3acab4f1be91eff53d027c47ad5884b03d0b7e98968977bc5c6  myriaddreamin-typst-ts-web-compiler-0.8.0-rc4.tgz
f35a585fa18e72e03165ca509392c52d695d878102ac0673ec38aaab11d8d0d5  myriaddreamin-typst-ts-renderer-0.8.0-rc4.tgz
```

and of the large files:

```
4a502451683cfde21bd002c925cde0eeafc4d110ede25cd2189ad4b2368c0330  compiler/typst_ts_web_compiler_bg.wasm
5adc3495447c54614235ee074570fb2da04429949b9e32a149d4d346292ea9d0  renderer/typst_ts_renderer_bg.wasm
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

The Typst version must be the one of the server, `TypstPage.TYPST_VERSION`, or the AI checks another picture than the reader sees. Get the packages with `npm pack`, copy `pkg/*.mjs` and `pkg/*_bg.wasm`, take the fonts from the matching tag of typst-assets, keep `FONTS` in `page.js` in the order of `typst_assets::fonts()`, and change `COMPILER_VERSION` in `ItemPage.kt`, which also makes old pictures in the cache unused.
