/* Statehelm landing page: draws the demo-parallel-catch state machine as a transit map and
   replays a recorded execution over it. The events come from recording.js, which holds the
   engine's own GetExecutionHistory output for one real run. */
(function () {
  "use strict";

  var SVG_NS = "http://www.w3.org/2000/svg";
  var mapEl = document.getElementById("map");
  var rideBtn = document.getElementById("ride");
  var announceEl = document.getElementById("announce");
  var chipEl = document.getElementById("chip");
  var chipTextEl = document.getElementById("chip-text");
  var logEl = document.getElementById("log");
  var recording = window.RECORDING;
  if (!mapEl || !recording) { return; }

  var narrow = window.matchMedia("(max-width: 1000px)");
  var reducedMotion = window.matchMedia("(prefers-reduced-motion: reduce)");

  /* Geometry is authored once, in landscape coordinates. Every bend is a 45 or 90 degree turn,
     as on a transit diagram. The portrait layout is the same map rotated a quarter turn. */
  var LAND = { width: 820, height: 440 };
  var POINTS = {
    start: [50, 220], fan: [190, 220], fast: [400, 140], boom: [400, 300], join: [560, 220],
    recovered: [640, 350], done: [700, 220],
    fanUp: [270, 140], fanDown: [270, 300], joinUp: [480, 140], joinDown: [480, 300],
    c1: [600, 260], c2: [600, 350], r1: [700, 350]
  };
  var SEGMENTS = {
    "start>fan": { via: ["start", "fan"], tone: "blue" },
    "fan>fast": { via: ["fan", "fanUp", "fast"], tone: "violet" },
    "fast>join": { via: ["fast", "joinUp", "join"], tone: "violet" },
    "fan>boom": { via: ["fan", "fanDown", "boom"], tone: "amber" },
    "boom>join": { via: ["boom", "joinDown", "join"], tone: "amber" },
    "join>done": { via: ["join", "done"], tone: "blue" },
    "join>recovered": { via: ["join", "c1", "c2", "recovered"], tone: "catch" },
    "recovered>done": { via: ["recovered", "r1", "done"], tone: "catch" }
  };
  var STATIONS = [
    { id: "start", name: "Start", kind: "Execution" },
    { id: "fan", name: "Fan", kind: "Parallel", hub: true },
    { id: "fast", name: "Fast", kind: "Task" },
    { id: "boom", name: "Boom", kind: "Task" },
    { id: "join", name: "Fan exits", kind: "Catch rule", hub: true },
    { id: "recovered", name: "Recovered", kind: "Pass" },
    { id: "done", name: "Done", kind: "Succeed" }
  ];
  var LABELS = {
    land: {
      start: { x: 50, y: 266, a: "middle" }, fan: { x: 168, y: 178, a: "end" },
      fast: { x: 400, y: 104, a: "middle" }, boom: { x: 400, y: 342, a: "middle" },
      join: { x: 586, y: 184, a: "start" }, recovered: { x: 640, y: 392, a: "middle" },
      done: { x: 728, y: 216, a: "start" }
    },
    port: {
      start: { x: 246, y: 46, a: "start" }, fan: { x: 248, y: 186, a: "start" },
      fast: { x: 326, y: 396, a: "start" }, boom: { x: 114, y: 396, a: "end" },
      join: { x: 250, y: 548, a: "start" }, recovered: { x: 116, y: 636, a: "start" },
      done: { x: 246, y: 696, a: "start" }
    }
  };

  var MOVE_MS = 720;
  var DWELL_MS = 300;
  var STEP_MS_REDUCED = 800;

  var portrait = false;
  var segPaths = {};
  var stationEls = {};
  var restMarker = null;
  var runId = 0;
  var running = false;

  function el(name, attrs, parent) {
    var node = document.createElementNS(SVG_NS, name);
    Object.keys(attrs || {}).forEach(function (k) { node.setAttribute(k, attrs[k]); });
    if (parent) { parent.appendChild(node); }
    return node;
  }

  function tf(p) { return portrait ? [LAND.height - p[1], p[0]] : p; }

  function pathData(ids) {
    return ids.map(function (id, i) {
      var p = tf(POINTS[id]);
      return (i === 0 ? "M" : "L") + p[0] + " " + p[1];
    }).join(" ");
  }

  function build() {
    portrait = narrow.matches;
    while (mapEl.firstChild) { mapEl.removeChild(mapEl.firstChild); }
    segPaths = {}; stationEls = {};
    mapEl.setAttribute("viewBox", portrait ? "0 20 " + LAND.height + " " + (LAND.width - 40) : "0 70 " + LAND.width + " " + 360);

    var lines = el("g", {}, mapEl);
    Object.keys(SEGMENTS).forEach(function (key) {
      segPaths[key] = el("path", { d: pathData(SEGMENTS[key].via), "class": "seg seg--" + SEGMENTS[key].tone }, lines);
    });

    var stations = el("g", {}, mapEl);
    var labelSet = portrait ? LABELS.port : LABELS.land;
    STATIONS.forEach(function (s) {
      var p = tf(POINTS[s.id]);
      var g = el("g", { "class": "station" + (s.hub ? " station--hub" : ""), "data-state": "idle", transform: "translate(" + p[0] + " " + p[1] + ")" }, stations);
      el("circle", { r: s.hub ? 20 : 14, "class": "station-ring" }, g);
      el("circle", { r: s.hub ? 9 : 0, "class": "station-core" }, g);
      el("path", { d: "M-6 0.5 L-1.8 5 L6.5 -5", "class": "station-icon icon-check" }, g);
      el("path", { d: "M-5 -5 L5 5 M5 -5 L-5 5", "class": "station-icon icon-cross" }, g);
      stationEls[s.id] = g;
      var l = labelSet[s.id];
      var name = el("text", { x: l.x, y: l.y, "text-anchor": l.a, "class": "station-name" }, mapEl);
      name.textContent = s.name;
      var kind = el("text", { x: l.x, y: l.y + 18, "text-anchor": l.a, "class": "station-kind" }, mapEl);
      kind.textContent = s.kind;
    });

    el("g", { id: "markers" }, mapEl);
  }

  function setStation(id, state) {
    if (stationEls[id]) { stationEls[id].setAttribute("data-state", state); }
  }

  function setChip(state, text) {
    chipEl.setAttribute("data-state", state);
    chipTextEl.textContent = text;
  }

  function ease(t) { return t < 0.5 ? 4 * t * t * t : 1 - Math.pow(-2 * t + 2, 3) / 2; }

  /* A marker is a small disc that rides the segment paths. */
  function Marker(tone) {
    var layer = mapEl.querySelector("#markers");
    this.g = el("g", { "class": tone === "branch" ? "marker marker--branch" : "marker", visibility: "hidden" }, layer);
    el("circle", { r: 15, "class": "marker-pulse" }, this.g);
    el("circle", { r: 9, "class": "marker-body" }, this.g);
  }
  Marker.prototype.at = function (p) {
    this.g.setAttribute("transform", "translate(" + p[0] + " " + p[1] + ")");
    this.g.setAttribute("visibility", "visible");
  };
  Marker.prototype.place = function (stationId) { this.at(tf(POINTS[stationId])); };
  Marker.prototype.remove = function () { if (this.g.parentNode) { this.g.parentNode.removeChild(this.g); } };
  Marker.prototype.move = function (segKey, instant, token) {
    var self = this;
    var path = segPaths[segKey];
    var length = path.getTotalLength();
    if (instant) { var end = path.getPointAtLength(length); self.at([end.x, end.y]); return Promise.resolve(); }
    return new Promise(function (resolve) {
      var start = performance.now();
      function frame(now) {
        if (token !== runId) { resolve(); return; }
        var t = Math.min(1, (now - start) / MOVE_MS);
        var pt = path.getPointAtLength(length * ease(t));
        self.at([pt.x, pt.y]);
        if (t < 1) { requestAnimationFrame(frame); } else { resolve(); }
      }
      requestAnimationFrame(frame);
    });
  };

  function wait(ms, token) {
    return new Promise(function (resolve) { setTimeout(function () { resolve(); }, ms); }).then(function () { return token === runId; });
  }

  function buildLog() {
    logEl.textContent = "";
    recording.events.forEach(function (e) {
      var li = document.createElement("li");
      li.setAttribute("data-id", e.id);
      if (/Failed$/.test(e.type)) { li.setAttribute("data-failed", ""); }
      var a = document.createElement("span"); a.textContent = "#" + e.id;
      var b = document.createElement("span"); b.textContent = "+" + e.t.toFixed(2) + "s";
      var c = document.createElement("span"); c.textContent = e.type + (e.name ? " " + e.name : "");
      li.appendChild(a); li.appendChild(b); li.appendChild(c);
      logEl.appendChild(li);
    });
  }

  var SAYS = {
    "ExecutionStarted:": "Execution started.",
    "ParallelStateEntered:Fan": "Fan starts two branches at once.",
    "TaskStateEntered:Fast": "Fast is running.",
    "TaskStateExited:Fast": "Fast succeeded.",
    "TaskStateEntered:Boom": "Boom is running.",
    "TaskFailed:Boom": "Boom failed with States.TaskFailed.",
    "ParallelFailed:Fan": "A branch failed, so Fan fails.",
    "ParallelStateExited:Fan": "The Catch rule on Fan takes over.",
    "PassStateEntered:Recovered": "The Catch line leads to Recovered.",
    "PassStateExited:Recovered": "Recovered handled the error.",
    "SucceedStateEntered:Done": "Heading to Done.",
    "SucceedStateExited:Done": "Done.",
    "ExecutionSucceeded:": "Execution succeeded, after a failure was caught."
  };

  function resetView() {
    build();
    buildLog();
    restMarker = new Marker("main");
    restMarker.place("start");
    setStation("start", "idle");
    setChip("ready", "Ready");
    announceEl.textContent = "Press Replay a run to play back a recorded execution.";
    rideBtn.textContent = "Replay a run";
    rideBtn.removeAttribute("aria-disabled");
    running = false;
  }

  /* Applies one recorded event to the map. Returns after any movement it triggers. */
  function apply(state, e, instant, token) {
    var key = e.type + ":" + (e.name || "");
    switch (key) {
      case "ExecutionStarted:":
        state.a = restMarker; setStation("start", "active"); return Promise.resolve();
      case "ParallelStateEntered:Fan":
        return state.a.move("start>fan", instant, token).then(function () { setStation("start", "done"); setStation("fan", "active"); });
      case "TaskStateEntered:Fast":
        return state.a.move("fan>fast", instant, token).then(function () { setStation("fast", "active"); });
      case "TaskStateExited:Fast":
        setStation("fast", "done"); return Promise.resolve();
      case "TaskStateEntered:Boom":
        state.b = new Marker("branch"); state.b.place("fan");
        return state.b.move("fan>boom", instant, token).then(function () { setStation("boom", "active"); });
      case "TaskFailed:Boom":
        setStation("boom", "failed"); if (state.b) { state.b.remove(); } return Promise.resolve();
      case "ParallelFailed:Fan":
        setStation("fan", "failed"); return Promise.resolve();
      case "ParallelStateExited:Fan":
        return state.a.move("fast>join", instant, token).then(function () { setStation("join", "done"); });
      case "PassStateEntered:Recovered":
        return state.a.move("join>recovered", instant, token).then(function () { setStation("recovered", "active"); });
      case "PassStateExited:Recovered":
        setStation("recovered", "done"); return Promise.resolve();
      case "SucceedStateEntered:Done":
        return state.a.move("recovered>done", instant, token).then(function () { setStation("done", "active"); });
      case "SucceedStateExited:Done":
        setStation("done", "done"); return Promise.resolve();
      case "ExecutionSucceeded:":
        if (state.a) { state.a.remove(); } setChip("done", "Succeeded"); return Promise.resolve();
      default:
        return Promise.resolve();
    }
  }

  function ride() {
    if (running) { return; }
    resetView();
    running = true;
    var token = ++runId;
    var instant = reducedMotion.matches;
    var state = { a: null, b: null };
    /* Measure the map itself before the event list opens, so opening the list never causes a scroll. */
    var box = mapEl.getBoundingClientRect();
    if (box.top < 0 || box.bottom > window.innerHeight) {
      mapEl.scrollIntoView({ block: "center", behavior: instant ? "auto" : "smooth" });
    }
    var eventsEl = document.querySelector(".events");
    if (eventsEl) { eventsEl.open = true; }
    rideBtn.setAttribute("aria-disabled", "true");
    rideBtn.textContent = "Replaying";
    setChip("running", "Running");

    var chain = Promise.resolve(true);
    recording.events.forEach(function (e, idx) {
      chain = chain.then(function (alive) {
        if (!alive || token !== runId) { return false; }
        announceEl.textContent = SAYS[e.type + ":" + (e.name || "")] || "";
        var li = logEl.querySelector('li[data-id="' + e.id + '"]');
        if (li) { li.setAttribute("data-played", ""); }
        var last = idx === recording.events.length - 1;
        return apply(state, e, instant, token).then(function () { return last ? true : wait(instant ? STEP_MS_REDUCED : DWELL_MS, token); });
      });
    });
    chain.then(function (alive) {
      if (!alive || token !== runId) { return; }
      running = false;
      rideBtn.removeAttribute("aria-disabled");
      rideBtn.textContent = "Replay again";
    });
  }

  rideBtn.addEventListener("click", function () {
    if (rideBtn.getAttribute("aria-disabled") === "true") { return; }
    ride();
  });

  function onLayoutChange() { runId++; resetView(); }
  if (narrow.addEventListener) { narrow.addEventListener("change", onLayoutChange); }

  resetView();
})();
