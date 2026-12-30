"use strict";
/*
 * Draws a course page. The app calls showPage(page) and learns about taps only through navigation
 * to action/<render>/<index>, which it stops and handles itself. There is no bridge object.
 *
 * All course text is untrusted. It gets into the page as text nodes, or as Markdown that has passed
 * the allow-list in clean().
 */
(() => {
  const root = document.getElementById("page");
  const MARK = /\uE000(\d+)\uE001/;
  const ALLOWED = new Set(["P", "BR", "STRONG", "EM", "DEL", "CODE", "PRE", "UL", "OL", "LI", "BLOCKQUOTE", "HR",
    "H1", "H2", "H3", "H4", "H5", "H6", "TABLE", "THEAD", "TBODY", "TR", "TH", "TD"]);

  // Raw HTML is shown as text. Links and images keep only their text.
  marked.use({
    gfm: true,
    renderer: {
      html(token) { return escapeHtml(token.text); },
      link(token) { return this.parser.parseInline(token.tokens); },
      image(token) { return escapeHtml(token.text); },
      checkbox(token) { return token.checked ? "☑ " : "☐ "; },
    },
  });

  function escapeHtml(text) {
    return text.replace(/[&<>"']/g, (c) => "&#" + c.charCodeAt(0) + ";");
  }

  function el(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text) node.textContent = text;
    return node;
  }

  /** Copies the allowed elements of parsed HTML, without attributes. Anything else becomes its text. */
  function clean(from, to, math, inCode) {
    for (const node of from.childNodes) {
      if (node.nodeType === Node.TEXT_NODE) {
        addText(to, node.data, math, inCode);
      } else if (node.nodeType === Node.ELEMENT_NODE) {
        if (!ALLOWED.has(node.tagName)) {
          to.append(node.textContent);
          continue;
        }
        const copy = document.createElement(node.tagName);
        if (node.tagName === "OL" && node.start !== 1) copy.start = node.start;
        if (node.tagName === "TABLE") {
          const box = el("div", "table");
          box.append(copy);
          to.append(box);
        } else {
          to.append(copy);
        }
        clean(node, copy, math, inCode || node.tagName === "CODE");
      }
    }
  }

  function addText(to, text, math, inCode) {
    const parts = text.split(MARK); // text, index, text, index, ...
    for (let i = 0; i < parts.length; i++) {
      if (i % 2 === 0) {
        if (parts[i]) to.append(parts[i]);
        continue;
      }
      const span = math[Number(parts[i])];
      if (!span) continue;
      const source = span.d ? "$$" + span.t + "$$" : "$" + span.t + "$";
      if (inCode) to.append(source);
      else to.append(renderMath(span, source));
    }
  }

  function renderMath(span, source) {
    const box = el("span", span.d ? "" : "math-inline");
    try {
      katex.render(span.t, box, {
        displayMode: !!span.d, throwOnError: true, strict: false, trust: false, maxSize: 50, maxExpand: 1000,
      });
      return box;
    } catch (e) {
      return el("span", "math-error", source);
    }
  }

  // Every page has a sheet: the shown one, and one for each neighbour, drawn ahead so that turning to
  // it only makes it visible. A sheet stays in the document, because a frame that is moved loads again.
  // Its finished parts, Markdown and figures, are kept by their source, for when the page is drawn
  // again because a scratch gets ink or a check arrives.
  const sheets = new Map(); // key -> { node, parts }
  let kept = new Map(); // parts of the last drawing
  let used = new Map(); // parts of this drawing
  let hasNewParts = false;
  let frames = {}; // address of each figure that may load, by id

  /** Draws [page] on its sheet. Parts that didn't change stay where they are. */
  function drawPage(page, render) {
    let sheet = sheets.get(page.key);
    if (!sheet) {
      sheet = { node: el("section", "sheet"), parts: new Map() };
      sheets.set(page.key, sheet);
      root.append(sheet.node);
    }
    kept = sheet.parts;
    used = new Map();
    hasNewParts = false;
    const nodes = page.blocks.map((block) => draw(block, render));
    sheet.parts = used;
    const stays = new Set(nodes);
    for (const old of [...sheet.node.childNodes]) if (!stays.has(old)) old.remove();
    let at = sheet.node.firstChild;
    for (const node of nodes) {
      if (node === at) at = at.nextSibling;
      else sheet.node.insertBefore(node, at);
    }
    if (hasNewParts) markWideFormulas(sheet.node);
    return sheet.node;
  }

  /** The part with this [source] from the last drawing, else a new one. */
  function part(source, make) {
    let key = source;
    while (used.has(key)) key += "+"; // the same text twice
    let node = kept.get(key);
    if (!node) {
      node = make();
      hasNewParts = true;
    }
    used.set(key, node);
    return node;
  }

  function markdown(block, inline) {
    return part((inline ? "i" : "b") + JSON.stringify([block.text, block.math]), () => {
      const html = inline ? marked.parseInline(block.text) : marked.parse(block.text);
      const parsed = new DOMParser().parseFromString(html, "text/html").body;
      const node = el(inline ? "span" : "div", inline ? "" : "md");
      clean(parsed, node, block.math || [], false);
      return node;
    });
  }

  /**
   * The code of a figure is untrusted, so it lives in a sandboxed frame without the origin of this
   * page. An interactive figure has no address while its page isn't shown. It is an empty box then.
   */
  function figure(block) {
    const src = frames[block.figure];
    return part("f" + JSON.stringify([block.figure, src, block.height, block.text, block.math]), () => {
      const node = el("figure", "");
      const box = el("div", "frame");
      box.style.height = block.height + "px";
      if (src) {
        const frame = document.createElement("iframe");
        frame.setAttribute("sandbox", block.live ? "allow-scripts" : "");
        frame.setAttribute("allow", "");
        frame.referrerPolicy = "no-referrer";
        frame.title = "Figure";
        frame.className = block.live ? "live" : "drawn";
        // Invisible until then, so a frame that is still empty never flashes white.
        frame.addEventListener("load", () => frame.classList.add("loaded"));
        frame.src = src;
        box.append(frame);
      }
      const caption = el("figcaption");
      caption.append(markdown(block, false));
      node.append(box, caption);
      return node;
    });
  }

  function link(node, action, render) {
    if (action >= 0) node.href = "action/" + render + "/" + action;
    else node.setAttribute("aria-disabled", "true");
    node.setAttribute("role", "button");
    node.draggable = false;
    return node;
  }

  function draw(block, render) {
    switch (block.type) {
      case "title": {
        const node = el("h1");
        node.append(markdown(block, true));
        return node;
      }
      case "meta": {
        const node = el("div", "meta");
        node.append(markdown(block, true));
        return node;
      }
      case "h2": return el("h2", "", block.text);
      case "h3": return el("h3", "", block.text);
      case "text": return el("p", "", block.text);
      case "locked": return el("p", "locked", block.text);
      case "note": return el("p", "note " + block.tone, block.text);
      case "status": return el("p", "status " + block.tone, block.text);
      case "head": {
        const node = el("div", "head");
        node.append(el("b", "", block.text), el("span", "label", block.label));
        return node;
      }
      case "md": return markdown(block, false);
      case "figure": return figure(block);
      case "list": {
        const node = el("ul", "points");
        for (const item of block.blocks) {
          const li = el("li");
          li.append(draw(item, render));
          node.append(li);
        }
        return node;
      }
      case "kp": {
        const node = link(el("a", "kp"), block.action, render);
        const name = el("span", "name");
        name.append(markdown(block, true));
        node.append(name, el("span", "label " + (block.tone || ""), block.label));
        return node;
      }
      case "steps": {
        const node = el("div", "steps");
        for (const step of block.blocks) node.append(draw(step, render));
        return node;
      }
      case "step": {
        const node = link(el("a", "step"), block.action, render);
        const name = el("span", "name");
        name.append(markdown(block, true));
        node.append(name, el("span", "label " + (block.tone || ""), block.label));
        return node;
      }
      case "buttons": {
        const node = el("div", "buttons");
        for (const b of block.buttons) {
          node.append(link(el("a", "button " + b.style + (b.action < 0 ? " off" : ""), b.label), b.action, render));
        }
        return node;
      }
      case "card": {
        const node = el("section", "card " + (block.tone || ""));
        for (const child of block.blocks) node.append(draw(child, render));
        return node;
      }
      default: return document.createTextNode("");
    }
  }

  /** Tables scroll as a whole, so formulas in them need nothing. */
  function markWideFormulas(within) {
    const formulas = [...within.querySelectorAll(".math-inline")].filter((formula) => !formula.closest(".table"));
    const wide = formulas.map((formula) => {
      const room = formula.closest("p, li, h1, div, blockquote, .kp").clientWidth;
      return [...formula.querySelectorAll(".base")].some((part) => part.offsetWidth > room);
    });
    formulas.forEach((formula, i) => formula.classList.toggle("wide", wide[i]));
  }

  /**
   * Which ways something at this point can scroll sideways itself: 1 = on, 2 = back, 3 = both. The
   * point is given as a fraction of the window. The app asks this before a swipe turns the page.
   * 7 = an interactive figure, which gets every drag that starts on it.
   */
  window.innerScroll = (x, y) => {
    let room = 0;
    let node = document.elementFromPoint(x * innerWidth, y * innerHeight);
    if (node && node.closest("figure")?.querySelector(".live")?.parentNode.contains(node)) return 7;
    for (; node && node !== root; node = node.parentElement) {
      if (node.scrollWidth <= node.clientWidth + 1 || getComputedStyle(node).overflowX !== "auto") continue;
      if (node.scrollLeft + node.clientWidth < node.scrollWidth - 1) room |= 1;
      if (node.scrollLeft > 1) room |= 2;
    }
    return room;
  };

  let shownKey = null;
  let drawAhead = 0;
  let restore = null; // Where the page should be scrolled to, until its size is final.

  function applyRestore() {
    if (restore !== null) window.scrollTo(0, restore);
  }

  window.addEventListener("resize", () => {
    for (const sheet of sheets.values()) markWideFormulas(sheet.node);
    applyRestore();
  });
  window.addEventListener("touchstart", () => { restore = null; }, { passive: true });

  window.showPage = (page) => {
    for (const [name, value] of Object.entries(page.colors)) {
      document.documentElement.style.setProperty("--" + name, value);
    }
    const isNew = page.key !== shownKey;
    const scroll = isNew ? page.scroll : window.scrollY;
    frames = page.frames;
    const near = new Set([page.key, ...page.neighbours.map((other) => other.key)]);
    for (const [key, sheet] of sheets) {
      if (near.has(key)) continue;
      sheet.node.remove();
      sheets.delete(key);
    }
    const node = drawPage(page, page.render);
    for (const sheet of sheets.values()) sheet.node.classList.toggle("shown", sheet.node === node);
    shownKey = page.key;
    window.scrollTo(0, scroll);
    if (isNew) {
      restore = scroll;
      document.fonts.ready.then(applyRestore);
      setTimeout(() => { restore = null; }, 1000);
    }

    // An interactive figure stops as soon as its page is left, and colors change everywhere at once.
    const outdated = (other) => {
      const sheet = sheets.get(other.key);
      return !sheet || other.blocks.some((b) => b.figure && !hasFrame(sheet.node, frames[b.figure]))
        || sheet.node.querySelector(".live");
    };
    const waiting = page.neighbours.filter(outdated);
    for (const other of waiting) {
      if (sheets.get(other.key)?.node.querySelector(".live")) drawPage(other, page.render);
    }
    // The rest after the slide, so drawing ahead never makes it stutter.
    clearTimeout(drawAhead);
    const next = () => {
      const other = waiting.shift();
      if (!other) return;
      drawPage(other, page.render);
      drawAhead = setTimeout(next, 30);
    };
    drawAhead = setTimeout(next, 250);
  };

  function hasFrame(node, src) {
    return !src || [...node.querySelectorAll("iframe")].some((frame) => frame.getAttribute("src") === src);
  }

  /** Whether every figure of the shown page has loaded. */
  window.framesReady = () => !root.querySelector(".sheet.shown iframe:not(.loaded)");

  /** Stops the interactive figures while the course is closed. */
  window.stopFigures = () => {
    for (const frame of root.querySelectorAll(".live")) frame.remove();
  };
})();
