// RaftKV trace replay. Plain JavaScript, no framework, no build step.
//
// A trace is a JSON-lines file written by the simulator (raftkv.sim.Trace): one event per line,
// each with a simulated time "t" in milliseconds and a type "e". This page replays the events up
// to the time chosen on the slider and draws the result: servers with their role and term, their
// logs, the messages in flight, partitions and crashes.
"use strict";

const SVG_NS = "http://www.w3.org/2000/svg";
const CENTER = { x: 280, y: 195 };
const RADIUS = 150;
const CHECKPOINT_EVERY = 2000; // events between saved states, so seeking stays fast
const MAX_LOG_BOXES = 48;

const ROLE_COLOURS = { LEADER: "var(--leader)", CANDIDATE: "var(--candidate)", FOLLOWER: "var(--follower)" };
const MESSAGE_COLOURS = {
  RequestVote: "#8a4bd6",
  RequestVoteReply: "#c3a2ef",
  AppendEntries: "#2f6fd6",
  AppendEntriesReply: "#9dbcf0",
  InstallSnapshot: "#1f8a4c",
  InstallSnapshotReply: "#8fd1ac",
  ClientRequest: "#333338",
  ClientReply: "#9a9aa2",
};

// ---- The loaded trace -------------------------------------------------------------------------

let trace = null; // { events, servers, clients, sends, maxFlight, endTime, checkpoints, markers, verdict }
let currentTime = 0;
let playing = false;
let lastFrame = null;

function parseTrace(text) {
  const events = [];
  for (const line of text.split("\n")) {
    if (line.trim() !== "") {
      events.push(JSON.parse(line));
    }
  }
  const servers = new Set();
  const clients = new Set();
  for (const ev of events) {
    if (ev.e === "state") servers.add(ev.node); // only servers report Raft state; clients tick too
    if (ev.e === "invoke" || ev.e === "return") clients.add(ev.node);
  }
  const sends = events.filter((ev) => ev.e === "send");
  let maxFlight = 0;
  for (const s of sends) maxFlight = Math.max(maxFlight, s.arrive - s.t);
  const verdict = events.filter((ev) => ev.e === "check").pop() || null;
  const result = {
    events,
    servers: [...servers].sort((a, b) => a - b),
    clients: [...clients].sort((a, b) => a - b),
    sends,
    maxFlight,
    endTime: events.length ? events[events.length - 1].t : 0,
    checkpoints: [],
    markers: [],
    verdict,
  };
  buildCheckpointsAndMarkers(result);
  return result;
}

// ---- Replaying events into a state ------------------------------------------------------------

function emptyState(t) {
  const nodes = {};
  for (const id of t.servers) {
    nodes[id] = { role: "FOLLOWER", term: 0, votedFor: null, leader: null, lastIndex: 0, commitIndex: 0,
      lastApplied: 0, snapshotIndex: 0, log: [], up: true };
  }
  return { index: 0, nodes, partition: null, clients: {}, recent: [] };
}

function copyState(s) {
  return JSON.parse(JSON.stringify(s));
}

/** Applies one event to the state (in place). */
function apply(state, ev) {
  switch (ev.e) {
    case "state": {
      const n = state.nodes[ev.node];
      Object.assign(n, ev.state);
      n.up = true;
      break;
    }
    case "crash":
      state.nodes[ev.node].up = false;
      break;
    case "restart":
      state.nodes[ev.node].up = true;
      break;
    case "note": {
      const partition = parsePartition(ev.text);
      if (partition !== undefined) state.partition = partition;
      if (ev.text === "heal") state.partition = null;
      break;
    }
    case "invoke":
      state.clients[ev.node] = { op: ev.op, key: ev.key, value: ev.value, since: ev.t, done: false };
      break;
    case "return":
      state.clients[ev.node] = { op: ev.op, key: ev.key, value: ev.value, since: ev.t, done: true };
      break;
  }
}

