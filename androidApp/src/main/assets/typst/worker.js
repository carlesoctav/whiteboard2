/*
 * Compiles Typst to SVG. The texts are untrusted: nothing here gives them a file, a package or the
 * network. An endless text blocks this worker, so page.js ends the worker and starts another one.
 */

// The compiler makes a few stubs with `new Function` while it starts, which the policy forbids. They
// are all replaced below, so any function will do.
self.Function = function () {
  return () => { throw new Error("not available"); };
};

let compiler;
let renderer;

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
    self.postMessage({ key: data.key, ...compile(data.typst) });
  } catch (e) {
    // The compiler itself broke, so its memory can't be trusted any more.
    self.postMessage({ key: data.key, broken: String(e) });
  }
};

async function start({ compilerModule, rendererModule, fonts }) {
  const [compilerCode, rendererCode] = await Promise.all([
    import("./compiler/typst_ts_web_compiler.mjs"),
    import("./renderer/typst_ts_renderer.mjs"),
  ]);
  await Promise.all([
    compilerCode.default({ module_or_path: compilerModule }),
    rendererCode.default({ module_or_path: rendererModule }),
  ]);
  const builder = new compilerCode.TypstCompilerBuilder();
  const missing = () => { throw new Error("not available"); };
  await builder.set_access_model({}, () => 0, () => false, (path) => path, missing);
  await builder.set_package_registry({}, missing);
  for (const font of fonts) await builder.add_raw_font(new Uint8Array(font));
  compiler = await builder.build();
  renderer = new rendererCode.TypstRenderer();
}

const BODY_DEFS_AND_CSS = 1 | 2 | 4; // Not 8, which is JavaScript.

function compile(typst) {
  compiler.reset_shadow();
  compiler.add_source("/main.typ", typst);
  const { result, diagnostics } = compiler.compile("/main.typ", null, "vector", 3);
  // Ten compilations later nothing needs the old parts.
  compiler.evict_cache(10);
  if (!result) return { errors: diagnostics.filter((d) => d.severity === "error").map(({ message, range }) => ({ message, range })) };
  const session = renderer.session_from_artifact(result, "vector");
  try {
    return { svg: renderer.svg_data(session, BODY_DEFS_AND_CSS) };
  } finally {
    session.free();
  }
}
