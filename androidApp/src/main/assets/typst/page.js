"use strict";
/*
 * Shows the items of a note. The app calls showItems(page), see ItemPage.kt, and learns about a tap on
 * a statement only through navigation to open/<render>, which it stops and handles itself. There is no
 * bridge object.
 *
 * All texts are untrusted. Plain ones get into the page as text nodes. Typst ones are compiled in a
 * worker, and the SVG is only ever shown as an image, where no script runs, no link works and nothing
 * can be loaded.
 */
(() => {
  // The order of typst_assets::fonts(), since Typst picks the first of two fonts that fit equally well.
  const FONTS = ["LibertinusSerif-Regular.otf", "LibertinusSerif-Bold.otf", "LibertinusSerif-Italic.otf",
    "LibertinusSerif-BoldItalic.otf", "LibertinusSerif-Semibold.otf", "LibertinusSerif-SemiboldItalic.otf",
    "NewCMMath-Bold.otf", "NewCMMath-Book.otf", "NewCMMath-Regular.otf", "NewCM10-Regular.otf", "NewCM10-Bold.otf",
    "NewCM10-Italic.otf", "NewCM10-BoldItalic.otf", "DejaVuSansMono-Bold.ttf", "DejaVuSansMono-BoldOblique.ttf",
    "DejaVuSansMono-Oblique.ttf", "DejaVuSansMono.ttf"];
  const LONGEST_COMPILE_S = 10;
  const LONGEST_IN_THE_WAY_S = 2;
  const LARGEST_SVG = 8_000_000;
  const CACHE_BYTES = 60_000_000;

  const root = document.getElementById("page");
  const session = new URLSearchParams(location.search).get("session");

  // ---- Cache of finished pictures ----

  const request = (r) => new Promise((resolve, reject) => {
    r.onsuccess = () => resolve(r.result);
    r.onerror = () => reject(r.error);
  });

  const opened = new Promise((resolve, reject) => {
    const r = indexedDB.open("typst", 1);
    r.onupgradeneeded = () => {
      r.result.createObjectStore("svg"); // key -> { svg, width, height }
      r.result.createObjectStore("use"); // key -> { at, size }
      r.result.createObjectStore("compiling"); // "now" -> { key, session }
      r.result.createObjectStore("crashed"); // key -> session
    };
    request(r).then(resolve, reject);
  });

  /** Runs [work] on the stores. Without a database, everything still works, only slower. */
  async function stores(names, mode, work) {
    try {
      const transaction = (await opened).transaction(names, mode);
      return await work(...names.map((name) => transaction.objectStore(name)));
    } catch (e) {
      console.warn("No cache: " + e);
      return undefined;
    }
  }

  const readCache = (key) => stores(["svg", "use"], "readwrite", async (svg, use) => {
    const [picture, used] = await Promise.all([request(svg.get(key)), request(use.get(key))]);
    if (picture && used) use.put({ ...used, at: Date.now() }, key);
    return picture;
  });

  const writeCache = (key, picture) => stores(["svg", "use"], "readwrite", (svg, use) => {
    svg.put(picture, key);
    use.put({ at: Date.now(), size: picture.svg.length }, key);
  });

  const pruneCache = () => stores(["svg", "use"], "readwrite", async (svg, use) => {
    const [keys, uses] = await Promise.all([request(use.getAllKeys()), request(use.getAll())]);
    const newestFirst = keys.map((key, i) => ({ key, ...uses[i] })).sort((a, b) => b.at - a.at);
    let room = CACHE_BYTES;
    for (const { key, size } of newestFirst) {
      room -= size;
      if (room >= 0) continue;
      svg.delete(key);
      use.delete(key);
    }
  });

  // ---- Compiling ----

  /** What a text became: { url, width, height } or { message, details }. Lives while its item is near. */
  const results = new Map();
  const failures = new Map(); // key -> { message, details }, so a bad text isn't tried again and again
  let wanted = []; // { key, typst }, most urgent first
  let working = null;
  const stats = (window.stats = []); // For measuring in a test.

  /**
   * A text can use up the memory of this whole process. The page then starts again, and this note
   * from before says which text it was.
   */
  const findCrash = stores(["compiling", "crashed"], "readwrite", async (compiling, crashed) => {
    const last = await request(compiling.get("now"));
    if (last && last.session === session) crashed.put(session, last.key);
    compiling.clear();
    const [keys, sessions] = await Promise.all([request(crashed.getAllKeys()), request(crashed.getAll())]);
    keys.forEach((key, i) => {
      if (last?.session === session && last.key === key || sessions[i] === session) failures.set(key, { message: "This text is too much for the tablet." });
      else crashed.delete(key);
    });
  });

  let loading = null;
  /** The parts of the compiler. They stay in memory, so a worker that was ended is replaced quickly. */
  function load() {
    loading ??= (async () => {
      const bytes = async (path) => (await fetch(path)).arrayBuffer();
      // Compiling while loading is faster, but not every WebView accepts it for a packaged file.
      const wasm = (path) => WebAssembly.compileStreaming(fetch(path)).catch(async () => WebAssembly.compile(await bytes(path)));
      const [compilerModule, rendererModule, ...fonts] = await Promise.all([
        wasm("compiler/typst_ts_web_compiler_bg.wasm"),
        wasm("renderer/typst_ts_renderer_bg.wasm"),
        ...FONTS.map((name) => bytes("fonts/" + name)),
      ]);
      return { compilerModule, rendererModule, fonts };
    })();
    return loading;
  }

  let worker = null; // A promise of a worker that is ready.
  function startWorker() {
    worker ??= load().then((parts) => new Promise((resolve, reject) => {
      const started = new Worker("worker.js", { type: "module" });
      started.onmessage = ({ data }) => (data.ready ? resolve(started) : reject(new Error(data.failed)));
      started.onerror = (e) => reject(new Error(e.message || "The worker didn't start"));
      started.postMessage({ start: parts });
    }));
    return worker;
  }

  function askWorker(ready, { key, typst }) {
    return new Promise((resolve) => {
      let seconds = 0;
      // Counted in ticks and not by the clock, since the tablet may sleep in between.
      const timer = setInterval(() => {
        if (++seconds >= LONGEST_COMPILE_S) finish({ endless: true });
        else if (seconds >= LONGEST_IN_THE_WAY_S && isInTheWay(key)) finish({ later: true });
      }, 1000);
      const finish = (answer) => {
        clearInterval(timer);
        resolve(answer);
      };
      ready.onmessage = ({ data }) => finish(data);
      ready.onerror = (e) => finish({ broken: e.message });
      ready.postMessage({ key, typst });
    });
  }

  /** Whether the shown item waits for a text of another item. */
  function isInTheWay(key) {
    if (!near.length) return false;
    const shown = new Set(textsOf(near[0]).map((text) => text.key));
    return !shown.has(key) && wanted.some((text) => shown.has(text.key));
  }

  /** The picture of [text], or why there is none. Null when a more urgent text needs the compiler first. */
  async function compile(text) {
    const cached = await readCache(text.key);
    if (cached) return cached;
    let ready;
    try {
      ready = await startWorker();
    } catch (e) {
      worker = loading = null;
      return { message: "The typesetter didn't start. Updating Android System WebView may help.", details: String(e) };
    }
    const began = performance.now();
    await stores(["compiling"], "readwrite", (compiling) => request(compiling.put({ key: text.key, session }, "now")));
    const answer = await askWorker(ready, text);
    stores(["compiling"], "readwrite", (compiling) => compiling.clear());
    stats.push({ key: text.key, ms: performance.now() - began, size: answer.svg?.length });
    if (answer.endless || answer.broken || answer.later) {
      ready.terminate();
      worker = null;
      startWorker().catch(() => { worker = loading = null; });
      if (answer.later) return null;
      return fail(text, answer.endless ? "This text takes too long to draw." : "This text can't be drawn.", answer.broken);
    }
    if (answer.errors) return fail(text, "This text has a mistake in it, so it can't be shown.", describe(answer.errors));
    const picture = { svg: answer.svg, ...sizeOf(answer.svg) };
    if (picture.svg.length > LARGEST_SVG) return fail(text, "This text is too long to draw.");
    writeCache(text.key, picture);
    return picture;
  }

  function fail(text, message, details) {
    failures.set(text.key, { message, details });
    return failures.get(text.key);
  }

  let linesBefore = 0;
  function describe(errors) {
    return errors.slice(0, 3).map(({ message, range }) => {
      const line = Number(range.split(":")[0]) + 1 - linesBefore;
      const reason = message.startsWith("failed to load package") ? "packages can't be used here"
        : message.startsWith("failed to load file") ? "other files can't be used here"
        : message.split(", hints: ")[0].slice(0, 300);
      return (range && line > 0 ? "Line " + line + ": " : "") + reason;
    }).join("\n");
  }

  function sizeOf(svg) {
    const start = svg.indexOf("<svg");
    const end = start >= 0 ? svg.indexOf(">", start) : -1;
    const head = start >= 0 && end > start ? svg.slice(start, end) : "";
    const number = (name) => Number(head.match(new RegExp(`\\s${name}="([\\d.]+)`))?.[1] ?? 0);
    return { width: number("width"), height: number("height") };
  }

  function usedKeys() {
    const used = new Set(near.flatMap((item) => [item.statement, item.solution, ...item.marks.map((mark) => mark.feedback)])
      .filter(Boolean).map((text) => text.key));
    for (const box of root.querySelectorAll(".typst")) {
      if (box.shownKey) used.add(box.shownKey);
    }
    return used;
  }

  async function work() {
    if (working) return;
    try {
      while (wanted.length) {
        working = wanted.shift();
        if (results.has(working.key)) continue;
        await findCrash;
        const result = failures.get(working.key) ?? await compile(working);
        if (!result) {
          if (near.flatMap(textsOf).some(({ key }) => key === working.key)) wanted.push(working);
          continue;
        }
        if (!usedKeys().has(working.key)) continue;
        if (result.svg) {
          const url = URL.createObjectURL(new Blob([result.svg], { type: "image/svg+xml" }));
          results.set(working.key, { url, width: result.width, height: result.height });
        } else {
          results.set(working.key, result);
        }
        for (const box of root.querySelectorAll(".typst")) if (box.wants?.key === working.key) fill(box);
      }
    } finally {
      working = null;
    }
  }

  function want(texts) {
    const missing = texts.filter(({ key }) => !results.has(key));
    wanted = missing.filter(({ key }, i) => missing.findIndex((other) => other.key === key) === i && working?.key !== key);
    work();
  }

  // ---- Drawing ----

  let scale = 1;
  let render = 0;

  function el(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text) node.textContent = text;
    return node;
  }

  const ICONS = {
    new: "M12 4a8 8 0 1 0 0 16a8 8 0 1 0 0-16z",
    correct: "M4.5 12.5l5 5l10-11",
    partial: "M12 4a8 8 0 1 0 0 16a8 8 0 1 0 0-16zM8 12h8",
    wrong: "M6 6l12 12M18 6l-12 12",
    again: "M19 12a7 7 0 1 1-2.2-5.1M19 3.5v4.5h-4.5",
  };

  function icon(tone) {
    const ns = "http://www.w3.org/2000/svg";
    const svg = document.createElementNS(ns, "svg");
    svg.setAttribute("viewBox", "0 0 24 24");
    svg.setAttribute("aria-hidden", "true");
    const path = document.createElementNS(ns, "path");
    for (const [name, value] of Object.entries({
      d: ICONS[tone] ?? "", fill: "none", stroke: "currentColor", "stroke-width": "2.4", "stroke-linecap": "round", "stroke-linejoin": "round",
    })) path.setAttribute(name, value);
    svg.append(path);
    return svg;
  }

  function status({ tone, label, date }) {
    const node = el("p", "status " + tone);
    node.append(icon(tone), el("span", "", label));
    if (date) node.append(el("span", "date", date));
    return node;
  }

  /** The place of a Typst text. A new version of the text replaces the old picture once it is ready. */
  function typst(text, old) {
    const box = old ?? el("div", "typst");
    if (box.wants?.key === text.key) return box;
    box.wants = text;
    if (results.has(text.key)) fill(box);
    else if (!box.firstChild) box.append(message("Drawing…", null, "waiting"));
    return box;
  }

  function message(text, details, className = "") {
    const node = el("div", "problem " + className);
    node.append(el("p", "", text));
    if (details) node.append(el("code", "", details));
    return node;
  }

  function fill(box) {
    const entry = results.get(box.wants.key);
    if (!entry) return;
    const { url, width, height, message: text, details } = entry;
    if (!url) {
      box.shownKey = null;
      box.replaceChildren(message(text, details));
      forgetUnused();
      return;
    }
    const image = new Image();
    image.alt = box.wants.typst.split("\n").slice(linesBefore).join("\n"); // Read aloud by TalkBack.
    image.draggable = false;
    image.width = Math.round(width * scale);
    image.height = Math.round(height * scale);
    image.src = url;
    // Swapped when it can be painted, so nothing flashes.
    const key = box.wants.key;
    image.decode().catch(() => {}).then(() => {
      if (box.wants.key === key) {
        box.shownKey = key;
        box.replaceChildren(image);
        forgetUnused();
      }
    });
  }

  const sheets = new Map(); // id -> { node, json, boxes, open }

  /** Draws [item], keeping the pictures from its last drawing until there are new ones. */
  function draw(item, initiallyOpen = false) {
    let sheet = sheets.get(item.id);
    const json = JSON.stringify(item);
    if (!sheet) {
      sheet = { node: el("section", "sheet"), boxes: new Map(), open: initiallyOpen };
      sheets.set(item.id, sheet);
      root.append(sheet.node);
    }
    if (sheet.json === json) return sheet;
    sheet.json = json;
    const old = sheet.boxes;
    sheet.boxes = new Map();
    const box = (name, text) => {
      const node = typst(text, old.get(name));
      sheet.boxes.set(name, node);
      return node;
    };
    const nodes = [];
    if (item.source) nodes.push(el("p", "source", item.source));
    if (item.title) nodes.push(el("h1", "", item.title));
    if (item.status) nodes.push(status(item.status));
    if (item.opensPages) {
      const link = el("a", "statement");
      link.draggable = false;
      link.append(box("statement", item.statement), el("span", "hint", "Tap to open your pages"));
      sheet.link = link;
      nodes.push(link);
    } else {
      nodes.push(box("statement", item.statement));
    }
    const [newest, ...earlier] = item.marks;
    if (newest) {
      nodes.push(el("h2", "", "Feedback"), status(newest));
      if (newest.feedback) nodes.push(box("mark " + newest.id, newest.feedback));
    }
    if (earlier.length) {
      const details = el("details");
      details.append(el("summary", "", earlier.length === 1 ? "1 earlier mark" : earlier.length + " earlier marks"));
      for (const mark of earlier) {
        details.append(status(mark));
        if (mark.feedback) details.append(box("mark " + mark.id, mark.feedback));
      }
      details.open = sheet.open;
      details.addEventListener("toggle", () => {
        sheet.open = details.open;
        want(near.flatMap(textsOf));
      });
      nodes.push(details);
    }
    if (item.solution) nodes.push(el("h2", "", "Solution"), box("solution", item.solution));
    sheet.node.replaceChildren(...nodes);
    return sheet;
  }

  /** The texts to compile, most urgent first. Earlier marks wait until they are unfolded. */
  function textsOf(item) {
    const marks = sheets.get(item.id)?.open ? item.marks : item.marks.slice(0, 1);
    return [item.statement, ...marks.map((mark) => mark.feedback), item.solution].filter(Boolean);
  }

  let dark = null;
  let near = []; // The shown item first, then its neighbours.
  let shownId = null;

  window.showItems = (page) => {
    render = page.render;
    const scaleChanged = scale !== page.scale;
    scale = page.scale;
    linesBefore = page.linesBefore;
    const style = document.documentElement.style;
    for (const [name, value] of Object.entries(page.colors)) style.setProperty("--" + name, value);
    style.setProperty("--column", page.column + "px");
    style.setProperty("--margin", page.margin + "px");

    near = page.items;
    const ids = new Set(near.map((item) => item.id));
    const themeChanged = dark !== page.dark; // An old picture would be dark on dark.
    dark = page.dark;
    const wasOpen = new Set();
    for (const [id, sheet] of sheets) {
      if (ids.has(id) && !themeChanged) continue;
      if (ids.has(id) && sheet.open) wasOpen.add(id);
      sheet.node.remove();
      sheets.delete(id);
    }
    if (!near.length) {
      shownId = null;
      want([]);
      forgetUnused();
      return;
    }
    for (const item of near) {
      const { node, link } = draw(item, wasOpen.has(item.id));
      node.classList.toggle("shown", item === near[0]);
      if (link) link.href = "open/" + render;
    }
    if (scaleChanged) {
      for (const box of root.querySelectorAll(".typst")) {
        const res = box.shownKey && results.get(box.shownKey);
        const img = box.firstElementChild;
        if (res?.url && img instanceof HTMLImageElement) {
          img.width = Math.round(res.width * scale);
          img.height = Math.round(res.height * scale);
        }
      }
    }
    if (shownId !== near[0].id) window.scrollTo(0, 0);
    shownId = near[0].id;
    want(near.flatMap(textsOf));
    forgetUnused();
  };

  function forgetUnused() {
    const used = usedKeys();
    for (const [key, { url }] of results) {
      if (used.has(key)) continue;
      if (url) URL.revokeObjectURL(url);
      results.delete(key);
    }
  }

  /** Whether the shown item has all its pictures, or a message in their place. */
  window.isDrawn = () => !root.querySelector(".sheet.shown > .typst .waiting, .sheet.shown > .statement .waiting");

  findCrash.then(() => startWorker()).catch(() => { worker = loading = null; });
  setTimeout(pruneCache, 20_000);
})();