/** "partition [0, 1] | [2]" -> [[0, 1], [2]]; a side may be empty (then nothing is cut). */
function parsePartition(text) {
  const m = /^partition \[(.*)\] \| \[(.*)\]$/.exec(text || "");
  if (!m) return undefined;
  const side = (s) => (s.trim() === "" ? [] : s.split(",").map((x) => Number(x.trim())));
  const a = side(m[1]);
  const b = side(m[2]);
  return a.length === 0 || b.length === 0 ? null : [a, b];
}

function buildCheckpointsAndMarkers(t) {
  const state = emptyState(t);
  t.checkpoints.push(copyState(state));
  t.events.forEach((ev, i) => {
    const wasLeader = ev.e === "state" ? state.nodes[ev.node].role === "LEADER" : false;
    apply(state, ev);
    state.index = i + 1;
    if ((i + 1) % CHECKPOINT_EVERY === 0) t.checkpoints.push(copyState(state));
    if (ev.e === "crash") t.markers.push({ t: ev.t, colour: "var(--cut)", label: `S${ev.node} crashed` });
    if (ev.e === "restart") t.markers.push({ t: ev.t, colour: "var(--ok)", label: `S${ev.node} restarted` });
    if (ev.e === "note" && parsePartition(ev.text)) t.markers.push({ t: ev.t, colour: "#e08a00", label: ev.text });
    if (ev.e === "note" && ev.text === "heal") t.markers.push({ t: ev.t, colour: "#2a9d8f", label: "partition healed" });
    if (ev.e === "state" && ev.state.role === "LEADER" && !wasLeader) {
      t.markers.push({ t: ev.t, colour: "var(--leader)", label: `S${ev.node} leader of term ${ev.state.term}` });
    }
    if (ev.e === "check" && ev.verdict !== "OK") t.markers.push({ t: ev.t, colour: "var(--cut)", label: "checker failure" });
  });
}

/** Index of the first event with time > time (binary search). */
function firstEventAfter(events, time) {
  let lo = 0;
  let hi = events.length;
  while (lo < hi) {
    const mid = (lo + hi) >> 1;
    if (events[mid].t <= time) lo = mid + 1;
    else hi = mid;
  }
  return lo;
}

/** The state after every event with t <= time. */
function stateAt(time) {
  const end = firstEventAfter(trace.events, time);
  const checkpoint = trace.checkpoints[Math.min(Math.floor(end / CHECKPOINT_EVERY), trace.checkpoints.length - 1)];
  const state = copyState(checkpoint);
  for (let i = checkpoint.index; i < end; i++) apply(state, trace.events[i]);
  state.index = end;
  return state;
}

/** Messages sent at or before time and arriving after it. */
function messagesInFlight(time) {
  const sends = trace.sends;
  const from = firstEventAfter(sends, time - trace.maxFlight - 1);
  const to = firstEventAfter(sends, time);
  const flying = [];
  for (let i = from; i < to; i++) {
    if (sends[i].arrive > time) flying.push(sends[i]);
  }
  return flying;
}

// ---- Drawing ----------------------------------------------------------------------------------

function position(id) {
  const servers = trace.servers;
  const at = servers.indexOf(id);
  if (at >= 0) {
    const angle = -Math.PI / 2 + (2 * Math.PI * at) / servers.length;
    return { x: CENTER.x + RADIUS * Math.cos(angle), y: CENTER.y + RADIUS * Math.sin(angle) };
  }
  const clients = trace.clients;
  const c = Math.max(0, clients.indexOf(id));
  const spacing = 520 / Math.max(1, clients.length);
  return { x: 20 + spacing * (c + 0.5), y: 440 };
}

function el(name, attrs, parent) {
  const node = document.createElementNS(SVG_NS, name);
  for (const [k, v] of Object.entries(attrs)) node.setAttribute(k, v);
  if (parent) parent.appendChild(node);
  return node;
}

