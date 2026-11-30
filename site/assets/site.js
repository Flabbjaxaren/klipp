// Klipp's website: the top bar's page tabs follow the scroll, the timeline band plays, sections settle in as reached.
(function () {
  var reduce = window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches;

  // the top bar gets its edge once the page has scrolled
  var bar = document.querySelector(".topbar");
  function onScroll() { if (bar) bar.classList.toggle("scrolled", window.scrollY > 8); }
  window.addEventListener("scroll", onScroll, { passive: true });
  onScroll();

  // page tabs: the one whose section fills the middle of the window is the lit one (as the app's Edit | Color | Audio)
  var tabs = Array.prototype.slice.call(document.querySelectorAll(".tab[data-for]"));
  var sections = tabs.map(function (t) { return document.getElementById(t.getAttribute("data-for")); }).filter(Boolean);
  function light(id) { tabs.forEach(function (t) { t.setAttribute("aria-current", t.getAttribute("data-for") === id ? "true" : "false"); }); }
  if ("IntersectionObserver" in window && sections.length) {
    var seen = {};
    var io = new IntersectionObserver(function (es) {
      es.forEach(function (e) { seen[e.target.id] = e.isIntersecting; });
      var lit = null;
      sections.forEach(function (s) { if (seen[s.id]) lit = lit || s.id; });
      if (lit) light(lit);
    }, { rootMargin: "-45% 0px -50% 0px" });
    sections.forEach(function (s) { io.observe(s); });
  }

  // entrance
  var rise = document.querySelectorAll(".rise");
  if ("IntersectionObserver" in window && !reduce) {
    var ro = new IntersectionObserver(function (es) {
      es.forEach(function (e) { if (e.isIntersecting) { e.target.classList.add("in"); ro.unobserve(e.target); } });
    }, { rootMargin: "0px 0px -8% 0px" });
    rise.forEach(function (el) { ro.observe(el); });
  } else {
    rise.forEach(function (el) { el.classList.add("in"); });
  }

  // ---- the timeline band ----
  var tl = document.querySelector("[data-timeline]");
  if (!tl) return;
  var total = parseFloat(tl.getAttribute("data-length")) || 27;
  var fps = 25;

  // ruler: a tick every second, a label every five
  var ruler = tl.querySelector(".ruler");
  for (var s = 0; s <= total; s++) {
    var i = document.createElement("i");
    i.style.left = (s / total * 100) + "%";
    if (s % 5 === 0) {
      i.className = "major";
      var b = document.createElement("b");
      b.textContent = "00:" + (s < 10 ? "0" : "") + s;
      b.style.left = (s / total * 100) + "%";
      ruler.appendChild(b);
    }
    ruler.appendChild(i);
  }

  // clips placed by their times
  tl.querySelectorAll(".clip[data-in]").forEach(function (c) {
    var a = parseFloat(c.getAttribute("data-in")), z = parseFloat(c.getAttribute("data-out"));
    c.style.left = "calc(" + (a / total * 100) + "% + 2px)";
    c.style.width = "calc(" + ((z - a) / total * 100) + "% - 4px)";
  });

  // waveforms: one seeded shape per clip, so it looks the same on every visit
  function wave(seed, speech) {
    var n = 160, d = "", x, h, r = seed;
    function rnd() { r = (r * 16807) % 2147483647; return r / 2147483647; }
    for (x = 0; x < n; x++) {
      var env = speech ? (Math.sin(x / 7 + seed) > -0.2 ? 1 : 0.18) : 0.75 + 0.25 * Math.sin(x / 3.1);
      h = Math.max(0.06, env * (0.35 + 0.65 * rnd()));
      var y0 = (1 - h) * 50, y1 = 100 - y0;
      d += "M" + (x + 0.5) + " " + y0.toFixed(1) + "V" + y1.toFixed(1);
    }
    return '<svg class="wave" viewBox="0 0 ' + n + ' 100" preserveAspectRatio="none" aria-hidden="true"><path d="' + d + '" stroke="currentColor" stroke-width="0.55" fill="none"/></svg>';
  }
  tl.querySelectorAll(".clip[data-wave]").forEach(function (c, k) {
    c.insertAdjacentHTML("beforeend", wave(k * 97 + 13, c.getAttribute("data-wave") === "speech"));
  });

  // the playhead plays in real time and loops; its chip shows the timecode (hh:mm:ss:ff)
  var head = tl.querySelector(".playhead"), chip = head.querySelector(".time");
  function tc(t) {
    var f = Math.floor(t * fps), ss = Math.floor(f / fps), ff = f % fps;
    return "00:00:" + (ss < 10 ? "0" : "") + ss + ":" + (ff < 10 ? "0" : "") + ff;
  }
  // on a narrow screen the timeline is wider than the window: it scrolls under the playhead, which stays in the
  // middle once it gets there (the app's centered playhead)
  var view = tl.querySelector(".tl-view"), body = tl.querySelector(".tl-body");
  function place(t) {
    head.style.left = (t / total * 100) + "%";
    chip.textContent = tc(t);
    var vw = view.clientWidth, bw = body.scrollWidth;
    var off = bw > vw ? Math.max(0, Math.min(bw - vw, t / total * bw - vw / 2)) : 0;
    body.style.transform = off ? "translateX(" + (-off).toFixed(1) + "px)" : "";
  }
  var start = 3.72;
  if (reduce) { place(start); return; }
  var t0 = null, visible = true, running = false;
  function run() { if (!running) { running = true; requestAnimationFrame(step); } }
  if ("IntersectionObserver" in window) {
    new IntersectionObserver(function (es) { visible = es[0].isIntersecting; if (visible) run(); }).observe(tl);
  }
  function step(now) {
    if (!visible) { running = false; return; }
    if (t0 === null) t0 = now - start * 1000;
    place(((now - t0) / 1000) % total);
    requestAnimationFrame(step);
  }
  run();
})();
