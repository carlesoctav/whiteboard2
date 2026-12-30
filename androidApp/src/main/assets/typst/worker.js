/*
 * Compiles Typst to HTML via typst-wasm (JSPI backend). The texts are untrusted: nothing here gives
 * them a file, a package or the network. An endless text blocks this worker, so page.js ends the
 * worker and starts another one.
 */

let compiler;
let CompileErrorClass;

self.onmessage = async ({ data }) => {
  if (data.start) {
    try {
      await start(data.start);
      self.postMessage({ ready: true });
    } catch (e) {
      self.postMessage({ failed: String(e) });
    }
    return;
  }
  try {
    self.postMessage({ key: data.key, ...(await compile(data.typst)) });
  } catch (e) {
    // The compiler itself broke, so its memory can't be trusted any more.
    const detail = e?.cause ? `${e} (${e.cause})` : String(e);
    self.postMessage({ key: data.key, broken: detail });
  }
};

async function start({ coreModules, fonts }) {
  const mod = await import("./typst-wasm/index.js");
  CompileErrorClass = mod.CompileError;
  const denyFetch = async () => {
    throw new Error("network disabled offline");
  };
  const denyFileLoader = async (request) => {
    if (request.kind === "package") throw new Error("packages can't be used here");
    throw new Error("other files can't be used here");
  };
  compiler = await mod.createTypstCompiler({
    backend: "jspi",
    coreModules,
    fileLoaders: [denyFileLoader],
    fetch: denyFetch,
    packageCache: false,
    memoryPackageCacheCapacity: 0,
    logLevel: "error",
  });
  await compiler.addFonts(...fonts.map((font) => new Uint8Array(font)));
}

async function compile(typst) {
  await compiler.clearFiles();
  await compiler.addSource("main.typ", typst);
  try {
    const res = await compiler.compile({ format: "html", main: "main.typ" });
    return { html: res.output };
  } catch (e) {
    if (CompileErrorClass && e instanceof CompileErrorClass) {
      const errs = (e.diagnostics || []).filter((d) => d.severity === "error");
      if (errs.length) {
        return {
          errors: errs.map((d) => ({
            message: d.message,
            line: typeof d.line === "number" ? d.line : null,
            column: typeof d.column === "number" ? d.column : null,
          })),
        };
      }
      return { errors: [{ message: e.message || "Compilation failed", line: null }] };
    }
    throw e;
  }
}