function termColour(term) {
  return `hsl(${(term * 67) % 360} 62% 52%)`;
}

function sameSide(partition, a, b) {
  if (!partition) return true;
  const sideOf = (id) => (partition[0].includes(id) ? 0 : partition[1].includes(id) ? 1 : -1);
  return sideOf(a) === sideOf(b);
}

function drawCluster(state, flying, time) {
  const svg = document.getElementById("cluster");
  svg.replaceChildren();
  const servers = trace.servers;

  // Links between servers: grey when the network connects them, red and dashed when cut.
  for (let i = 0; i < servers.length; i++) {
    for (let j = i + 1; j < servers.length; j++) {
      const a = position(servers[i]);
      const b = position(servers[j]);
      const cut = !sameSide(state.partition, servers[i], servers[j]);
      el("line", { x1: a.x, y1: a.y, x2: b.x, y2: b.y, stroke: cut ? "var(--cut)" : "var(--line)",
        "stroke-width": cut ? 2 : 1, "stroke-dasharray": cut ? "6 5" : "" }, svg);
    }
  }

  // Messages in flight, moving from sender to receiver. Requests and replies between the same
  // pair travel on slightly offset tracks so they do not hide each other.
  for (const m of flying) {
    const a = position(m.from);
    const b = position(m.to);
    const f = Math.min(1, Math.max(0, (time - m.t) / Math.max(1, m.arrive - m.t)));
    const dx = b.x - a.x;
    const dy = b.y - a.y;
    const length = Math.hypot(dx, dy) || 1;
    const offset = m.from < m.to ? 5 : -5;
    const x = a.x + dx * f + (-dy / length) * offset;
    const y = a.y + dy * f + (dx / length) * offset;
    const type = m.msg && m.msg.type;
    const colour = MESSAGE_COLOURS[type] || "#555";
    const heartbeat = type === "AppendEntries" && (!m.msg.entries || m.msg.entries.length === 0);
    const dot = el("circle", { cx: x, cy: y, r: heartbeat ? 4 : 5.5,
      fill: heartbeat ? "white" : colour, stroke: colour, "stroke-width": 2 }, svg);
    el("title", {}, dot).textContent = describeMessage(m);
  }

  // Servers.
  for (const id of servers) {
    const n = state.nodes[id];
    const p = position(id);
    const colour = n.up ? ROLE_COLOURS[n.role] || "var(--follower)" : "var(--down)";
    const g = el("g", {}, svg);
    el("circle", { cx: p.x, cy: p.y, r: 34, fill: "white", stroke: colour, "stroke-width": n.role === "LEADER" && n.up ? 6 : 3 }, g);
    el("text", { x: p.x, y: p.y - 6, "text-anchor": "middle", "font-size": 16, "font-weight": 700, fill: "var(--text)" }, g).textContent = `S${id}`;
    el("text", { x: p.x, y: p.y + 11, "text-anchor": "middle", "font-size": 11, fill: colour }, g).textContent =
      n.up ? n.role.toLowerCase() : "crashed";
    el("text", { x: p.x, y: p.y + 50, "text-anchor": "middle", "font-size": 11, fill: "var(--muted)" }, g).textContent =
      `term ${n.term} · commit ${n.commitIndex}`;
    if (!n.up) {
      el("line", { x1: p.x - 22, y1: p.y - 22, x2: p.x + 22, y2: p.y + 22, stroke: "var(--cut)", "stroke-width": 3 }, g);
      el("line", { x1: p.x + 22, y1: p.y - 22, x2: p.x - 22, y2: p.y + 22, stroke: "var(--cut)", "stroke-width": 3 }, g);
    }
  }

  // Clients along the bottom.
  for (const id of trace.clients) {
    const p = position(id);
    el("rect", { x: p.x - 18, y: p.y - 11, width: 36, height: 22, rx: 4, fill: "white", stroke: "#333338" }, svg);
    el("text", { x: p.x, y: p.y + 4, "text-anchor": "middle", "font-size": 11 }, svg).textContent = `c${id}`;
  }

  if (state.partition) {
    el("text", { x: 10, y: 18, "font-size": 12, fill: "var(--cut)" }, svg).textContent =
      `partition: {${state.partition[0].join(", ")}} | {${state.partition[1].join(", ")}}`;
  }
}

