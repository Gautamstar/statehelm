/* Statehelm landing page: replays the recorded crash-recovery run (recording-crash.js) as three
   replica lanes. Each beat is one change that was read from Postgres during a real run. The long
   wait for the lease to expire is compressed. Nothing on the map depends on motion: every beat is
   also written out as text, in the live region and in the event list. */
(function () {
  "use strict";

  var SVG_NS = "http://www.w3.org/2000/svg";
  var rec = window.RECORDING_CRASH;
  var btn = document.getElementById("crash");
  var rideBtn = document.getElementById("ride");
  var fig = document.getElementById("crash-figure");
  var mapFig = document.querySelector(".map:not(.map--crash)");
  var svg = document.getElementById("crash-map");
  var announceEl = document.getElementById("crash-announce");
  var chipEl = document.getElementById("crash-chip");
  var chipTextEl = document.getElementById("crash-chip-text");
  var clockEl = document.getElementById("crash-clock");
  var leaseEl = document.getElementById("crash-lease");
  var logEl = document.getElementById("crash-log");
  var eventsEl = document.getElementById("crash-events");
  if (!rec || !btn || !fig || !svg || !rideBtn || !mapFig) { return; }

  var portraitQuery = window.matchMedia("(max-width: 640px)");
  var reducedMotion = window.matchMedia("(prefers-reduced-motion: reduce)");

  /* Geometry is authored along u (time, left to right) and by lane. The narrow layout turns it
     a quarter turn so time runs down the page and each replica is a column. */
  var LANES = { "replica-1": 0, "replica-2": 1, "replica-3": 2 };
  var LANE_NAMES = ["Replica 1", "Replica 2", "Replica 3"];
  var LANE_TONE = ["violet", "blue", "amber"];
  var U = { Validate: 60, Charge1: 210, Charge2: 410, Notify: 570 };
  var U_KILL = 300;
  var U_END = 650;

  var DWELL_MS = 1500;
  var GAP_MS = 2600;
  var portrait = false;
  var runId = 0;
  var running = false;
  var laneEls = [];
  var laneKind = [];
  var stationEls = {};
  var linkEls = {};
  var killMark = null;
  var beats = [];

  function el(name, attrs, parent) {
    var node = document.createElementNS(SVG_NS, name);
    Object.keys(attrs || {}).forEach(function (k) { node.setAttribute(k, attrs[k]); });
    if (parent) { parent.appendChild(node); }
    return node;
  }

  function pt(u, lane) {
    return portrait ? [70 + lane * 130, 90 + u] : [150 + u, 70 + lane * 105];
  }

  function d(points) {
    return points.map(function (p, i) { return (i === 0 ? "M" : "L") + p[0] + " " + p[1]; }).join(" ");
  }

  /* Beats come straight from the recording; the compressed wait is added between kill and expiry. */
  function prepareBeats() {
    var out = [];
    rec.beats.forEach(function (b) {
      if (b.kind === "lease_end") {
        var kill = out.filter(function (x) { return x.kind === "kill"; })[0];
        out.push({ kind: "gap", t: b.t, from: kill ? kill.t : b.t, src: "step_jobs" });
      }
      out.push(b);
    });
    return out;
  }

  function stationKey(b) { return b.step === "Charge" ? "Charge" + b.attempt : b.step; }

  var STATION_LABEL_SIDE = { Notify: "left" };

  function build() {
    portrait = portraitQuery.matches;
    while (svg.firstChild) { svg.removeChild(svg.firstChild); }
    laneEls = []; laneKind = []; stationEls = {}; linkEls = {}; killMark = null;
    svg.setAttribute("viewBox", portrait ? "0 0 400 790" : "0 30 820 320");

    var rails = el("g", {}, svg);
    for (var i = 0; i < 3; i++) {
      laneEls.push(el("path", { d: d([pt(0, i), pt(U_END, i)]), "class": "lane lane--" + LANE_TONE[i], "data-state": "up" }, rails));
    }

    var links = el("g", {}, svg);
    linkEls.retry = el("path", { d: d([pt(U.Charge1, 1), pt(310, 1), pt(310, 0), pt(U.Charge2, 0)]), "class": "link link--retry", visibility: "hidden" }, links);
    linkEls.next = el("path", { d: d([pt(U.Charge2, 0), pt(490, 0), pt(490, 2), pt(U.Notify, 2)]), "class": "link link--next", visibility: "hidden" }, links);

    var labels = el("g", {}, svg);
    for (var j = 0; j < 3; j++) {
      var p0 = pt(0, j);
      var t1 = el("text", portrait ? { x: p0[0], y: 30, "text-anchor": "middle", "class": "lane-name" } : { x: 6, y: p0[1] - 2, "class": "lane-name" }, labels);
      t1.textContent = LANE_NAMES[j];
      var t2 = el("text", portrait ? { x: p0[0], y: 52, "text-anchor": "middle", "class": "lane-kind" } : { x: 6, y: p0[1] + 18, "class": "lane-kind" }, labels);
      t2.textContent = "running";
      laneKind.push(t2);
    }

    var stations = el("g", {}, svg);
    [["Validate", "Validate"], ["Charge1", "Charge"], ["Charge2", "Charge"], ["Notify", "Notify"]].forEach(function (s) {
      var g = el("g", { "class": "station", "data-state": "idle", visibility: "hidden" }, stations);
      el("circle", { r: 14, "class": "station-ring" }, g);
      el("path", { d: "M-6 0.5 L-1.8 5 L6.5 -5", "class": "station-icon icon-check" }, g);
      el("path", { d: "M-5 -5 L5 5 M5 -5 L-5 5", "class": "station-icon icon-cross" }, g);
      var name = el("text", { "class": "station-name station-text" }, g);
      name.textContent = s[1];
      var kind = el("text", { "class": "station-kind station-text" }, g);
      stationEls[s[0]] = { g: g, kind: kind, name: name, label: STATION_LABEL_SIDE[s[0]] || "right" };
    });
  }

  function placeStation(key, lane) {
    var s = stationEls[key];
    var p = pt(U[key], lane);
    s.g.setAttribute("transform", "translate(" + p[0] + " " + p[1] + ")");
    var left = portrait && s.label === "left";
    var x = portrait ? (left ? -24 : 24) : 0;
    var yn = portrait ? 2 : 40;
    var yk = portrait ? 20 : 58;
    var anchor = portrait ? (left ? "end" : "start") : "middle";
    [[s.name, yn], [s.kind, yk]].forEach(function (pair) {
      pair[0].setAttribute("x", x); pair[0].setAttribute("y", pair[1]); pair[0].setAttribute("text-anchor", anchor);
    });
    s.g.setAttribute("visibility", "visible");
  }

  function setStation(key, state, kindText) {
    var s = stationEls[key];
    s.g.setAttribute("data-state", state);
    if (kindText !== undefined) { s.kind.textContent = kindText; }
  }

  function setChip(state, text) {
    chipEl.setAttribute("data-state", state);
    chipTextEl.textContent = text;
  }

  function fmt(t) { return "+" + t.toFixed(2) + " s"; }

  var SRC_LABEL = { execution_events: "execution_events", step_jobs: "step_jobs", harness: "test harness" };

  function sayFor(b) {
    var who = b.replica ? "Replica " + b.replica.replace("replica-", "") : "";
    switch (b.kind) {
      case "start": return "Execution started.";
      case "claim":
        if (b.step === "Charge" && b.attempt === 1) { return who + " claimed Charge, attempt 1. Its lease runs until " + fmt(rec.leaseEnd) + "."; }
        if (b.step === "Charge") { return who + " claimed Charge again, attempt " + b.attempt + "."; }
        return who + " claimed " + b.step + ", attempt " + b.attempt + ".";
      case "kill": return who + " was killed with SIGKILL while it held Charge. The row in step_jobs is still marked in flight.";
      case "gap": return "Time is compressed here. " + (b.t - b.from).toFixed(1) + " seconds pass and no row in Postgres changes.";
      case "lease_end": return "The lease on Charge has expired.";
      case "reaped": return "The lease reaper returned Charge to pending. The attempt count is still " + b.attempt + ".";
      case "event":
        if (b.type === "ExecutionSucceeded") { return "Execution succeeded. Charge ran on two replicas and the task endpoint received that call twice."; }
        return b.step + " finished and its result was recorded (event " + b.eventId + ").";
      default: return "";
    }
  }

  function logText(b) {
    if (b.kind === "gap") { return "Compressed: " + fmt(b.from) + " to " + fmt(b.t) + " shown in a few seconds"; }
    return sayFor(b).replace(/ Its lease runs until .*$/, "");
  }

  function buildLog() {
    logEl.textContent = "";
    beats.forEach(function (b, i) {
      var li = document.createElement("li");
      li.setAttribute("data-beat", i);
      if (b.kind === "kill") { li.setAttribute("data-failed", ""); }
      var a = document.createElement("span"); a.textContent = fmt(b.kind === "gap" ? b.from : b.t);
      var c = document.createElement("span"); c.textContent = b.kind === "gap" ? "none" : SRC_LABEL[b.src];
      var e = document.createElement("span"); e.textContent = logText(b);
      li.appendChild(a); li.appendChild(c); li.appendChild(e);
      logEl.appendChild(li);
    });
  }

  function resetView() {
    rec.leaseEnd = rec.beats.filter(function (b) { return b.kind === "lease_end"; })[0].t;
    beats = prepareBeats();
    build();
    buildLog();
    setChip("ready", "Ready");
    clockEl.textContent = "+0.00 s";
    leaseEl.textContent = "No step is leased yet.";
    announceEl.textContent = "Press Replay a crash to play back a recorded run in which one replica is killed.";
    btn.textContent = "Replay a crash";
    running = false;
  }

  /* Applies one beat to the map and the readouts. */
  function apply(b) {
    switch (b.kind) {
      case "start":
        leaseEl.textContent = "No step is leased yet."; break;
      case "claim": {
        var key = stationKey(b);
        var lane = LANES[b.replica];
        placeStation(key, lane);
        setStation(key, "active", "attempt " + b.attempt);
        if (key === "Charge2") { linkEls.retry.setAttribute("visibility", "visible"); }
        if (key === "Notify") { linkEls.next.setAttribute("visibility", "visible"); }
        if (key === "Charge1") { leaseEl.textContent = "Charge is leased to replica 2 until " + fmt(rec.leaseEnd) + "."; }
        if (key === "Charge2") { leaseEl.textContent = "Charge is leased to replica 1."; }
        if (key === "Notify") { leaseEl.textContent = "Notify is leased to replica 3."; }
        break;
      }
      case "kill": {
        var lane2 = LANES[b.replica];
        laneEls[lane2].setAttribute("data-state", "dead");
        laneKind[lane2].textContent = "SIGKILL";
        laneKind[lane2].setAttribute("class", "lane-kind lane-kind--bad");
        setStation("Charge1", "failed", "killed");
        var kp = pt(U_KILL, lane2);
        killMark = el("path", { d: "M" + (kp[0] - 9) + " " + (kp[1] - 9) + " L" + (kp[0] + 9) + " " + (kp[1] + 9) + " M" + (kp[0] + 9) + " " + (kp[1] - 9) + " L" + (kp[0] - 9) + " " + (kp[1] + 9), "class": "kill-mark" }, svg);
        leaseEl.textContent = "Charge is still leased to replica 2, which is gone. The lease runs until " + fmt(rec.leaseEnd) + ".";
        break;
      }
      case "gap": break;
      case "lease_end":
        leaseEl.textContent = "The lease on Charge has expired."; break;
      case "reaped":
        leaseEl.textContent = "Charge is pending again, with no owner."; break;
      case "event":
        if (b.type === "ExecutionSucceeded") { setChip("done", "Succeeded"); }
        else if (b.step === "Validate") { setStation("Validate", "done", "done"); }
        else if (b.step === "Charge") { setStation("Charge2", "done", "done"); }
        else if (b.step === "Notify") { setStation("Notify", "done", "done"); }
        if (b.type !== "ExecutionSucceeded") { leaseEl.textContent = "No step is leased."; }
        break;
      default: break;
    }
  }

  function wait(ms, token) {
    return new Promise(function (resolve) { setTimeout(function () { resolve(token === runId); }, ms); });
  }

  /* Counts the clock up through the compressed span so the jump is visible, not silent. */
  function runGap(b, token, instant) {
    clockEl.setAttribute("data-compressed", "");
    if (instant) { clockEl.textContent = fmt(b.t); return wait(GAP_MS, token); }
    return new Promise(function (resolve) {
      var elapsed = 0;
      var timer = setInterval(function () {
        elapsed += 50;
        if (token !== runId) { clearInterval(timer); resolve(false); return; }
        var f = Math.min(1, elapsed / GAP_MS);
        clockEl.textContent = fmt(b.from + (b.t - b.from) * f);
        if (f >= 1) { clearInterval(timer); resolve(true); }
      }, 50);
    });
  }

  function lock(on) {
    if (on) { btn.setAttribute("aria-disabled", "true"); rideBtn.setAttribute("aria-disabled", "true"); }
    else { btn.removeAttribute("aria-disabled"); rideBtn.removeAttribute("aria-disabled"); }
  }

  function show() { fig.hidden = false; mapFig.hidden = true; }

  function play() {
    if (running) { return; }
    show();
    resetView();
    running = true;
    var token = ++runId;
    var instant = reducedMotion.matches;
    var box = fig.getBoundingClientRect();
    if (box.top < 0 || box.bottom > window.innerHeight) {
      fig.scrollIntoView({ block: "center", behavior: instant ? "auto" : "smooth" });
    }
    if (eventsEl) { eventsEl.open = true; }
    lock(true);
    btn.textContent = "Replaying";
    setChip("running", "Running");

    var chain = Promise.resolve(true);
    beats.forEach(function (b, i) {
      chain = chain.then(function (alive) {
        if (!alive || token !== runId) { return false; }
        announceEl.textContent = sayFor(b);
        var li = logEl.querySelector('li[data-beat="' + i + '"]');
        if (li) { li.setAttribute("data-played", ""); }
        if (b.kind === "gap") { return runGap(b, token, instant); }
        clockEl.removeAttribute("data-compressed");
        clockEl.textContent = fmt(b.t);
        apply(b);
        return i === beats.length - 1 ? true : wait(DWELL_MS, token);
      });
    });
    chain.then(function (alive) {
      if (!alive || token !== runId) { return; }
      running = false;
      lock(false);
      btn.textContent = "Replay the crash again";
    });
  }

  btn.addEventListener("click", function () {
    if (btn.getAttribute("aria-disabled") === "true") { return; }
    play();
  });

  /* Pressing Replay a run brings the first map back. This script loads before app.js, so the
     figure is visible again before that handler measures it. */
  rideBtn.addEventListener("click", function () {
    if (rideBtn.getAttribute("aria-disabled") === "true") { return; }
    runId++; running = false;
    fig.hidden = true; mapFig.hidden = false;
    btn.textContent = "Replay a crash";
  });

  /* Keep the two controls from running at once: while the first replay runs, this one waits too. */
  if (window.MutationObserver) {
    new MutationObserver(function () {
      if (running) { return; }
      if (rideBtn.getAttribute("aria-disabled") === "true") { btn.setAttribute("aria-disabled", "true"); }
      else { btn.removeAttribute("aria-disabled"); }
    }).observe(rideBtn, { attributes: true, attributeFilter: ["aria-disabled"] });
  }

  function onLayoutChange() { if (!fig.hidden) { runId++; running = false; lock(false); resetView(); } }
  if (portraitQuery.addEventListener) { portraitQuery.addEventListener("change", onLayoutChange); }

  resetView();
})();
