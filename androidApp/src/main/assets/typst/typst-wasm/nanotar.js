// Offline stub replacing the npm "nanotar" dependency of typst-wasm.
// Typst packages (@preview/...) are disabled on the tablet.
export async function parseTarGzip() {
  throw new Error("packages are disabled offline");
}