function drawLogs(state) {
  const container = document.getElementById("logs");
  container.replaceChildren();
  for (const id of trace.servers) {
    const n = state.nodes[id];
    const row = document.createElement("div");
    row.className = "log-row" + (n.up ? "" : " down");
    const who = document.createElement("span");
    who.className = "who";
    who.textContent = `S${id}`;
    const boxes = document.createElement("span");
    boxes.className = "boxes";
    const terms = expandLog(n);
    const first = Math.max(0, terms.length - MAX_LOG_BOXES);
    if (n.snapshotIndex > 0 || first > 0) {
      const snap = document.createElement("span");
      snap.className = "box snapshot";
      snap.textContent = first > 0 ? `… ${n.snapshotIndex + first}` : `≤ ${n.snapshotIndex}`;
      snap.title = n.snapshotIndex > 0 ? `entries up to ${n.snapshotIndex} are in a snapshot` : "older entries";
      boxes.appendChild(snap);
    }
    for (let i = first; i < terms.length; i++) {
      const index = n.snapshotIndex + i + 1;
      const box = document.createElement("span");
      const committed = index <= n.commitIndex;
      box.className = "box" + (committed ? "" : " uncommitted");
      box.style.setProperty("--c", termColour(terms[i]));
      box.style.background = termColour(terms[i]);
      box.title = `index ${index}, term ${terms[i]}${committed ? ", committed" : ""}`;
      boxes.appendChild(box);
    }
    const meta = document.createElement("span");
    meta.className = "meta";
    meta.textContent = `last ${n.lastIndex} · commit ${n.commitIndex}`;
    row.append(who, boxes, meta);
    container.appendChild(row);
  }
}

/** The terms of the entries after the snapshot, from the run-length "log" field. */
function expandLog(n) {
  const terms = [];
  for (const [term, count] of n.log || []) {
    for (let i = 0; i < count; i++) terms.push(term);
  }
  return terms;
}

function drawClients(state) {
  const container = document.getElementById("clients");
  container.replaceChildren();
  for (const id of trace.clients) {
    const c = state.clients[id];
    const line = document.createElement("div");
    if (!c) {
      line.textContent = `c${id}: idle`;
    } else {
      const what = `${c.op} ${c.key}${c.value != null && c.op !== "GET" ? " " + JSON.stringify(c.value) : ""}`;
      line.textContent = c.done
        ? `c${id}: ${c.op} ${c.key} returned${c.op === "GET" ? " " + JSON.stringify(c.value) : ""} (t=${c.since})`
        : `c${id}: ${what} waiting since t=${c.since}`;
    }
    container.appendChild(line);
  }
}

function describeMessage(m) {
  const msg = m.msg || {};
  const who = `S${m.from}→S${m.to}`;
  switch (msg.type) {
    case "RequestVote":
      return `${who} RequestVote term ${msg.term}, last log ${msg.lastLogIndex}/${msg.lastLogTerm}`;
    case "RequestVoteReply":
      return `${who} vote ${msg.voteGranted ? "granted" : "refused"} (term ${msg.term})`;
    case "AppendEntries": {
      const count = msg.entries ? msg.entries.length : 0;
      return `${who} AppendEntries term ${msg.term}, ${count === 0 ? "heartbeat" : count + " entries"}, commit ${msg.leaderCommit}`;
    }
    case "AppendEntriesReply":
      return `${who} AppendEntries ${msg.success ? "ok" : "rejected"} (term ${msg.term})`;
    case "InstallSnapshot":
      return `${who} InstallSnapshot up to ${msg.lastIncludedIndex}`;
    default:
      return `${who} ${msg.type || "message"}`;
  }
}

