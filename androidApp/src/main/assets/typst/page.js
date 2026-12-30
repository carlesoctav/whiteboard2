"use strict";
/*
 * Shows the items of a note. The app calls showItems(page), see ItemPage.kt, and learns about a tap on
 * a problem statement only through navigation to open/<render>, which it stops and handles itself. There
 * is no bridge object.
 *
 * All texts are untrusted. Plain ones get into the page as text nodes. Typst ones are compiled to HTML
 * in a worker (typst-wasm JSPI):
 *   - Problems (statement, marks, unlocked solution) are parsed with DOMParser and reconstructed
 *     without scripts, styles, frames, forms, event handlers, and unsafe URLs. page.css has the styles for math.
 *   - Explanations (interactive = true) are rendered inside <iframe sandbox="allow-scripts" srcdoc="...">
 *     with no allow-same-origin, so interactive JS/Canvas/games run cleanly and cannot reach this page.
 *     The app asks touched() whether a finger may swipe there. A script that never ends stops this whole
 *     page: the app notices, starts it again, and marks the item as stuck.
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
  const LARGEST_HTML = 4_000_000;
  const CACHE_BYTES = 60_000_000;

  const HTML_NS = "http://www.w3.org/1999/xhtml";
  const SVG_NS = "http://www.w3.org/2000/svg";
  const MATH_NS = "http://www.w3.org/1998/Math/MathML";
  const XLINK_NS = "http://www.w3.org/1999/xlink";

  const FORBIDDEN_TAGS = new Set([
    "script", "style", "iframe", "frame", "frameset", "object", "embed", "applet",
    "meta", "link", "base", "form", "input", "button", "textarea", "select", "option",
    "noscript", "template", "title", "head", "audio", "video", "source", "track",
    "portal", "foreignobject",
  ]);
  const FORBIDDEN_ATTRS = new Set([
    "srcdoc", "formaction", "action", "autofocus", "ping", "srcset", "dynsrc", "lowsrc",
  ]);
  const URL_ID_ATTRS = new Set(["clip-path", "mask", "fill", "stroke", "filter", "marker-start", "marker-mid", "marker-end"]);
  const SAFE_DATA_IMAGE = /^data:image\/(?:png|jpeg|jpg|webp|gif|svg\+xml)(?:;charset=[^;,]+)?;base64,[a-z0-9+/=\s]+$/i;

  const root = document.getElementById("page");
  const session = new URLSearchParams(location.search).get("session");

  // ---- Cache of compiled HTML ----

  const request = (r) => new Promise((resolve, reject) => {
    r.onsuccess = () => resolve(r.result);
    r.onerror = () => reject(r.error);
  });

  const opened = new Promise((resolve, reject) => {
    const r = indexedDB.open("typst", 2);
    r.onupgradeneeded = (e) => {
      const db = r.result;
      if (db.objectStoreNames.contains("svg")) db.deleteObjectStore("svg");
      if (!db.objectStoreNames.contains("html")) db.createObjectStore("html"); // key -> { html }
      if (!db.objectStoreNames.contains("use")) db.createObjectStore("use"); // key -> { at, size }
      else e.target.transaction.objectStore("use").clear();
      if (!db.objectStoreNames.contains("compiling")) db.createObjectStore("compiling"); // "now" -> { key, session }
      if (!db.objectStoreNames.contains("crashed")) db.createObjectStore("crashed"); // key -> session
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

  const readCache = (key) => stores(["html", "use"], "readwrite", async (html, use) => {
    const [doc, used] = await Promise.all([request(html.get(key)), request(use.get(key))]);
    if (doc && used) use.put({ ...used, at: Date.now() }, key);
    return doc;
  });

  const writeCache = (key, doc) => stores(["html", "use"], "readwrite", (html, use) => {
    html.put(doc, key);
    use.put({ at: Date.now(), size: doc.html.length }, key);
  });

  const pruneCache = () => stores(["html", "use"], "readwrite", async (html, use) => {
    const [keys, uses] = await Promise.all([request(use.getAllKeys()), request(use.getAll())]);
    const newestFirst = keys.map((key, i) => ({ key, ...uses[i] })).sort((a, b) => b.at - a.at);
    let room = CACHE_BYTES;
    for (const { key, size } of newestFirst) {
      room -= size;
      if (room >= 0) continue;
      html.delete(key);
      use.delete(key);
    }
  });

  // ---- Compiling ----

  /** What a text became: { html } or { message, details }. Lives while its item is near. */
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
    // After a stuck script the app ended the process, and what was compiling had nothing to do with it.
    const wasStopped = new URLSearchParams(location.search).has("stopped");
    const last = wasStopped ? undefined : await request(compiling.get("now"));
    if (last && last.session === session) crashed.put(session, last.key);
    compiling.clear();
    const [keys, sessions] = await Promise.all([request(crashed.getAllKeys()), request(crashed.getAll())]);
    keys.forEach((key, i) => {
      if (last?.session === session && last.key === key || sessions[i] === session) {
        failures.set(key, { message: "This text is too much for the tablet." });
      } else {
        crashed.delete(key);
      }
    });
  });

  let loading = null;
  /** The parts of the compiler. They stay in memory, so a worker that was ended is replaced quickly. */
  function load() {
    loading ??= (async () => {
      const bytes = async (path) => (await fetch(path)).arrayBuffer();
      // Compiling while loading is faster, but not every WebView accepts it for a packaged file.
      const wasm = (path) => WebAssembly.compileStreaming(fetch(path)).catch(async () => WebAssembly.compile(await bytes(path)));
      const [core1, core2, core3, ...fonts] = await Promise.all([
        wasm("typst-wasm/engine/engine.core.wasm"),
        wasm("typst-wasm/engine/engine.core2.wasm"),
        wasm("typst-wasm/engine/engine.core3.wasm"),
        ...FONTS.map((name) => bytes("fonts/" + name)),
      ]);
      return {
        coreModules: {
          "engine.core.wasm": core1,
          "engine.core2.wasm": core2,
          "engine.core3.wasm": core3,
        },
        fonts,
      };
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

  /** The compiled HTML of [text], or why there is none. Null when a more urgent text needs the compiler first. */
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
    stats.push({ key: text.key, ms: performance.now() - began, size: answer.html?.length });
    if (answer.endless || answer.broken || answer.later) {
      ready.terminate();
      worker = null;
      startWorker().catch(() => { worker = loading = null; });
      if (answer.later) return null;
      return fail(text, answer.endless ? "This text takes too long to draw." : "This text can't be drawn.", answer.broken);
    }
    if (answer.errors) return fail(text, "This text has a mistake in it, so it can't be shown.", describe(answer.errors));
    const doc = { html: answer.html };
    if (doc.html.length > LARGEST_HTML) return fail(text, "This text is too long to draw.");
    writeCache(text.key, doc);
    return doc;
  }

  function fail(text, message, details) {
    failures.set(text.key, { message, details });
    return failures.get(text.key);
  }

  let linesBefore = 0;
  function describe(errors) {
    return errors.slice(0, 3).map(({ message, line, range }) => {
      let mapped = null;
      if (typeof line === "number" && line > 0) mapped = line - linesBefore;
      else if (range) mapped = Number(range.split(":")[0]) + 1 - linesBefore;
      const reason = message.startsWith("failed to load package") || message.includes("packages can't be used here")
        ? "packages can't be used here"
        : message.startsWith("failed to load file") || message.includes("other files can't be used here")
        ? "other files can't be used here"
        : message.split(", hints: ")[0].slice(0, 300);
      return (mapped && mapped > 0 ? "Line " + mapped + ": " : "") + reason;
    }).join("\n");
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
        results.set(working.key, result);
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

  /**
   * Chrome gives a bracket that can stretch the room of its widest size, so f(x) gets gaps. Only
   * brackets around something tall need to stretch. Also runs inside the frame of an explanation.
   */
  function tightenBrackets(node) {
    for (const row of node.querySelectorAll("mrow")) {
      if (row.querySelector("mfrac, mtable, munder, mover, munderover, msqrt, mroot")) continue;
      if (/[\u220f-\u2211\u222b-\u2233\u22c0-\u22c3\u2a00-\u2a1c]/.test(row.textContent)) continue; // Sums and integrals.
      for (const mo of row.children) {
        if (mo.localName === "mo" && !mo.hasAttribute("stretchy") && /^[()[\]{}|\u2016\u2308-\u230b\u27e8\u27e9]$/.test(mo.textContent)) {
          mo.setAttribute("stretchy", "false");
        }
      }
    }
  }

  // ---- Sanitizer for non-interactive Problem HTML ----

  let svgScopeCounter = 0;

  function sanitizeStyle(value) {
    if (/url\s*\(|expression\s*\(|@import|behavior\s*:|position\s*:\s*fixed/i.test(value)) return null;
    return value;
  }

  function sanitizeProblemHtml(html) {
    const parsed = new DOMParser().parseFromString(html, "text/html");
    const wrapper = el("div", "typst-html");
    const idPrefix = "t" + (++svgScopeCounter) + "_";

    function copyNode(node, inSvg) {
      if (node.nodeType === Node.TEXT_NODE) {
        return document.createTextNode(node.nodeValue || "");
      }
      if (node.nodeType !== Node.ELEMENT_NODE) return null;

      const ns = node.namespaceURI || HTML_NS;
      if (ns !== HTML_NS && ns !== SVG_NS && ns !== MATH_NS) return null;

      const rawTag = node.localName;
      const lowerTag = rawTag.toLowerCase();
      if (FORBIDDEN_TAGS.has(lowerTag)) return null;

      const nextInSvg = inSvg || ns === SVG_NS;
      if (ns === HTML_NS && lowerTag === "img") {
        const srcAttr = node.getAttribute("src");
        if (!srcAttr || !SAFE_DATA_IMAGE.test(srcAttr.trim())) return null;
      }
      let target;
      if (ns === HTML_NS && lowerTag === "a") {
        // Problem statements tap to open scratch pages; neutralize nested links cleanly.
        target = document.createElement("span");
        target.className = "typst-link";
      } else if (ns === HTML_NS) {
        target = document.createElement(lowerTag);
      } else {
        target = document.createElementNS(ns, rawTag);
      }

      for (const attr of node.attributes) {
        const name = attr.name;
        const lower = name.toLowerCase();
        const value = attr.value;
        if (lower.startsWith("on") || FORBIDDEN_ATTRS.has(lower)) continue;
        if (lower === "style") {
          const safeStyle = sanitizeStyle(value);
          if (safeStyle) target.setAttribute("style", safeStyle);
          continue;
        }
        if (lower === "id") {
          // Namespace all IDs so multiple #html.frame SVGs never collide with each other or host DOM.
          if (nextInSvg && value) target.setAttribute("id", idPrefix + value);
          continue;
        }
        if (lower === "href" || lower === "xlink:href") {
          if (nextInSvg && value.startsWith("#") && value.length > 1) {
            const scoped = "#" + idPrefix + value.slice(1);
            if (attr.namespaceURI === XLINK_NS || lower === "xlink:href") {
              target.setAttributeNS(XLINK_NS, "xlink:href", scoped);
            } else {
              target.setAttribute("href", scoped);
            }
          } else if (nextInSvg && lowerTag === "image" && SAFE_DATA_IMAGE.test(value.trim())) {
            target.setAttribute("href", value.trim());
          }
          continue;
        }
        if (lower === "src") {
          if (lowerTag === "img" && SAFE_DATA_IMAGE.test(value.trim())) {
            target.setAttribute("src", value.trim());
          }
          continue;
        }
        if (nextInSvg && URL_ID_ATTRS.has(lower) && /^url\(\s*#[^)]+\s*\)$/i.test(value.trim())) {
          const ref = value.trim().slice(value.indexOf("#") + 1, value.lastIndexOf(")")).trim();
          target.setAttribute(name, "url(#" + idPrefix + ref + ")");
          continue;
        }
        if (lower === "class" && ns === HTML_NS && lowerTag === "a") continue;
        if (attr.namespaceURI) {
          target.setAttributeNS(attr.namespaceURI, name, value);
        } else {
          target.setAttribute(name, value);
        }
      }

      for (const child of node.childNodes) {
        const clean = copyNode(child, nextInSvg);
        if (clean) target.append(clean);
      }
      return target;
    }

    for (const child of parsed.body.childNodes) {
      const clean = copyNode(child, false);
      if (clean) wrapper.append(clean);
    }
    tightenBrackets(wrapper);
    return wrapper;
  }

  // ---- Explanations ----

  /**
   * Runs in the frame of an explanation, before its own scripts, and tells this page about a place in it:
   * whether a swipe may start there, and whether the text can scroll further up or down. A drag belongs to
   * controls, to what scrolls sideways, and to what listens for a moving finger itself.
   */
  function frameScript() {
    const DRAG_EVENTS = /^(touchstart|touchmove|pointerdown|pointermove|mousedown|mousemove)$/;
    const CONTROLS = "button, input, select, textarea, canvas, video, audio, label, summary, [contenteditable], [draggable=true], [role=button], [role=slider]";
    const dragged = new WeakSet();
    const add = EventTarget.prototype.addEventListener;
    EventTarget.prototype.addEventListener = function (type, ...rest) {
      if (DRAG_EVENTS.test(type) && this instanceof Element) dragged.add(this);
      return add.call(this, type, ...rest);
    };
    const own = (node) => dragged.has(node) || node.matches(CONTROLS) || getComputedStyle(node).touchAction === "none" ||
      ["ontouchstart", "ontouchmove", "onpointerdown", "onpointermove", "onmousedown", "onmousemove"].some((name) => node[name]);
    add.call(window, "message", ({ source, data }) => {
      if (source !== parent || !data?.touch) return;
      const page = document.scrollingElement;
      let free = true, atTop = true, atEnd = true;
      for (let node = document.elementFromPoint(data.x, data.y); node; node = node.parentElement) {
        const isRoot = node === page || node === document.body || node === document.documentElement;
        if (!isRoot && own(node)) free = false;
        const { overflowX, overflowY } = getComputedStyle(node);
        const scrolls = (overflow) => overflow === "auto" || overflow === "scroll";
        if (!isRoot && scrolls(overflowX) && node.scrollWidth > node.clientWidth + 1) free = false;
        if (node === page || (!isRoot && scrolls(overflowY))) {
          if (node.scrollTop > 1) atTop = false;
          if (node.scrollTop + node.clientHeight < node.scrollHeight - 1) atEnd = false;
        }
      }
      parent.postMessage({ touch: data.touch, free, atTop, atEnd }, "*");
    });
  }

  /** Goes before everything else, so the text can still change the font and the page is still in standards mode. */
  const FRAME_START = "<!DOCTYPE html><style>" +
    ["Regular", "Bold"].map((weight) => "@font-face{font-family:NewComputerModernMath;font-weight:" + (weight === "Bold" ? 700 : 400) +
      ";src:url(\"" + new URL("fonts/NewCMMath-" + weight + ".otf", location.href) + "\")}").join("") +
    "math{font-family:NewComputerModernMath,math;font-size:1.1em}math[display=block]{margin:.85em 0}" +
    "svg.typst-frame{max-width:100%;height:auto}</style>" +
    "<script>(" + frameScript + ")();document.addEventListener(\"DOMContentLoaded\",()=>(" + tightenBrackets + ")(document))</" + "script>";

  let touch = 0; // The last one that the app asked about.
  let touchedAt = null; // The answer for it.
  const shownFrame = () => root.querySelector(".sheet.shown iframe");

  window.addEventListener("message", ({ source, data }) => {
    if (source !== shownFrame()?.contentWindow || data?.touch !== touch) return;
    touchedAt = { free: data.free === true, atTop: data.atTop === true, atEnd: data.atEnd === true };
  });

  /**
   * The app calls this when a finger comes down at [x], [y] in an explanation, and again until there is an
   * answer: { free, atTop, atEnd }, or null when it isn't known yet.
   */
  window.touched = (number, x, y) => {
    if (touch !== number) {
      touch = number;
      const frame = shownFrame();
      touchedAt = frame ? null : { free: true, atTop: true, atEnd: true };
      const place = frame?.getBoundingClientRect();
      frame?.contentWindow.postMessage({ touch, x: x - place.left, y: y - place.top }, "*");
    }
    return touchedAt;
  };

  // ---- Drawing ----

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
    const svg = document.createElementNS(SVG_NS, "svg");
    svg.setAttribute("viewBox", "0 0 24 24");
    svg.setAttribute("aria-hidden", "true");
    const path = document.createElementNS(SVG_NS, "path");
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

  /** The place of a Typst text. A new version of the text replaces the old rendering once ready. */
  function typst(text, old, interactive = false) {
    const box = old ?? el("div", "typst");
    box.interactive = interactive;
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
    if (!box.wants) return;
    const entry = results.get(box.wants.key);
    if (!entry) return;
    const key = box.wants.key;
    const { html, message: text, details } = entry;
    if (!html) {
      box.shownKey = null;
      box.replaceChildren(message(text, details));
      forgetUnused();
      return;
    }
    if (box.interactive) {
      const sheetNode = box.closest(".sheet");
      if (!sheetNode || !sheetNode.classList.contains("shown")) {
        // Keep interactive iframe unmounted while hidden so scripts/canvases measure real viewport when shown.
        if (box.shownKey !== null) {
          box.shownKey = null;
          box.replaceChildren();
        }
        return;
      }
      if (box.shownKey === key && box.firstElementChild instanceof HTMLIFrameElement) return;
      const frame = document.createElement("iframe");
      frame.className = "interactive-frame";
      frame.setAttribute("sandbox", "allow-scripts");
      frame.title = "Interactive explanation";
      frame.srcdoc = FRAME_START + html.replace(/^\s*<!doctype html>/i, "");
      box.shownKey = key;
      box.replaceChildren(frame);
      forgetUnused();
      return;
    }
    if (box.shownKey === key) return;
    const sanitized = sanitizeProblemHtml(html);
    box.shownKey = key;
    box.replaceChildren(sanitized);
    forgetUnused();
  }

  const sheets = new Map(); // id -> { node, json, boxes, open, interactive, link }

  /** Draws [item], keeping previous DOM until updated texts are compiled. */
  function draw(item, initiallyOpen = false) {
    let sheet = sheets.get(item.id);
    const json = JSON.stringify(item);
    if (!sheet) {
      sheet = {
        node: el("section", item.interactive ? "sheet interactive" : "sheet"),
        boxes: new Map(),
        open: initiallyOpen,
        interactive: Boolean(item.interactive),
      };
      sheets.set(item.id, sheet);
      root.append(sheet.node);
    }
    if (sheet.json === json) return sheet;
    sheet.json = json;
    sheet.interactive = Boolean(item.interactive);
    sheet.node.classList.toggle("interactive", sheet.interactive);
    const old = sheet.boxes;
    sheet.boxes = new Map();
    const box = (name, text, interactive = false) => {
      const node = typst(text, old.get(name), interactive);
      sheet.boxes.set(name, node);
      return node;
    };

    if (sheet.interactive) {
      sheet.link = null;
      sheet.node.replaceChildren(item.stuck
        ? message("This explanation is broken: its script never ends, so it was stopped. Ask the AI to fix it.")
        : box("statement", item.statement, true));
      return sheet;
    }

    const nodes = [];
    if (item.source) nodes.push(el("p", "source", item.source));
    if (item.title) nodes.push(el("h1", "", item.title));
    if (item.status) nodes.push(status(item.status));
    if (item.opensPages) {
      const container = el("div", "statement");
      const openLink = el("a", "hint", "Tap to open your pages");
      openLink.draggable = false;
      container.addEventListener("click", (ev) => {
        if (ev.target === openLink) return;
        const sel = window.getSelection();
        if (sel && !sel.isCollapsed) return;
        openLink.click();
      });
      container.append(box("statement", item.statement, false), openLink);
      sheet.link = openLink;
      nodes.push(container);
    } else {
      sheet.link = null;
      nodes.push(box("statement", item.statement, false));
    }
    const [newest, ...earlier] = item.marks;
    if (newest) {
      nodes.push(el("h2", "", "Feedback"), status(newest));
      if (newest.feedback) nodes.push(box("mark " + newest.id, newest.feedback, false));
    }
    if (earlier.length) {
      const details = el("details");
      details.append(el("summary", "", earlier.length === 1 ? "1 earlier mark" : earlier.length + " earlier marks"));
      for (const mark of earlier) {
        details.append(status(mark));
        if (mark.feedback) details.append(box("mark " + mark.id, mark.feedback, false));
      }
      details.open = sheet.open;
      details.addEventListener("toggle", () => {
        sheet.open = details.open;
        want(near.flatMap(textsOf));
      });
      nodes.push(details);
    }
    if (item.solution) nodes.push(el("h2", "", "Solution"), box("solution", item.solution, false));
    sheet.node.replaceChildren(...nodes);
    return sheet;
  }

  /** The texts to compile, most urgent first. Earlier marks wait until they are unfolded. */
  function textsOf(item) {
    if (item.stuck) return [];
    const marks = sheets.get(item.id)?.open ? item.marks : item.marks.slice(0, 1);
    return [item.statement, ...marks.map((mark) => mark.feedback), item.solution].filter(Boolean);
  }

  let dark = null;
  let near = []; // The shown item first, then its neighbours.
  let shownId = null;

  window.showItems = (page) => {
    render = page.render;
    linesBefore = page.linesBefore;
    const style = document.documentElement.style;
    for (const [name, value] of Object.entries(page.colors)) style.setProperty("--" + name, value);
    style.setProperty("--column", page.column + "px");
    style.setProperty("--margin", page.margin + "px");

    near = page.items;
    const ids = new Set(near.map((item) => item.id));
    const themeChanged = dark !== page.dark;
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
      document.body.classList.remove("interactive-mode");
      root.classList.remove("interactive-mode");
      want([]);
      forgetUnused();
      return;
    }
    const shownInteractive = Boolean(near[0].interactive);
    document.body.classList.toggle("interactive-mode", shownInteractive);
    root.classList.toggle("interactive-mode", shownInteractive);

    for (const item of near) {
      const sheet = draw(item, wasOpen.has(item.id));
      const isShown = item === near[0];
      sheet.node.classList.toggle("shown", isShown);
      if (sheet.link) sheet.link.href = "open/" + render;
      if (sheet.interactive) {
        const box = sheet.boxes.get("statement");
        if (box) {
          if (isShown && box.wants && results.has(box.wants.key)) {
            fill(box);
          } else if (!isShown && box.shownKey) {
            box.shownKey = null;
            box.replaceChildren();
          }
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
    for (const key of results.keys()) {
      if (!used.has(key)) results.delete(key);
    }
  }

  /** Whether the shown item has all its texts drawn, or a message in their place. */
  window.isDrawn = () => !root.querySelector(".sheet.shown > .typst .waiting, .sheet.shown > .statement .typst .waiting");

  findCrash.then(() => startWorker()).catch(() => { worker = loading = null; });
  setTimeout(pruneCache, 20_000);
})();
