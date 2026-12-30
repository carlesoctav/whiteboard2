/*
 * Runs before the scripts of the explanation. The app calls touched() when a finger comes down at x, y, to know
 * whether a swipe may start there, and whether the text can scroll further up or down. A drag belongs to controls,
 * to what scrolls sideways, and to what listens for a moving finger itself.
 */
(() => {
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
  const scrolls = (overflow) => overflow === "auto" || overflow === "scroll";

  window.touched = (x, y) => {
    const page = document.scrollingElement;
    let free = true, atTop = true, atEnd = true;
    for (let node = document.elementFromPoint(x, y); node; node = node.parentElement) {
      const isRoot = node === page || node === document.body || node === document.documentElement;
      if (!isRoot && own(node)) free = false;
      const { overflowX, overflowY } = getComputedStyle(node);
      if (!isRoot && scrolls(overflowX) && node.scrollWidth > node.clientWidth + 1) free = false;
      if (node === page || (!isRoot && scrolls(overflowY))) {
        if (node.scrollTop > 1) atTop = false;
        if (node.scrollTop + node.clientHeight < node.scrollHeight - 1) atEnd = false;
      }
    }
    return { free, atTop, atEnd };
  };
})();