function describeEvent(ev) {
  switch (ev.e) {
    case "send": return `t=${ev.t} send ${describeMessage(ev)}`;
    case "deliver": return `t=${ev.t} deliver ${describeMessage(ev)}`;
    case "drop": return `t=${ev.t} drop (${ev.reason}) ${describeMessage(ev)}`;
    case "state": return `t=${ev.t} S${ev.node} ${ev.state.role.toLowerCase()} term ${ev.state.term}, last ${ev.state.lastIndex}, commit ${ev.state.commitIndex}`;
    case "crash": return `t=${ev.t} S${ev.node} CRASHED`;
    case "restart": return `t=${ev.t} S${ev.node} restarted`;
    case "note": return `t=${ev.t} ${ev.text}`;
    case "invoke": return `t=${ev.t} c${ev.node} invokes ${ev.op} ${ev.key}${ev.value != null ? " " + JSON.stringify(ev.value) : ""}`;
    case "return": return `t=${ev.t} c${ev.node} ${ev.op} ${ev.key} returns${ev.op === "GET" ? " " + JSON.stringify(ev.value) : ""}`;
    case "check": return `t=${ev.t} checker: ${ev.verdict}`;
    default: return `t=${ev.t} ${ev.e}`;
  }
}

function drawEvents(state) {
  const list = document.getElementById("events");
  list.replaceChildren();
  const shown = [];
  for (let i = state.index - 1; i >= 0 && shown.length < 14; i--) {
    const ev = trace.events[i];
    if (ev.e !== "tick" && ev.e !== "action") shown.push(ev);
  }
  shown.reverse().forEach((ev, i) => {
    const li = document.createElement("li");
    li.textContent = describeEvent(ev);
    if (i === shown.length - 1) li.className = "current";
    list.appendChild(li);
  });
}

function drawMarkers() {
  const canvas = document.getElementById("markers");
  const width = canvas.clientWidth;
  canvas.width = width * devicePixelRatio;
  canvas.height = 14 * devicePixelRatio;
  const ctx = canvas.getContext("2d");
  ctx.scale(devicePixelRatio, devicePixelRatio);
  const styles = getComputedStyle(document.documentElement);
  for (const m of trace.markers) {
    const colour = m.colour.startsWith("var(") ? styles.getPropertyValue(m.colour.slice(4, -1)).trim() : m.colour;
    ctx.fillStyle = colour;
    const x = (m.t / Math.max(1, trace.endTime)) * (width - 2);
    ctx.fillRect(x, 0, 2, 14);
  }
  canvas.title = trace.markers.map((m) => `t=${m.t} ${m.label}`).join("\n");
}

function drawLegend() {
  const legend = document.getElementById("legend");
  legend.replaceChildren();
  const items = [["leader", "var(--leader)"], ["candidate", "var(--candidate)"], ["follower", "var(--follower)"],
    ["crashed", "var(--down)"], ...Object.entries(MESSAGE_COLOURS).map(([k, v]) => [k, v])];
  for (const [label, colour] of items) {
    const span = document.createElement("span");
    span.style.setProperty("--swatch", colour);
    span.textContent = label;
    legend.appendChild(span);
  }
}

function render() {
  if (!trace) return;
  const state = stateAt(currentTime);
  drawCluster(state, messagesInFlight(currentTime), currentTime);
  drawLogs(state);
  drawClients(state);
  drawEvents(state);
  document.getElementById("slider").value = Math.round(currentTime);
  document.getElementById("clock").textContent =
    `t = ${Math.round(currentTime)} ms of ${trace.endTime} ms · event ${state.index} of ${trace.events.length}`;
}

// ---- Controls ---------------------------------------------------------------------------------

function setTrace(text, description) {
  trace = parseTrace(text);
  currentTime = 0;
  setPlaying(false);
  const slider = document.getElementById("slider");
  slider.max = trace.endTime;
  document.getElementById("trace-description").textContent = description || "";
  const verdict = document.getElementById("verdict");
  if (trace.verdict) {
    const ok = trace.verdict.verdict === "OK";
    verdict.className = "verdict " + (ok ? "good" : "bad");
    verdict.textContent = ok
      ? `End of run (checker): ${trace.verdict.detail}.`
      : `End of run: the checker found a bug (${trace.verdict.verdict}): ${trace.verdict.detail}`;
  } else {
    verdict.className = "verdict";
    verdict.textContent = "";
  }
  drawMarkers();
  render();
}

function setPlaying(on) {
  playing = on;
  document.getElementById("play").textContent = on ? "Pause" : "Play";
  lastFrame = null;
  if (on) requestAnimationFrame(tick);
}

function tick(now) {
  if (!playing || !trace) return;
  if (lastFrame !== null) {
    const speed = Number(document.getElementById("speed").value);
    currentTime = Math.min(trace.endTime, currentTime + (now - lastFrame) * speed);
    render();
    if (currentTime >= trace.endTime) {
      setPlaying(false);
      return;
    }
  }
  lastFrame = now;
  requestAnimationFrame(tick);
}

function stepEvent(direction) {
  if (!trace) return;
  const events = trace.events.filter((ev) => ev.e !== "tick");
  if (direction > 0) {
    const next = events.find((ev) => ev.t > currentTime);
    currentTime = next ? next.t : trace.endTime;
  } else {
    const previous = events.filter((ev) => ev.t < currentTime).pop();
    currentTime = previous ? previous.t : 0;
  }
  render();
}

async function loadIndex() {
  const select = document.getElementById("trace-select");
  try {
    const response = await fetch("traces/index.json");
    const traces = await response.json();
    for (const t of traces) {
      const option = document.createElement("option");
      option.value = t.file;
      option.textContent = t.title;
      option.dataset.description = t.description;
      select.appendChild(option);
    }
    const wanted = new URLSearchParams(location.search).get("trace");
    if (wanted && traces.some((t) => t.file === wanted)) select.value = wanted;
    await loadSelected();
  } catch (e) {
    document.getElementById("trace-description").textContent =
      "Could not load the bundled traces (open this page through a web server, e.g. `python3 -m http.server` in visualizer/), or open a trace file above.";
  }
}

async function loadSelected() {
  const select = document.getElementById("trace-select");
  const option = select.selectedOptions[0];
  if (!option) return;
  const response = await fetch("traces/" + option.value);
  setTrace(await response.text(), option.dataset.description);
}

document.getElementById("trace-select").addEventListener("change", loadSelected);
document.getElementById("trace-file").addEventListener("change", async (e) => {
  const file = e.target.files[0];
  if (file) setTrace(await file.text(), `Local file: ${file.name}`);
});
document.getElementById("slider").addEventListener("input", (e) => {
  currentTime = Number(e.target.value);
  render();
});
document.getElementById("play").addEventListener("click", () => {
  if (trace && currentTime >= trace.endTime) currentTime = 0;
  setPlaying(!playing);
});
document.getElementById("prev").addEventListener("click", () => stepEvent(-1));
document.getElementById("next").addEventListener("click", () => stepEvent(1));
document.addEventListener("keydown", (e) => {
  if (e.target.tagName === "INPUT" && e.target.type !== "range") return;
  if (e.key === " ") { e.preventDefault(); setPlaying(!playing); }
  if (e.key === "ArrowRight") { e.preventDefault(); stepEvent(1); }
  if (e.key === "ArrowLeft") { e.preventDefault(); stepEvent(-1); }
});
window.addEventListener("resize", () => trace && drawMarkers());
drawLegend();
loadIndex();
