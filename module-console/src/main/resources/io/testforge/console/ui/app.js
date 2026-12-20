// TestForge Console: read-only views over the report files of one project.
// No build step and no dependency: every value from a report reaches the page
// through textContent or an SVG attribute, never as markup.

import * as H from "./history.js";

const SVG = "http://www.w3.org/2000/svg";
const SEVERITIES = ["critical", "high", "medium", "low", "info"];
const STATUS = {
  PASS: ["p-pass", "✓"], READY: ["p-pass", "✓"], PASSED: ["p-pass", "✓"], MEASURED: ["p-pass", "✓"],
  WARN: ["p-warn", "!"], UNKNOWN: ["p-warn", "?"], INCOMPLETE: ["p-warn", "!"],
  FAIL: ["p-fail", "✕"], NOT_READY: ["p-fail", "✕"], THRESHOLDS_FAILED: ["p-fail", "✕"],
  EXECUTION_ERROR: ["p-fail", "✕"], TIMED_OUT: ["p-fail", "✕"], INVALID_RESULT: ["p-fail", "✕"], BLOCKED: ["p-fail", "✕"],
  INFO: ["p-info", "+"],
  critical: ["p-fail", "✕"], high: ["p-fail", "!"], medium: ["p-warn", "!"], low: ["p-info", "·"], info: ["p-none", "·"],
};

// ---------- DOM helpers ----------

function h(tag, attrs, ...children) {
  const el = document.createElement(tag);
  for (const [key, value] of Object.entries(attrs || {})) {
    if (value === null || value === undefined || value === false) continue;
    if (key === "class") el.className = value;
    else if (key === "text") el.textContent = value;
    else if (key.startsWith("on")) el.addEventListener(key.slice(2), value);
    else el.setAttribute(key, value === true ? "" : value);
  }
  append(el, children);
  return el;
}

function s(tag, attrs, ...children) {
  const el = document.createElementNS(SVG, tag);
  for (const [key, value] of Object.entries(attrs || {})) {
    if (value === null || value === undefined) continue;
    if (key === "text") el.textContent = value;
    else el.setAttribute(key, value);
  }
  append(el, children);
  return el;
}

function append(el, children) {
  for (const child of children.flat()) {
    if (child === null || child === undefined || child === false) continue;
    el.append(child instanceof Node ? child : document.createTextNode(String(child)));
  }
}

/** replaceChildren without the "null" text a skipped part would leave. */
function replace(el, ...children) {
  el.replaceChildren();
  append(el, children);
}

function pill(status, label) {
  const [cls, icon] = STATUS[status] || ["p-none", "–"];
  return h("span", { class: "pill " + cls }, h("span", { class: "i", "aria-hidden": "true", text: icon }),
    label || String(status || "NOT MEASURED").replaceAll("_", " "));
}

function card(title, ...children) {
  return h("section", { class: "card" }, title ? h("h2", { text: title }) : null, ...children);
}

function tile(label, value, note, extra) {
  return h("div", { class: "card tile" }, h("div", { class: "label", text: label }),
    h("div", { class: "value" }, value), note ? h("div", { class: "note" }, note) : null, extra || null);
}

function empty(title, text) {
  return h("div", { class: "empty" }, h("strong", { text: title }), text ? h("span", { text }) : null);
}

function table(columns, rows, onRow, selected) {
  const head = h("tr", {}, columns.map(c => h("th", { scope: "col", class: c.num ? "num" : null, text: c.label })));
  const body = rows.map((row, i) => {
    const tr = h("tr", {
      class: onRow ? "click" : null, tabindex: onRow ? "0" : null,
      "aria-selected": onRow ? String(selected === i) : null,
      onclick: onRow ? () => onRow(row, i) : null,
      onkeydown: onRow ? e => { if (e.key === "Enter" || e.key === " ") { e.preventDefault(); onRow(row, i); } } : null,
    }, columns.map(c => h("td", { class: c.num ? "num" : c.nowrap ? "nowrap" : null }, c.cell(row))));
    return tr;
  });
  return h("div", { class: "scroll" }, h("table", { class: "t" }, h("thead", {}, head), h("tbody", {}, body)));
}

function seg(options, value, onChange, label) {
  return h("div", { class: "seg", role: "group", "aria-label": label },
    options.map(o => h("button", {
      type: "button", "aria-pressed": String(o.value === value), onclick: () => onChange(o.value), text: o.label,
    })));
}

const fmt = (n, digits = 0) => n === null || n === undefined || Number.isNaN(n) ? "—"
  : Number(n).toLocaleString("en-US", { maximumFractionDigits: digits, minimumFractionDigits: 0 });
const pct = n => n === null || n === undefined ? "—" : fmt(n * 100, 2) + "%";

// ---------- data ----------

const state = { cache: new Map() };

// A static export (testforge-console export) embeds every answer the views ask for: there is no server to ask,
// and nothing to start or decide.
const EXPORT = (() => {
  const el = document.getElementById("testforge-export");
  if (!el) return null;
  try { return JSON.parse(el.textContent); } catch (e) { return { api: {}, broken: e.message }; }
})();
const READ_ONLY = "this is a read-only export: start jobs and make decisions in the local console";
const exported = path => Object.prototype.hasOwnProperty.call(EXPORT.api, path);

async function api(path) {
  if (EXPORT) {
    return exported(path) ? EXPORT.api[path] : { missing: path.includes("/artifacts/")
      ? "not in this export: the file was larger than the export's budget, or could not be read"
      : "not in this export" };
  }
  if (state.cache.has(path)) return state.cache.get(path);
  const promise = fetch("/api" + path, { headers: { Accept: "application/json" } }).then(async response => {
    const type = response.headers.get("Content-Type") || "";
    if (!response.ok) {
      const body = type.includes("json") ? await response.json().catch(() => ({})) : {};
      return { missing: body.error || response.status + " " + response.statusText };
    }
    return type.includes("json") ? response.json() : response.text();
  }).catch(e => ({ missing: "the console did not answer: " + e.message }));
  state.cache.set(path, promise);
  return promise;
}

const present = value => value && !value.missing;

/** The run directories the quality report judged; else the newest run that is not a gate's own. */
async function judgedRuns() {
  const [quality, runs] = await Promise.all([api("/quality"), api("/runs")]);
  if (!Array.isArray(runs) || runs.length === 0) return [];
  if (present(quality) && quality.runId) {
    const ids = quality.runId.split(",").map(id => id.trim());
    const matched = runs.filter(r => ids.includes(r.runId) || ids.includes(r.dir));
    if (matched.length) return matched;
  }
  const own = runs.find(r => !(r.sources || []).every(source => source === "module-quality"));
  return own ? [own] : [];
}

/**
 * Every served artifact of the judged runs matching the filter, with its run. Given a source, the newest run
 * holding a match instead: only runs whose listing names that source are opened, so a thousand runs without
 * it cost one request, not a thousand.
 */
async function artifacts(filter, newestFrom) {
  const all = newestFrom ? await api("/runs") : await judgedRuns();
  const runs = (Array.isArray(all) ? all : [])
    .filter(run => !newestFrom || (run.sources || []).includes(newestFrom));
  const found = [];
  for (const run of runs) {
    const manifest = await api("/runs/" + encodeURIComponent(run.dir));
    if (!present(manifest)) continue;
    for (const artifact of manifest.artifacts || []) {
      if (artifact.served && filter(artifact)) found.push({ run, artifact });
    }
    if (newestFrom && found.length) break;
  }
  return found;
}

const artifactUrl = (run, artifact) => "/runs/" + encodeURIComponent(run.dir) + "/artifacts/" + artifact.index;

// ---------- shell ----------

const VIEWS = { overview, quality, load, security, coverage: coverageView, release, history: historyView,
  compare: compareView, runs, modules: modulesView, jobs: jobsView, generate: generateView };
const TITLES = { overview: "Overview", quality: "Quality", load: "Load and capacity", security: "Vulnerabilities",
  coverage: "Coverage", release: "Release", history: "History", compare: "Compare two runs", runs: "Runs and artifacts",
  modules: "Modules", jobs: "Jobs", generate: "Generate" };
// a static export writes nothing: Generate is not in it, neither as a view nor as a link
if (EXPORT) {
  delete VIEWS.generate;
  document.querySelectorAll('nav a[data-view="generate"]').forEach(a => a.remove());
}

let drawing = 0;
let lastView = null;

async function route() {
  // a slower earlier view must not replace the one asked for since
  const ticket = ++drawing;
  const [name, ...rest] = location.hash.replace(/^#\/?/, "").split("/");
  const view = VIEWS[name] ? name : "overview";
  document.querySelectorAll("nav a").forEach(a =>
    a.dataset.view === view ? a.setAttribute("aria-current", "page") : a.removeAttribute("aria-current"));
  const crumbs = document.getElementById("crumbs");
  crumbs.replaceChildren("Console / ", h("strong", { text: TITLES[view] }));
  document.title = TITLES[view] + " · TestForge Console";
  const main = document.getElementById("view");
  main.replaceChildren(h("p", { class: "muted", text: "Reading the reports…" }));
  let drawn;
  try {
    drawn = await VIEWS[view](rest.map(decodeURIComponent));
  } catch (e) {
    drawn = empty("This view could not be drawn", e.message);
  }
  if (ticket === drawing) {
    main.replaceChildren(drawn);
    if (view !== lastView) window.scrollTo(0, 0);
    lastView = view;
  }
}

async function project() {
  const summary = await api("/summary");
  const box = document.getElementById("project");
  if (!present(summary)) { box.replaceChildren(summary.missing); return; }
  replace(box, h("strong", { text: "Project" }), summary.root,
    h("div", { class: "muted", text: summary.runs + " runs · " + summary.history + " history entries" }),
    EXPORT ? h("div", { class: "export-note", text: "Read-only export of " + when(EXPORT.exportedAt)
      + (EXPORT.left ? " · " + EXPORT.left + " files left out" : "") }) : null);
}

function openFile(title, text) {
  const drawer = document.getElementById("drawer");
  document.getElementById("drawer-title").textContent = title;
  let body = text;
  if (typeof text === "object") body = JSON.stringify(text, null, 2);
  document.getElementById("drawer-body").textContent = body;
  drawer.hidden = false;
  document.getElementById("drawer-close").focus();
}

async function showArtifact(run, artifact) {
  const content = await api(artifactUrl(run, artifact));
  openFile(artifact.source + " · " + artifact.name, present(content) || typeof content === "string"
    ? content : "Not available: " + content.missing);
}

function evidenceLink(run, artifact, label) {
  return h("a", { href: "#", onclick: e => { e.preventDefault(); showArtifact(run, artifact); }, text: label || artifact.name });
}

// ---------- overview ----------

function meanOf(scores) {
  const values = Object.values(scores || {}).filter(v => typeof v === "number");
  return values.length ? values.reduce((a, b) => a + b, 0) / values.length : null;
}

function sparkline(values) {
  const points = values.filter(v => v !== null);
  if (points.length < 2) return null;
  const w = 160, hgt = 36, min = Math.min(...points), max = Math.max(...points), span = max - min || 1;
  const d = points.map((v, i) => (i ? "L" : "M") + (i * w / (points.length - 1)).toFixed(1) + " "
    + (hgt - 4 - (v - min) / span * (hgt - 8)).toFixed(1)).join(" ");
  return s("svg", { class: "chart", viewBox: `0 0 ${w} ${hgt}`, width: w, height: hgt, role: "img",
    "aria-label": "Mean score over the last " + points.length + " recorded runs" },
  s("path", { class: "spark", d }));
}

function meter(part, whole) {
  const w = 200, share = whole ? part / whole : 0;
  return s("svg", { class: "chart", viewBox: `0 0 ${w} 8`, height: 8, role: "img",
    "aria-label": part + " of " + whole },
  s("rect", { class: "meter-bg", x: 0, y: 0, width: w, height: 8, rx: 4 }),
  s("rect", { class: "meter", x: 0, y: 0, width: Math.max(share * w, share ? 8 : 0), height: 8, rx: 4 }));
}

function scoreBar(score) {
  const w = 200;
  return s("svg", { class: "chart", viewBox: `0 0 ${w} 6`, height: 6, "aria-hidden": "true" },
    s("rect", { class: "meter-bg", x: 0, y: 0, width: w, height: 6, rx: 3 }),
    score === null || score === undefined ? null
      : s("rect", { class: "meter", x: 0, y: 0, width: Math.max(score / 100 * w, 6), height: 6, rx: 3 }));
}

async function overview() {
  const [quality, release, history, summary] = await Promise.all([api("/quality"), api("/release"), api("/history"),
    api("/summary")]);
  if (!present(quality)) {
    return h("div", {}, h("h1", { text: "Overview" }),
      empty("No quality report yet", "Run testforge-quality check in the project, then reload. The console read "
        + (summary.qualityDir || "build/quality") + "."));
  }
  const dims = quality.dimensions || [];
  const measured = dims.filter(d => d.status !== "NOT_MEASURED").length;
  const means = (history.entries || []).slice(-12).map(e => meanOf(e.scores));
  const newIssues = dims.flatMap(d => ((d.delta && d.delta.newIssues) || []).map(issue => ({ dim: d.name, issue })));
  const loadReports = await artifacts(a => a.source === "module-load" && a.name === "report.json");
  let capacity = null;
  if (loadReports.length) {
    const report = await api(artifactUrl(loadReports[0].run, loadReports[0].artifact));
    capacity = present(report) && report.capacity ? report.capacity : null;
  }
  const gate = quality.gate || {};
  return h("div", {},
    h("h1", { text: "Run " + quality.runId }),
    h("p", { class: "sub", text: quality.baselineRunId ? "Compared with the baseline run " + quality.baselineRunId + "."
      : "No baseline yet: every issue counts as new until one is promoted." }),
    h("div", { class: "grid tiles" },
      tile("Gate", pill(gate.verdict || quality.overall), (gate.failures || []).length
        ? gate.failures.length + " failing: " + gate.failures.slice(0, 2).join("; ") : "nothing the gate enforces failed"),
      tile("Mean score", fmt(quality.meanScore), "of the measured dimensions", sparkline(means)),
      tile("Measured", measured + " of " + dims.length, "dimensions; the rest are NOT MEASURED", meter(measured, dims.length)),
      tile("Release", present(release) ? pill(release.verdict) : pill(null, "not checked"),
        present(release) ? (release.blockers || []).length + " blocking, " + (release.risks || []).length + " accepted risks"
          : "run testforge-quality release"),
      capacity ? tile("Capacity · " + capacity.scenario, fmt(capacity.sustainedRate) + "/s",
        capacity.breakingRate ? "sustained; broke at " + fmt(capacity.breakingRate) + "/s" : "sustained; never broke")
        : null),
    h("div", { class: "grid two" },
      card("Dimensions", h("div", { class: "grid cards" }, dims.map(d => dimensionCard(d, gate)))),
      h("div", { class: "stack" },
        card("New issues (" + newIssues.length + ")", newIssues.length
          ? h("ul", { class: "plain" }, newIssues.slice(0, 12).map(i => h("li", {}, h("strong", { text: i.dim + " " }),
            h("span", { class: "mono", text: i.issue }))), newIssues.length > 12 ? h("li", { class: "muted",
            text: "and " + (newIssues.length - 12) + " more on the Quality view" }) : null)
          : h("p", { class: "muted", text: "Nothing new against the baseline." })),
        (quality.notes || []).length ? card("Notes", h("ul", { class: "plain" }, quality.notes.map(n => h("li", { text: n }))))
          : null)));
}

function dimensionCard(d, gate) {
  const role = (gate.dimensions || {})[d.name] || "";
  const card = h("button", { type: "button", class: "card dim" + (d.status === "NOT_MEASURED" ? " dashed" : ""),
    onclick: () => { location.hash = "#/quality/" + encodeURIComponent(d.name); } },
  h("div", { class: "row" }, h("span", { class: "name", text: d.name }), pill(d.status)),
  h("div", { class: "row" }, h("span", { class: "role", text: role }),
    h("strong", { text: d.score === null || d.score === undefined ? "" : String(d.score) })),
  scoreBar(d.score));
  return card;
}

// ---------- quality ----------

async function quality(args) {
  const report = await api("/quality");
  if (!present(report)) return h("div", {}, h("h1", { text: "Quality" }), empty("No quality report", report.missing));
  const dims = report.dimensions || [];
  const gate = report.gate || {};
  let selected = Math.max(0, dims.findIndex(d => d.name === args[0]));
  const root = h("div", {});
  let decided = { accepted: [], fingerprints: {} };
  const refresh = async () => {
    const answer = await live("/decisions");
    decided = answer.ok ? answer.body : { accepted: [], fingerprints: {}, problem: answer.body.error };
    draw();
  };
  const draw = () => {
    replace(root,
      h("div", { class: "row-between" }, h("h1", { text: "Quality" }),
        decided.baselineCommand ? h("button", { type: "button", class: "btn", text: "Promote to baseline…",
          onclick: () => decisionDialog({ kind: "baseline", title: "Promote run " + report.runId + " to the baseline" },
            refresh) }) : null),
      h("p", { class: "sub", text: "Every score is a formula over counted facts; the facts and issues below are the "
        + "ones in quality.json for run " + report.runId + "." }),
      h("div", { class: "grid two" },
        card("Dimensions", table([
          { label: "Dimension", cell: d => h("strong", { text: d.name }) },
          { label: "Role", cell: d => (gate.dimensions || {})[d.name] || "" },
          { label: "Status", cell: d => pill(d.status) },
          { label: "Score", num: true, cell: d => fmt(d.score) },
          { label: "New", num: true, cell: d => fmt(((d.delta || {}).newIssues || []).length) },
          { label: "Issues", num: true, cell: d => fmt((d.issues || []).length) },
        ], dims, (row, i) => { selected = i; history.replaceState(null, "", "#/quality/" + encodeURIComponent(row.name)); draw(); },
        selected)),
        dims[selected] ? dimensionDetail(dims[selected], decided, refresh) : null));
  };
  await refresh();
  return root;
}

function dimensionDetail(d, decided, refresh) {
  const delta = d.delta || {};
  const fresh = new Set(delta.newIssues || []);
  const accepted = new Set(delta.acceptedIssues || []);
  return h("div", { class: "stack" },
    card(d.name, h("div", { class: "toolbar" }, pill(d.status), h("strong", { text: d.score === null ? "" : "score " + d.score })),
      d.formula ? h("div", { class: "formula mono", text: d.formula }) : null,
      (d.facts || []).length ? h("ul", { class: "plain" }, d.facts.map(f => h("li", { text: f }))) : null,
      d.hint ? h("p", { class: "hint", text: d.hint }) : null),
    card("Baseline", h("dl", { class: "kv" },
      h("dt", { text: "Baseline score" }), h("dd", { text: fmt(delta.baselineScore) }),
      h("dt", { text: "New" }), h("dd", { text: fmt((delta.newIssues || []).length) }),
      h("dt", { text: "Accepted" }), h("dd", { text: fmt((delta.acceptedIssues || []).length) }),
      h("dt", { text: "Known" }), h("dd", { text: fmt((delta.knownIssues || []).length) }),
      h("dt", { text: "Resolved" }), h("dd", { text: fmt((delta.resolvedIssues || []).length) }))),
    card("Issues (" + (d.issues || []).length + ")",
      decided.problem ? h("p", { class: "muted", text: "Decisions: " + decided.problem }) : null,
      (d.issues || []).length
        ? h("ul", { class: "plain issues" }, d.issues.map(i => issueRow(d, i, fresh, accepted, decided, refresh)))
        : h("p", { class: "muted", text: "None." })));
}

function issueRow(d, issue, fresh, accepted, decided, refresh) {
  const fingerprint = d.name === "functional" ? (decided.fingerprints || {})[issue] : null;
  // a quarantine covers only the failure it pinned: the same test failing another way is new and decidable
  const live = (decided.accepted || []).filter(e => !e.expired && e.key === d.name + " " + issue
    && (!e.fingerprint || e.fingerprint === fingerprint));
  const canDecide = decided.present && !decided.problem;
  return h("li", { class: "issue" },
    h("div", {},
      fresh.has(issue) ? h("span", { class: "new", text: "new" }) : accepted.has(issue) ? h("span", { class: "muted", text: "accepted " }) : null,
      h("span", { class: "mono", text: issue }),
      live.map(e => h("div", { class: "muted small", text: (e.fingerprint ? "quarantined @" + e.fingerprint : "accepted")
        + " until " + (e.until || "no date") + " — " + (e.reason || "") }))),
    canDecide && !live.length ? h("div", { class: "issue-actions" },
      h("button", { type: "button", class: "btn small-btn", text: "Accept…",
        onclick: () => decisionDialog({ kind: "accept", dimension: d.name, issue, title: "Accept " + d.name + " issue" }, refresh) }),
      fingerprint ? h("button", { type: "button", class: "btn small-btn", text: "Quarantine…",
        onclick: () => decisionDialog({ kind: "quarantine", dimension: d.name, issue, fingerprint,
          title: "Quarantine " + issue }, refresh) }) : null) : null);
}

function isoDate(date) {
  return date.toISOString().slice(0, 10);
}

function diffView(diff) {
  if (!diff) return h("p", { class: "muted", text: "No change." });
  return h("pre", { class: "diff", tabindex: "0", "aria-label": "Proposed change" }, diff.split("\n").map(line =>
    h("span", { class: line.startsWith("+++") || line.startsWith("---") ? "d-file" : line.startsWith("@@") ? "d-hunk"
      : line.startsWith("+") ? "d-add" : line.startsWith("-") ? "d-del" : null, text: line + "\n" })));
}

/** Accept, quarantine or promote: a form, then the diff of the one file it changes, then the write. */
function decisionDialog(decision, done) {
  const days = 30;
  const until = h("input", { type: "text", id: "d-until", value: isoDate(new Date(Date.now() + days * 864e5)),
    pattern: "\\d{4}-\\d{2}-\\d{2}", required: true, autocomplete: "off" });
  const reason = h("input", { type: "text", id: "d-reason", required: true, maxlength: "200", autocomplete: "off",
    placeholder: "ticket and why, e.g. SEC-9 internal endpoint only" });
  const owner = h("input", { type: "text", id: "d-owner", required: true, maxlength: "64", autocomplete: "off",
    placeholder: "team-orders" });
  const status = h("p", { class: "alert", role: "alert", hidden: true });
  const body = h("div", {});
  const dialog = h("dialog", { class: "modal wide", "aria-labelledby": "d-title" },
    h("h2", { id: "d-title", text: decision.title }), body, status);
  const fail = message => { status.textContent = message; status.hidden = false; };
  const close = () => dialog.close();

  const showDiff = preview => {
    status.hidden = true;
    const write = h("button", { type: "button", class: "btn primary", text: "Write to " + preview.file });
    write.addEventListener("click", async () => {
      write.disabled = true;
      const answer = await action("/decisions/" + preview.id + "/apply");
      if (!answer.ok) { fail(answer.body.error || "not written: " + answer.status); write.disabled = false; return; }
      replace(body, h("p", {}, pill("PASS", "written"), " ", h("span", { class: "mono", text: preview.file }), " changed."),
        h("p", { class: "muted", text: "Nothing is committed: review it with git diff and commit it like any other change." }),
        h("div", { class: "modal-actions" }, h("button", { type: "button", class: "btn primary", text: "Done", onclick: close })));
      done();
    });
    replace(body,
      h("p", { class: "muted", text: "This is the whole change. Nothing is written until you confirm, and only if "
        + preview.file + " is still as it is now." }),
      diffView(preview.diff),
      h("div", { class: "modal-actions" },
        h("button", { type: "button", class: "btn", text: "Back", onclick: () => form() }),
        h("button", { type: "button", class: "btn", text: "Cancel", onclick: close }), write));
  };

  const preview = async request => {
    status.hidden = true;
    const answer = await action("/decisions/preview", request);
    if (!answer.ok) { fail(answer.body.error || "refused: " + answer.status); return; }
    showDiff(answer.body);
  };

  const form = () => {
    if (decision.kind === "baseline") {
      const go = h("button", { type: "button", class: "btn primary", text: "Preview the new baseline" });
      go.addEventListener("click", async () => { go.disabled = true; go.textContent = "Running testforge-quality baseline…";
        await preview({ kind: "baseline" }); go.disabled = false; go.textContent = "Preview the new baseline"; });
      replace(body,
        h("p", { text: "Every issue of this run becomes known: the gate then fails only on what is new after it." }),
        h("p", { class: "muted", text: "testforge-quality baseline runs with its output sent to a temporary directory; "
          + "you see how the baseline file would change before anything is written." }),
        h("div", { class: "modal-actions" }, h("button", { type: "button", class: "btn", text: "Cancel", onclick: close }), go));
      return;
    }
    const next = h("button", { type: "button", class: "btn primary", text: "Preview change" });
    next.addEventListener("click", () => {
      if (!reason.value.trim() || !owner.value.trim() || !/^\d{4}-\d{2}-\d{2}$/.test(until.value.trim())) {
        fail("Reason, owner and an until date (YYYY-MM-DD) are all required.");
        return;
      }
      preview({ kind: decision.kind, dimension: decision.dimension, issue: decision.issue, reason: reason.value,
        owner: owner.value, until: until.value.trim() });
    });
    replace(body,
      h("p", {}, h("span", { class: "muted", text: decision.dimension + " · " }), h("span", { class: "mono", text: decision.issue })),
      decision.kind === "quarantine" ? h("p", { class: "muted", text: "Only this failure, fingerprint " + decision.fingerprint
        + ", is let through; the test failing any other way is new again." }) : null,
      h("div", { class: "form" },
        h("label", { for: "d-reason", text: "Reason" }), reason,
        h("label", { for: "d-owner", text: "Owner" }), owner,
        h("label", { for: "d-until", text: "Until (YYYY-MM-DD)" }), until),
      h("div", { class: "modal-actions" }, h("button", { type: "button", class: "btn", text: "Cancel", onclick: close }), next));
    reason.focus();
  };

  dialog.addEventListener("close", () => dialog.remove());
  document.body.append(dialog);
  form();
  dialog.showModal();
}

// ---------- load ----------

async function load() {
  let found = await artifacts(a => a.source === "module-load" && a.name === "report.json");
  let fromJudged = true;
  if (!found.length) {
    found = await artifacts(a => a.source === "module-load" && a.name === "report.json", "module-load");
    fromJudged = false;
  }
  if (!found.length) {
    return h("div", {}, h("h1", { text: "Load and capacity" }),
      empty("No load run", "No run lists a module-load report.json. Run a load test (module-load), then the quality check."));
  }
  const reports = [];
  for (const f of found) reports.push({ ...f, report: await api(artifactUrl(f.run, f.artifact)) });
  const history = await api("/history");
  const root = h("div", {});
  let index = 0;
  const draw = () => {
    const current = reports[index];
    replace(root, 
      h("h1", { text: "Load and capacity" }),
      h("p", { class: "sub", text: (fromJudged ? "The judged run " : "The newest run with a load report, ")
        + current.run.runId + "." }),
      reports.length > 1 ? h("div", { class: "toolbar" }, seg(reports.map((r, i) => ({ value: i,
        label: (r.report.capacity && r.report.capacity.scenario) || r.artifact.path })), index, v => { index = v; draw(); },
      "Load report")) : null,
      present(current.report) ? loadReport(current) : empty("Report not readable", current.report.missing),
      capacityHistory(history));
  };
  draw();
  return root;
}

function loadReport({ run, artifact, report }) {
  const m = report.metrics || {};
  const c = report.capacity;
  return h("div", { class: "stack" },
    h("div", { class: "grid tiles" },
      tile("Outcome", pill(report.outcome), report.detail || "k6 " + (report.k6Version || "")),
      tile("Requests/s", fmt(m.requestsPerSecond, 1), fmt(m.requests) + " requests, " + fmt(m.iterations) + " iterations"),
      tile("p95", fmt(m.p95Millis, 1) + " ms", "over the whole run"),
      tile("Errors", pct(m.errorRate), fmt(m.droppedIterations) + " dropped iterations"),
      tile("Thresholds", fmt((m.thresholds || 0) - (m.failedThresholds || 0)) + " of " + fmt(m.thresholds), "held",
        (m.emptyThresholds || 0) ? h("div", { class: "note", text: m.emptyThresholds + " had no data" }) : null)),
    c ? capacityCard(c) : card("Capacity", h("p", { class: "muted", text: "This run was not a capacity staircase." })),
    card("Evidence", h("p", {}, evidenceLink(run, artifact, "report.json"), " · run ", h("span", { class: "mono", text: run.dir })),
      report.dashboardUrl ? h("p", {}, "Live series: ", h("a", { href: report.dashboardUrl, target: "_blank",
        rel: "noopener noreferrer", text: "Grafana dashboard" })) : null));
}

function capacityCard(c) {
  const steps = c.steps || [];
  return h("div", { class: "stack" },
    h("div", { class: "grid tiles" },
      tile("Sustained", fmt(c.sustainedRate) + "/s", "the highest step every step up to it held"),
      tile("First step that broke", c.breakingRate ? fmt(c.breakingRate) + "/s" : "None", c.breakingRate ? "" : "every step held"),
      tile("Peak successful req/s", fmt(c.peakOkRequestsPerSecond, 1), c.peakRate ? "at the " + fmt(c.peakRate) + "/s step" : ""),
      c.requiredRate ? tile("Required", fmt(c.requiredRate) + "/s", c.requiredMet ? "met" : "not met",
        pill(c.requiredMet ? "PASS" : "FAIL", c.requiredMet ? "met" : "not met")) : null),
    card("Successful requests per second at each step", staircase(steps, c),
      h("div", { class: "legend" }, h("span", {}, h("span", { class: "sw sw-accent" }), "held"),
        h("span", {}, h("span", { class: "sw sw-fail" }), "broke"),
        h("span", {}, h("span", { class: "sw sw-offered" }), "offered rate")),
      h("p", { class: "muted", text: "A step holds when p95 ≤ " + fmt(c.maxP95Millis) + " ms, errors ≤ " + pct(c.maxErrorRate)
        + " and at least " + pct(c.minDelivered) + " of the offered iterations were delivered, for "
        + fmt(c.stepHoldSeconds) + " s." })),
    card("Steps", table([
      { label: "Offered/s", num: true, cell: st => fmt(st.offeredRate) },
      { label: "Delivered", num: true, cell: st => pct(st.deliveredShare) },
      { label: "OK req/s", num: true, cell: st => fmt(st.okRequestsPerSecond, 1) },
      { label: "p95 ms", num: true, cell: st => fmt(st.p95Millis, 1) },
      { label: "Errors", num: true, cell: st => pct(st.errorRate) },
      { label: "Held", cell: st => pill(st.held ? "PASS" : "FAIL", st.held ? "held" : "broke") },
      { label: "Why", cell: st => (st.reasons || []).join("; ") },
    ], steps)));
}

function staircase(steps, c) {
  const w = 760, hgt = 240, left = 48, bottom = 28, top = 12;
  const max = Math.max(1, ...steps.map(st => Math.max(st.offeredRate || 0, st.okRequestsPerSecond || 0)));
  const plotW = w - left - 8, plotH = hgt - top - bottom, band = plotW / Math.max(steps.length, 1);
  const y = v => top + plotH - v / max * plotH;
  const ticks = [0, max / 2, max];
  return s("svg", { class: "chart", viewBox: `0 0 ${w} ${hgt}`, role: "img",
    "aria-label": "Successful requests per second for " + steps.length + " steps; the table below holds the same numbers" },
  ticks.map(t => [s("line", { class: "grid-line", x1: left, x2: w - 8, y1: y(t), y2: y(t) }),
    s("text", { class: "tick", x: left - 6, y: y(t) + 4, "text-anchor": "end", text: fmt(t) })]),
  steps.map((st, i) => {
    const x = left + i * band + band * 0.2, bw = band * 0.6, ok = st.okRequestsPerSecond || 0;
    return s("g", {},
      s("title", { text: fmt(st.offeredRate) + "/s offered: " + fmt(ok, 1) + " ok req/s, p95 " + fmt(st.p95Millis, 1)
        + " ms, " + (st.held ? "held" : "broke") }),
      s("rect", { class: "bar" + (st.held ? "" : " broke"), x, width: bw, y: y(ok), height: Math.max(y(0) - y(ok), 0), rx: 4 }),
      s("line", { class: "axis", x1: x, x2: x + bw, y1: y(st.offeredRate || 0), y2: y(st.offeredRate || 0), "stroke-dasharray": "3 3" }),
      s("text", { class: "tick", x: x + bw / 2, y: hgt - 10, "text-anchor": "middle", text: fmt(st.offeredRate) + "/s" }));
  }),
  s("line", { class: "axis", x1: left, x2: w - 8, y1: y(0), y2: y(0) }));
}

function capacityHistory(history) {
  const rows = [];
  for (const entry of (history.entries || [])) {
    for (const [scenario, cap] of Object.entries(entry.capacity || {})) rows.push({ entry, scenario, cap });
  }
  if (!rows.length) return null;
  return card("Capacity history", h("p", { class: "muted", text: "Runs are compared only under the same plan." }),
    table([
      { label: "Recorded", cell: r => r.entry.recordedAt.replace("T", " ").slice(0, 16) },
      { label: "Run", cell: r => h("span", { class: "mono", text: r.entry.runId || "—" }) },
      { label: "Scenario", cell: r => r.scenario },
      { label: "Sustained/s", num: true, cell: r => fmt(r.cap.sustainedRate) },
      { label: "Broke at/s", num: true, cell: r => fmt(r.cap.breakingRate) },
      { label: "Peak OK/s", num: true, cell: r => fmt(r.cap.peakOkRequestsPerSecond, 1) },
      { label: "Plan", cell: r => h("span", { class: "muted", text: r.cap.plan || "" }) },
    ], rows.reverse()));
}

// ---------- vulnerabilities ----------

async function security() {
  const sources = await artifacts(a => (a.source === "module-security" && a.name === "security-findings.json")
    || (a.source === "module-security-audit" && a.name.endsWith(".json")));
  const findings = [];
  const checked = [];
  for (const { run, artifact } of sources) {
    const doc = await api(artifactUrl(run, artifact));
    if (!present(doc)) continue;
    const add = (list, engine, asset, link) => (list || []).forEach(f => findings.push({ ...f, engine, asset, link }));
    if (artifact.source === "module-security") {
      add(doc.findings, "module-security", null, { run, artifact });
      checked.push({ engine: "module-security", asset: "", status: doc.measured ? (doc.complete ? "MEASURED" : "INCOMPLETE") : "NOT_MEASURED",
        reason: (doc.coverage || []).filter(c => c.status === "not_measured").length + " checks not measured" });
    } else {
      const jobs = (doc.assessment || doc).jobs || [];
      for (const job of jobs) {
        add(job.security && job.security.findings, job.engine, job.asset, { run, artifact });
        checked.push({ engine: job.engine, asset: job.asset, status: job.status, reason: job.reason || "" });
      }
    }
  }
  const root = h("div", {});
  if (!sources.length) {
    return h("div", {}, h("h1", { text: "Vulnerabilities" }),
      empty("No security report in the judged run", "module-security writes security-findings.json; SecurityAuditCli writes its "
        + "assessment. Neither is listed in the run's manifest."));
  }
  const rank = f => { const i = SEVERITIES.indexOf(String(f.severity).toLowerCase()); return i < 0 ? 99 : i; };
  findings.sort((a, b) => rank(a) - rank(b) || String(a.id).localeCompare(String(b.id)));
  let severity = "all", engine = "all", selected = -1;
  const engines = [...new Set(findings.map(f => f.engine))];
  const draw = () => {
    const shown = findings.filter(f => (severity === "all" || String(f.severity).toLowerCase() === severity)
      && (engine === "all" || f.engine === engine));
    const counts = SEVERITIES.map(sv => [sv, findings.filter(f => String(f.severity).toLowerCase() === sv).length]);
    replace(root, 
      h("h1", { text: "Vulnerabilities" }),
      h("p", { class: "sub", text: findings.length + " findings from " + sources.length + " report files. The console shows "
        + "what the value-free reports hold: never a secret value." }),
      h("div", { class: "grid tiles" }, counts.map(([sv, n]) => tile(sv, fmt(n), null, pill(sv)))),
      h("div", { class: "toolbar" },
        seg([{ value: "all", label: "All" }, ...SEVERITIES.map(sv => ({ value: sv, label: sv }))], severity,
          v => { severity = v; selected = -1; draw(); }, "Severity"),
        engines.length > 1 ? seg([{ value: "all", label: "All engines" }, ...engines.map(e => ({ value: e, label: e }))],
          engine, v => { engine = v; selected = -1; draw(); }, "Engine") : null,
        h("span", { class: "count", text: shown.length + " of " + findings.length })),
      h("div", { class: "grid two" },
        card("Findings, most severe first", shown.length ? table([
          { label: "Severity", cell: f => pill(String(f.severity).toLowerCase(), String(f.severity)) },
          { label: "Finding", cell: f => h("div", {}, h("strong", { text: f.check || f.id }), h("div", { class: "mono muted", text: f.target || "" })) },
          { label: "Engine", cell: f => f.engine },
          { label: "Status", cell: f => f.status || "" },
        ], shown, (row, i) => { selected = i; draw(); }, selected) : h("p", { class: "muted", text: "No finding matches." })),
        h("div", { class: "stack" },
          selected >= 0 && shown[selected] ? findingDetail(shown[selected]) : null,
          card("What was checked", table([
            { label: "Engine", cell: c => c.engine },
            { label: "Asset", cell: c => c.asset || "" },
            { label: "Status", cell: c => pill(c.status) },
            { label: "Note", cell: c => c.reason },
          ], checked)))));
  };
  draw();
  return root;
}

function findingDetail(f) {
  return card(f.check || f.id, h("dl", { class: "kv" },
    h("dt", { text: "Severity" }), h("dd", {}, pill(String(f.severity).toLowerCase(), String(f.severity))),
    h("dt", { text: "Target" }), h("dd", { class: "mono", text: f.target || "—" }),
    h("dt", { text: "Engine" }), h("dd", { text: f.engine + (f.asset ? " · " + f.asset : "") }),
    h("dt", { text: "Status" }), h("dd", { text: (f.status || "—") + (f.reason ? " — " + f.reason : "") }),
    h("dt", { text: "OWASP" }), h("dd", { text: f.owasp || "—" }),
    h("dt", { text: "Evidence" }), h("dd", { text: f.evidence || "—" }),
    h("dt", { text: "Key" }), h("dd", { class: "mono", text: f.id || "—" }),
    h("dt", { text: "Report" }), h("dd", {}, evidenceLink(f.link.run, f.link.artifact))));
}

// ---------- coverage ----------

const COVERAGE_DIMENSIONS = ["api-coverage", "authorization", "flow-coverage", "diff-coverage", "mutation"];
const VERDICT = { OK: "PASS", VIOLATION: "FAIL", ERROR: "FAIL", UNDECLARED: "WARN", SKIPPED: "SKIPPED" };

/** The first served artifact of the judged runs with this source and name, read; null when there is none. */
async function judgedReport(source, name) {
  const found = await artifacts(a => a.source === source && a.name === name);
  if (!found.length) return null;
  const doc = await api(artifactUrl(found[0].run, found[0].artifact));
  return present(doc) && typeof doc === "object" ? { ...found[0], doc } : null;
}

const why = d => d ? (d.facts || [])[0] || "No input for this dimension." : "Not in quality.json.";
const evidenceLine = found => h("p", { class: "muted" }, "Evidence: ", evidenceLink(found.run, found.artifact,
  found.artifact.path || found.artifact.name), " in run ", found.run.runId);

function coverageCard(title, d, ...body) {
  return h("section", { class: "card" + (d && d.status !== "NOT_MEASURED" ? "" : " dashed") },
    h("div", { class: "row-between" }, h("h2", { text: title }),
      h("span", { class: "head-status" }, d ? pill(d.status) : null,
        d && d.score !== null && d.score !== undefined ? h("strong", { text: fmt(d.score) }) : null)),
    ...body);
}

async function coverageView() {
  const quality = await api("/quality");
  const dims = present(quality) ? quality.dimensions || [] : [];
  const dim = name => dims.find(d => d.name === name);
  const [operations, matrix, flows, security] = await Promise.all([
    judgedReport("module-api-explorer", "api-coverage.json"),
    judgedReport("module-api-explorer", "access-matrix.json"),
    judgedReport("module-flow", "flow-coverage.json"),
    judgedReport("module-security", "security-findings.json")]);
  return h("div", {},
    h("h1", { text: "Coverage" }),
    h("p", { class: "sub", text: "What the tests reached in the judged run" + (present(quality) ? " " + quality.runId : "")
      + ": operations, roles, flow transitions, changed lines, mutants and security checks. A report that is missing "
      + "leaves its dimension NOT MEASURED, never a pass." }),
    h("div", { class: "grid tiles" }, COVERAGE_DIMENSIONS.map(name => {
      const d = dim(name);
      return tile(name, d && d.score !== null && d.score !== undefined ? fmt(d.score) : "—", why(d), pill(d && d.status));
    })),
    h("div", { class: "grid halves" },
      operationsCard(operations, dim("api-coverage")),
      matrixCard(matrix, dim("authorization")),
      flowsCard(flows, dim("flow-coverage")),
      securityChecksCard(security),
      factsCard("Changed lines", dim("diff-coverage")),
      factsCard("Mutants", dim("mutation"))));
}

function operationsCard(found, d) {
  if (!found) return coverageCard("Operations reached", d, h("p", { class: "muted", text: why(d) }));
  const doc = found.doc;
  const split = op => {
    const parts = String(op).split(" ");
    return parts.length > 2 ? [parts[0], parts.slice(1).join(" ")] : ["", String(op)];
  };
  const rows = [
    ...(doc.uncalled || []).map(op => ({ op, calls: 0 })),
    ...Object.entries(doc.called || {}).map(([op, calls]) => ({ op, calls })),
  ].map(r => { const [document, operation] = split(r.op); return { ...r, document, operation }; });
  const called = Object.keys(doc.called || {}).length;
  const documents = [...new Set(rows.map(r => r.document))];
  return coverageCard("Operations reached", d,
    h("p", { text: fmt(called) + " of " + fmt(doc.documented) + " documented operations called by the suite" }),
    documents.length > 1 ? table([
      { label: "Document", cell: r => r.document || "—" },
      { label: "Called", num: true, cell: r => fmt(r.called) },
      { label: "Documented", num: true, cell: r => fmt(r.total) },
    ], documents.map(document => {
      const mine = rows.filter(r => r.document === document);
      return { document, called: mine.filter(r => r.calls > 0).length, total: mine.length };
    })) : null,
    table([
      ...(documents.length > 1 || documents[0] ? [{ label: "Document", cell: r => r.document }] : []),
      { label: "Operation", cell: r => h("span", { class: "mono", text: r.operation }) },
      { label: "Calls", num: true, cell: r => r.calls ? fmt(r.calls) : pill("WARN", "never") },
    ], rows),
    evidenceLine(found));
}

function matrixCard(found, d) {
  if (!found) return coverageCard("Access matrix", d, h("p", { class: "muted", text: why(d) }));
  const m = found.doc;
  const roles = m.roles || [];
  const rows = m.rows || [];
  return coverageCard("Access matrix", d,
    h("p", { text: rows.length + " operations × " + roles.length + " roles: " + fmt(m.violations) + " violations, "
      + fmt(m.errors) + " errors, " + fmt(m.undeclared) + " undeclared, " + fmt(m.skipped) + " skipped" }),
    table([
      { label: "Operation", cell: r => h("span", { class: "mono", text: r.key }) },
      ...roles.map(role => ({ label: role, nowrap: true, cell: r => {
        const c = (r.cells || []).find(x => x.role === role);
        if (!c) return "—";
        const label = c.verdict === "SKIPPED" ? "skipped" : !c.status ? "no answer"
          : String(c.status) + (c.verdict === "OK" ? "" : " · expected " + (c.expected ?? "undeclared"));
        return h("span", { title: c.verdict + (c.detail ? ": " + c.detail : "") }, pill(VERDICT[c.verdict] || "WARN", label));
      } })),
    ], rows),
    evidenceLine(found));
}

function flowsCard(found, d) {
  if (!found) return coverageCard("Flow transitions", d, h("p", { class: "muted", text: why(d) }));
  const flows = found.doc.flows || [];
  const rows = flows.flatMap(f => (f.transitions || []).map(t => ({ flow: f.flow, t, taken: (f.taken || []).includes(t) })))
    .sort((a, b) => Number(a.taken) - Number(b.taken));
  const taken = rows.filter(r => r.taken).length;
  return coverageCard("Flow transitions", d,
    h("p", { text: taken + " of " + rows.length + " declared transitions taken across " + flows.length + " flows" }),
    table([
      { label: "Flow", cell: r => r.flow },
      { label: "Transition", cell: r => h("span", { class: "mono", text: r.t }) },
      { label: "Taken", cell: r => r.taken ? pill("PASS", "taken") : pill("WARN", "never") },
    ], rows),
    evidenceLine(found));
}

function securityChecksCard(found) {
  if (!found) {
    return h("section", { class: "card dashed" }, h("h2", { text: "Security checks" }),
      h("p", { class: "muted", text: "No security-findings.json in the judged run: module-security did not check anything." }));
  }
  const byCheck = new Map();
  for (const c of found.doc.coverage || []) {
    const e = byCheck.get(c.check) || { check: c.check, measured: 0, not_measured: 0, not_applicable: 0, reasons: new Set() };
    e[c.status] = (e[c.status] || 0) + 1;
    if (c.status === "not_measured" && c.reason) e.reasons.add(c.reason);
    byCheck.set(c.check, e);
  }
  const rows = [...byCheck.values()].sort((a, b) => b.not_measured - a.not_measured || a.check.localeCompare(b.check));
  const unmeasured = rows.filter(r => r.not_measured).length;
  return h("section", { class: "card" },
    h("div", { class: "row-between" }, h("h2", { text: "Security checks" }),
      pill(found.doc.measured ? (found.doc.complete ? "MEASURED" : "INCOMPLETE") : "NOT_MEASURED")),
    h("p", { text: rows.length + " checks; " + (unmeasured ? unmeasured + " not measured somewhere" : "each measured where it applies") }),
    table([
      { label: "Check", cell: r => h("span", { class: "mono", text: r.check }) },
      { label: "Measured", num: true, cell: r => fmt(r.measured) },
      { label: "Not measured", num: true, cell: r => r.not_measured ? pill("WARN", fmt(r.not_measured)) : "0" },
      { label: "Not applicable", num: true, cell: r => fmt(r.not_applicable) },
      { label: "Why not measured", cell: r => [...r.reasons].join("; ") },
    ], rows),
    evidenceLine(found));
}

function factsCard(title, d) {
  if (!d || d.status === "NOT_MEASURED") return coverageCard(title, d, h("p", { class: "muted", text: why(d) }));
  const issues = d.issues || [];
  return coverageCard(title, d,
    h("ul", { class: "plain" }, (d.facts || []).map(f => h("li", { text: f }))),
    issues.length ? h("details", {}, h("summary", { text: issues.length + " issues" }),
      h("ul", { class: "plain" }, issues.slice(0, 100).map(i => h("li", { class: "mono", text: i })))) : null,
    d.hint ? h("p", { class: "muted", text: d.hint }) : null);
}

// ---------- modules ----------

const KIND_MODULE = { quality: "module-quality", "security-audit": "module-security-audit", load: "module-load" };
const RANK = { FAIL: 3, WARN: 2, PASS: 1 };

async function modulesView(args) {
  const [catalog, quality, jobs, produced] = await Promise.all([api("/modules"), api("/quality"), api("/jobs"),
    artifacts(() => true)]);
  if (!present(catalog)) return h("div", {}, h("h1", { text: "Modules" }), empty("The catalog is not available", catalog.missing));
  const dims = present(quality) ? quality.dimensions || [] : [];
  const jobList = present(jobs) ? jobs.jobs || [] : [];
  const modules = (catalog.modules || []).map(m => {
    const judge = (m.dimensions || []).includes("*");
    const own = judge ? [] : (m.dimensions || []).map(n => dims.find(d => d.name === n)
      || { name: n, status: "NOT_MEASURED", facts: ["not in quality.json"] });
    const files = produced.filter(p => p.artifact.source === m.id);
    const mine = jobList.filter(j => KIND_MODULE[j.kind] === m.id
      || new RegExp("(^|[^\\w-])" + m.id.replace(/[-]/g, "\\-") + "([^\\w-]|$)").test((j.command || []).join(" ")));
    let status = null;
    let label = "no evidence";
    if (judge && present(quality)) { status = quality.overall; label = "judged " + quality.runId; }
    else if (own.length) {
      const measured = own.filter(d => d.status && d.status !== "NOT_MEASURED");
      status = measured.length ? measured.map(d => d.status).sort((a, b) => (RANK[b] || 0) - (RANK[a] || 0))[0] : "NOT_MEASURED";
      label = measured.length ? null : "not measured";
    } else if (files.length) { status = "INFO"; label = files.length + " files"; }
    return { ...m, judge, own, files, jobs: mine, status, label };
  });
  let filter = "all";
  let selected = Math.max(0, modules.findIndex(m => m.id === args[0]));
  const root = h("div", {});
  const draw = () => {
    const shown = modules.filter(m => filter === "all" || (filter === "used" ? m.used
      : filter === "unused" ? !m.used : m.status && m.status !== "NOT_MEASURED"));
    const current = modules[selected];
    const scanned = catalog.scanned || {};
    replace(root,
      h("h1", { text: "Modules" }),
      h("p", { class: "sub", text: "Every TestForge module: what it is for, whether this project's build depends on it, its "
        + "forge.* settings and what it measured in the judged run. Settings are shown, never changed here." }),
      h("div", { class: "grid tiles" },
        tile("Used here", fmt(modules.filter(m => m.used).length) + " of " + fmt(modules.length),
          "declared in " + (scanned.buildFiles || []).length + " build files"),
        tile("Measured in the judged run", fmt(modules.filter(m => m.status && m.status !== "NOT_MEASURED").length),
          present(quality) ? "run " + quality.runId : "no quality report yet"),
        tile("Configured", fmt(modules.filter(m => (m.settings || []).length).length),
          (scanned.configFiles || []).length + " configuration files read")),
      h("div", { class: "toolbar" },
        seg([{ value: "all", label: "All" }, { value: "used", label: "Used here" }, { value: "measured", label: "Measured" },
          { value: "unused", label: "Not used" }], filter, v => { filter = v; draw(); }, "Show"),
        h("span", { class: "count", text: shown.length + " of " + modules.length })),
      h("div", { class: "grid two" },
        card("Modules", shown.length ? table([
          { label: "Module", cell: m => h("div", {}, h("strong", { text: m.id }),
            h("div", { class: "muted", text: m.tool || "own code" })) },
          { label: "Group", cell: m => m.group },
          { label: "Used here", nowrap: true, cell: m => m.used ? pill("PASS", "used") : pill(null, "not declared") },
          { label: "Judged run", nowrap: true, cell: m => pill(m.status, m.label) },
          { label: "Settings", num: true, cell: m => fmt((m.settings || []).length) },
        ], shown, row => { selected = modules.indexOf(row);
          history.replaceState(null, "", "#/modules/" + encodeURIComponent(row.id)); draw(); },
        shown.indexOf(current)) : h("p", { class: "muted", text: "No module matches." })),
        current ? moduleDetail(current) : null),
      (catalog.unmatchedSettings || []).length || scanned.truncated ? card("Settings no module reads",
        scanned.truncated ? h("p", { class: "muted", text: "The project has more files than the console reads; some "
          + "build or configuration files were not looked at." }) : null,
        (catalog.unmatchedSettings || []).length ? h("p", { class: "muted", text: "These forge.* keys fall under no "
          + "module's prefix: a typo, or a setting an older version read." }) : null,
        settingsTable(catalog.unmatchedSettings || [])) : null);
  };
  draw();
  return root;
}

function settingsTable(settings) {
  return settings.length ? table([
    { label: "Key", cell: s => h("span", { class: "mono", text: s.key }) },
    { label: "Value", cell: s => h("span", { class: "mono", text: s.value }) },
    { label: "File", cell: s => h("span", { class: "muted", text: s.file }) },
  ], settings) : null;
}

function moduleDetail(m) {
  return h("div", { class: "stack" },
    card(m.id, h("p", { text: m.purpose }),
      h("dl", { class: "kv" },
        h("dt", { text: "Tool" }), h("dd", { text: m.tool || "TestForge's own code" }),
        h("dt", { text: "Group" }), h("dd", { text: m.group }),
        h("dt", { text: "Used here" }), h("dd", {}, m.used
          ? h("span", { class: "mono", text: (m.declaredIn || []).join(", ") })
          : h("span", { class: "muted", text: "No build file in the project depends on it." })),
        h("dt", { text: "Settings" }), h("dd", { class: "mono", text: (m.prefixes || []).join(", ") }),
        h("dt", { text: "README" }), h("dd", {}, h("a", { href: m.readme, target: "_blank", rel: "noopener noreferrer",
          text: m.id + "/README.md" })))),
    card("In the judged run",
      m.judge ? h("p", { text: "Judges every dimension: see the Quality view." }) : null,
      m.own.length ? table([
        { label: "Dimension", nowrap: true, cell: d => h("a", { href: "#/quality/" + encodeURIComponent(d.name), text: d.name }) },
        { label: "Status", nowrap: true, cell: d => pill(d.status) },
        { label: "Score", num: true, cell: d => fmt(d.score) },
        { label: "Why", cell: d => d.status === "NOT_MEASURED" ? why(d) : d.hint || (d.facts || [])[0] || "" },
      ], m.own) : null,
      m.files.length ? h("ul", { class: "plain" }, m.files.map(f => h("li", {}, evidenceLink(f.run, f.artifact,
        f.artifact.path || f.artifact.name)))) : h("p", { class: "muted", text: "The judged run holds no file from this "
        + "module" + (m.used ? "." : ": the project does not use it.") })),
    card("Settings in the project (" + (m.settings || []).length + ")", (m.settings || []).length ? settingsTable(m.settings)
      : h("p", { class: "muted", text: "No " + (m.prefixes || []).join(" / ") + " setting in the project's configuration: "
        + "the module runs on its defaults." })),
    m.jobs.length ? card("Jobs", h("ul", { class: "plain" }, m.jobs.map(j => h("li", {},
      h("a", { href: "#/jobs/" + encodeURIComponent(j.id), text: j.title }), " ", h("span", { class: "muted", text: j.kind }))))) : null);
}

// ---------- release ----------

async function release() {
  const report = await api("/release");
  if (!present(report)) {
    return h("div", {}, h("h1", { text: "Release" }),
      empty("No release check yet", "Run testforge-quality release: it writes release.json next to quality.json."));
  }
  return h("div", {},
    h("h1", {}, "Release ", pill(report.verdict)),
    h("p", { class: "sub", text: "Run " + report.runId + ". READY needs every required dimension measured and nothing "
      + "blocking failing; an accepted issue ships as a risk with its owner and expiry." }),
    h("div", { class: "grid two" },
      h("div", { class: "stack" },
        card("Blocking (" + (report.blockers || []).length + ")", (report.blockers || []).length
          ? h("ul", { class: "plain" }, report.blockers.map(b => h("li", { text: b }))) : h("p", { class: "muted", text: "Nothing blocks." })),
        (report.unmeasured || []).length ? card("Not measured", h("ul", { class: "plain" }, report.unmeasured.map(u => h("li", { text: u }))))
          : null,
        card("Dimensions", table([
          { label: "Dimension", cell: d => h("strong", { text: d.name }) },
          { label: "Role", cell: d => d.role },
          { label: "Status", cell: d => pill(d.status) },
          { label: "Score", num: true, cell: d => fmt(d.score) },
          { label: "Open issues", num: true, cell: d => fmt(d.openIssues) },
        ], report.dimensions || []))),
      card("Accepted risks shipped (" + (report.risks || []).length + ")", (report.risks || []).length ? table([
        { label: "Dimension", cell: r => r.dimension },
        { label: "Issue", cell: r => h("span", { class: "mono", text: r.issue }) },
        { label: "Owner", cell: r => r.owner || "—" },
        { label: "Until", cell: r => r.expired ? pill("FAIL", "expired " + (r.until || "")) : (r.until || "no expiry") },
        { label: "Reason", cell: r => r.reason || "" },
      ], report.risks) : h("p", { class: "muted", text: "No accepted risk." }))));
}

// ---------- runs ----------

async function runs(args) {
  const list = await api("/runs");
  if (!Array.isArray(list) || !list.length) {
    return h("div", {}, h("h1", { text: "Runs and artifacts" }), empty("No runs", "No directory under the runs directory holds a manifest.json."));
  }
  let selected = Math.max(0, list.findIndex(r => r.dir === args[0]));
  const root = h("div", {});
  const draw = async () => {
    const run = list[selected];
    const manifest = await api("/runs/" + encodeURIComponent(run.dir));
    replace(root, 
      h("h1", { text: "Runs and artifacts" }),
      h("p", { class: "sub", text: "What each module registered in a run's manifest.json. Open a file to see the evidence "
        + "behind a number." }),
      h("div", { class: "grid two" },
        card("Runs, newest first", table([
          { label: "Run", cell: r => h("span", { class: "mono", text: r.dir }) },
          { label: "Artifacts", num: true, cell: r => fmt(r.artifacts) },
          { label: "Sources", cell: r => (r.sources || []).join(", ") },
        ], list, (row, i) => { selected = i; history.replaceState(null, "", "#/runs/" + encodeURIComponent(row.dir)); draw(); }, selected)),
        card("Run " + run.runId, present(manifest) ? table([
          { label: "Source", cell: a => a.source },
          { label: "Name", cell: a => a.served ? evidenceLink(run, a, a.path || a.name) : h("span", { text: a.path || a.name }) },
          { label: "Opens", cell: a => a.served ? pill("PASS", "yes") : h("span", { class: "muted", text: a.unavailable || "no" }) },
        ], manifest.artifacts || []) : empty("Manifest not readable", manifest.missing))));
  };
  await draw();
  return root;
}

// ---------- history ----------

const when = recordedAt => String(recordedAt || "").replace("T", " ").slice(0, 16) + " UTC";
const entryLabel = e => when(e.recordedAt) + (e.runId ? " · " + e.runId : "") + (e.revision ? " · " + e.revision : "");
const signed = n => n === null || n === undefined ? "—" : (n > 0 ? "+" : n < 0 ? "−" : "±") + fmt(Math.abs(n), 1);
const ratio = r => r === null || r === undefined ? "—" : "×" + fmt(r, 2);

async function historyEntries() {
  const data = await api("/history");
  return { entries: present(data) ? data.entries || [] : [], skipped: present(data) ? data.skipped || [] : [],
    missing: present(data) ? null : data.missing };
}

function skippedNote(skipped) {
  return skipped.length ? card("Entries not read (" + skipped.length + ")",
    h("p", { class: "muted", text: "Unreadable, or without a recordedAt: " + skipped.join(", ") })) : null;
}

function noHistory(title, missing, skipped, summary) {
  return h("div", {}, h("h1", { text: title }),
    empty(missing ? "History not readable" : "Not enough history",
      missing || "Set forge.quality.history.dir in the project: every testforge-quality check then records one entry. "
        + "The console read " + ((summary && summary.historyDir) || "build/quality/history") + "."),
    skippedNote(skipped));
}

function scoreSeries(series) {
  const w = 220, hgt = 64, pad = 6, n = series.points.length;
  const x = i => pad + (n === 1 ? (w - 2 * pad) / 2 : i * (w - 2 * pad) / (n - 1));
  const y = v => hgt - pad - v / 100 * (hgt - 2 * pad);
  const scored = series.points.map((p, i) => ({ ...p, i })).filter(p => p.score !== null);
  const last = scored.length ? scored[scored.length - 1].score : null;
  let d = "";
  series.points.forEach((p, i) => {
    if (p.score === null) return;
    const prev = series.points[i - 1];
    d += (prev && prev.score !== null ? "L" : "M") + x(i).toFixed(1) + " " + y(p.score).toFixed(1) + " ";
  });
  return h("div", { class: "card tile" },
    h("div", { class: "row-between" }, h("span", { class: "label", text: series.name }),
      h("strong", { text: last === null ? "—" : String(last) })),
    s("svg", { class: "chart", viewBox: `0 0 ${w} ${hgt}`, role: "img",
      "aria-label": series.name + ": " + scored.length + " scored runs, latest " + (last ?? "none") },
    s("line", { class: "grid-line", x1: 0, x2: w, y1: y(100), y2: y(100) }),
    s("line", { class: "grid-line", x1: 0, x2: w, y1: y(50), y2: y(50) }),
    s("line", { class: "axis", x1: 0, x2: w, y1: y(0), y2: y(0) }),
    d ? s("path", { class: "spark", d }) : null,
    scored.map(p => s("circle", { class: "dot", cx: x(p.i), cy: y(p.score), r: 3.5 },
      s("title", { text: when(p.key) + (p.runId ? " · " + p.runId : "") + ": " + p.score })))),
    h("div", { class: "note", text: scored.length + " of " + n + " runs scored" }));
}

async function historyView() {
  const [{ entries, skipped, missing }, summary] = await Promise.all([historyEntries(), api("/summary")]);
  if (!entries.length) return noHistory("History", missing, skipped, summary);
  const latest = entries[entries.length - 1];
  const flakyTests = H.flaky(entries);
  const slowTests = H.slower(entries, "durations");
  const slowOps = H.slower(entries, "latencies");
  const plans = H.capacityByPlan(entries);
  const revisions = new Set(entries.map(e => e.revision).filter(Boolean));
  const newest = [...entries].reverse();
  return h("div", {},
    h("h1", { text: "History" }),
    h("p", { class: "sub", text: entries.length + " runs recorded by testforge-quality, " + when(entries[0].recordedAt)
      + " to " + when(latest.recordedAt) + ". Every number here is counted from those entries; the gate's own verdicts "
      + "are on the Quality view." }),
    h("div", { class: "grid tiles" },
      tile("Runs recorded", fmt(entries.length), skipped.length ? skipped.length + " entries not read" : "all entries read"),
      tile("Revisions", fmt(revisions.size), entries.length - entries.filter(e => e.revision).length
        ? (entries.length - entries.filter(e => e.revision).length) + " runs without a revision" : "every run has one"),
      tile("Latest overall", pill(latest.overall), when(latest.recordedAt)),
      tile("Flaky tests", fmt(flakyTests.length), "in the recorded window")),
    card("Score per dimension", h("p", { class: "muted", text: "One run per point, oldest left; 0 to 100. A gap is a run "
      + "where the dimension was not measured." }),
    h("div", { class: "grid cards" }, H.dimensionSeries(entries).map(scoreSeries))),
    card("Runs, newest first", table([
      { label: "Recorded", cell: e => when(e.recordedAt) },
      { label: "Run", cell: e => h("span", { class: "mono", text: e.runId || "—" }) },
      { label: "Revision", cell: e => h("span", { class: "mono", text: e.revision || "—" }) },
      { label: "Overall", cell: e => pill(e.overall) },
      { label: "Mean of scores", num: true, cell: e => fmt(H.meanScore(e), 1) },
      { label: "Tests", num: true, cell: e => fmt(Object.keys(e.outcomes || {}).length) },
      { label: "Failed", num: true, cell: e => fmt(Object.values(e.outcomes || {}).filter(o => o === "FAILED").length) },
      { label: "", cell: e => {
        const i = entries.indexOf(e);
        return i > 0 ? h("a", { href: "#/compare/" + encodeURIComponent(H.key(entries[i - 1])) + "/"
          + encodeURIComponent(H.key(e)), text: "vs previous" }) : "";
      } },
    ], newest)),
    h("div", { class: "grid two" },
      card("Flaky tests (" + flakyTests.length + ")", h("p", { class: "muted", text: "As module-quality counts them: "
        + "passed on a retry, or both passed and failed on one revision." }),
      flakyTests.length ? table([
        { label: "Test", cell: f => h("span", { class: "mono", text: f.test }) },
        { label: "Why", cell: f => f.reasons.join("; ") },
      ], flakyTests) : h("p", { class: "muted", text: "None in the recorded runs." })),
      card("Slower than their median", h("p", { class: "muted", text: "The newest run against the median of the earlier "
        + "runs that recorded the same test or operation, at least 3 of them. Slowest change first." }),
      slowTests.length || slowOps.length ? table([
        { label: "Test or operation", cell: r => h("span", { class: "mono", text: r.name }) },
        { label: "Newest ms", num: true, cell: r => fmt(r.latest) },
        { label: "Median ms", num: true, cell: r => fmt(r.median, 1) },
        { label: "Runs", num: true, cell: r => fmt(r.runs) },
        { label: "Change", num: true, cell: r => ratio(r.ratio) },
      ], [...slowTests, ...slowOps].sort((a, b) => (b.ratio ?? 0) - (a.ratio ?? 0)).slice(0, 15))
        : h("p", { class: "muted", text: "Not enough earlier runs with the same tests yet." }))),
    plans.length ? card("Capacity per plan", h("p", { class: "muted", text: "Runs are compared only under the same plan." }),
      plans.map(p => h("div", { class: "plan" }, h("h3", {}, p.scenario, h("span", { class: "muted", text: " · " + p.plan })),
        table([
          { label: "Recorded", cell: r => when(r.recordedAt) },
          { label: "Run", cell: r => h("span", { class: "mono", text: r.runId || "—" }) },
          { label: "Sustained/s", num: true, cell: r => fmt(r.sustainedRate) },
          { label: "Broke at/s", num: true, cell: r => fmt(r.breakingRate) },
          { label: "Peak OK/s", num: true, cell: r => fmt(r.peak, 1) },
        ], [...p.runs].reverse())))) : null,
    skippedNote(skipped));
}

// ---------- compare ----------

async function compareView(args) {
  const [{ entries, skipped, missing }, summary] = await Promise.all([historyEntries(), api("/summary")]);
  if (entries.length < 2) return noHistory("Compare two runs", missing, skipped, summary);
  const find = k => entries.findIndex(e => H.key(e) === k);
  let ia = find(args[0]), ib = find(args[1]);
  if (ia < 0) ia = entries.length - 2;
  if (ib < 0) ib = entries.length - 1;
  const a = entries[ia], b = entries[ib];
  const diff = H.compare(a, b);
  const go = (na, nb) => { location.hash = "#/compare/" + encodeURIComponent(H.key(entries[na])) + "/"
    + encodeURIComponent(H.key(entries[nb])); };
  const picker = (label, index, onChange) => h("label", { class: "pick" }, h("span", { class: "muted", text: label }),
    h("select", { onchange: e => onChange(Number(e.target.value)) },
      entries.map((e, i) => { const o = h("option", { value: String(i), text: entryLabel(e) }); o.selected = i === index; return o; })));
  const t = diff.tests;
  const testRows = [
    ...t.broke.map(x => ({ kind: "broke", ...x })), ...t.fixed.map(x => ({ kind: "fixed", ...x })),
    ...t.changed.map(x => ({ kind: "changed", ...x })), ...t.added.map(x => ({ kind: "new", ...x })),
    ...t.removed.map(x => ({ kind: "gone", ...x })),
  ];
  const kindPill = { broke: ["FAIL", "broke"], fixed: ["PASS", "fixed"], changed: ["WARN", "changed"],
    new: ["INFO", "new"], gone: [null, "gone"] };
  const sameRevision = diff.revisions.a && diff.revisions.a === diff.revisions.b;
  return h("div", {},
    h("h1", { text: "Compare two runs" }),
    h("div", { class: "toolbar" }, picker("Run A", ia, v => go(v, ib)), picker("Run B", ib, v => go(ia, v)),
      h("button", { type: "button", class: "btn", onclick: () => go(ib, ia), text: "Swap" })),
    h("p", { class: "sub", text: sameRevision ? "Both runs tested revision " + diff.revisions.a + ": a changed outcome is "
      + "the environment or the test, not the code." : "Revision " + (diff.revisions.a || "unknown") + " against "
      + (diff.revisions.b || "unknown") + ". Every number is read from the two history entries." }),
    h("div", { class: "grid tiles" },
      tile("A overall", pill(a.overall), when(a.recordedAt)),
      tile("B overall", pill(b.overall), when(b.recordedAt)),
      tile("Mean of scores", fmt(H.meanScore(a), 1) + " → " + fmt(H.meanScore(b), 1), "of the dimensions each run scored"),
      tile("Tests", t.broke.length + " broke · " + t.fixed.length + " fixed", t.added.length + " new, " + t.removed.length + " gone")),
    h("div", { class: "grid two" },
      card("Scores", table([
        { label: "Dimension", cell: r => h("strong", { text: r.name }) },
        { label: "A", num: true, cell: r => fmt(r.a) },
        { label: "B", num: true, cell: r => fmt(r.b) },
        { label: "Change", num: true, cell: r => r.delta === null ? (r.a === null ? "now measured" : "not measured now")
          : h("span", { class: r.delta < 0 ? "down" : r.delta > 0 ? "up" : "muted", text: signed(r.delta) }) },
      ], diff.scores)),
      card("Tests whose outcome changed (" + testRows.length + ")", testRows.length ? table([
        { label: "", cell: r => pill(kindPill[r.kind][0], kindPill[r.kind][1]) },
        { label: "Test", cell: r => h("span", { class: "mono", text: r.test }) },
        { label: "A → B", cell: r => (r.a || "—") + " → " + (r.b || "—") },
      ], testRows) : h("p", { class: "muted", text: "Every test that ran in both had the same outcome." }))),
    diff.capacity.length ? card("Capacity", table([
      { label: "Scenario", cell: r => r.scenario },
      { label: "Sustained/s A → B", num: true, cell: r => fmt(r.a && r.a.sustainedRate) + " → " + fmt(r.b && r.b.sustainedRate) },
      { label: "Broke at/s A → B", num: true, cell: r => fmt(r.a && r.a.breakingRate) + " → " + fmt(r.b && r.b.breakingRate) },
      { label: "Peak OK/s A → B", num: true, cell: r => fmt(r.a && r.a.peakOkRequestsPerSecond, 1) + " → "
        + fmt(r.b && r.b.peakOkRequestsPerSecond, 1) },
      { label: "Plan", cell: r => r.samePlan ? "same plan" : pill("WARN", "plans differ: not comparable") },
    ], diff.capacity)) : null,
    h("div", { class: "grid two" },
      timingCard("Test durations, both runs", diff.durations),
      timingCard("Operation p95, both runs", diff.latencies)));
}

function timingCard(title, all) {
  const rows = all.filter(r => r.a !== r.b);
  return card(title, all.length ? h("p", { class: "muted", text: all.length + " recorded in both runs, "
    + (all.length - rows.length) + " unchanged" + (rows.length > 15 ? "; the 15 largest changes" : "") + "." }) : null,
  rows.length ? table([
    { label: "Name", cell: r => h("span", { class: "mono", text: r.name }) },
    { label: "A ms", num: true, cell: r => fmt(r.a) },
    { label: "B ms", num: true, cell: r => fmt(r.b) },
    { label: "Change", num: true, cell: r => h("span", { class: (r.ratio ?? 1) > 1 ? "down" : (r.ratio ?? 1) < 1 ? "up" : "muted",
      text: ratio(r.ratio) }) },
  ], rows.slice(0, 15)) : h("p", { class: "muted", text: all.length ? "No change." : "Nothing recorded in both runs." }));
}

// ---------- jobs ----------

async function live(path, options) {
  if (EXPORT) {
    const has = !(options && options.method) && exported(path);
    return { ok: has, status: has ? 200 : 404, body: has ? EXPORT.api[path] : { error: READ_ONLY } };
  }
  const response = await fetch("/api" + path, { ...options, headers: { Accept: "application/json", ...(options && options.headers) } });
  const body = await response.json().catch(() => ({}));
  return { ok: response.ok, status: response.status, body };
}

async function action(path, body) {
  if (EXPORT) return { ok: false, status: 0, body: { error: READ_ONLY } };
  const session = await api("/session");
  return live(path, { method: "POST", headers: { "Content-Type": "application/json", "X-Console-Token": session.token },
    body: JSON.stringify(body || {}) });
}

const TRAFFIC = { NONE: ["PASS", "no traffic"], PASSIVE: ["INFO", "passive traffic"], ACTIVE: ["WARN", "active traffic"] };
const RUN_STATE = { RUNNING: ["INFO", "running"], SUCCEEDED: ["PASS", "succeeded"], FAILED: ["FAIL", "failed"],
  CANCELLED: ["WARN", "cancelled"], TIMED_OUT: ["FAIL", "timed out"], NOT_STARTED: ["FAIL", "not started"] };
const trafficPill = t => pill(TRAFFIC[t][0], TRAFFIC[t][1]);
const statePill = s => pill((RUN_STATE[s] || [null])[0], (RUN_STATE[s] || [null, s])[1]);

const JOBS_EXAMPLE = `jobs:
  example-tests:
    title: Example tests
    kind: gradle                 # gradle | quality | security-audit | load | command
    command: ["./gradlew", "--no-daemon", ":example-tests:test"]
    environment: local
    traffic: none                # none | passive | active
  quality:
    kind: quality
    command: ["module-quality/build/install/testforge-quality/bin/testforge-quality", "check"]
  shop-load:
    kind: load
    traffic: active
    targets: ["http://127.0.0.1:8080"]
    command: ["./gradlew", "--no-daemon", ":example-tests:loadTest"]
    timeout: 20m`;

function confirmTraffic(job) {
  return new Promise(resolve => {
    const box = h("input", { type: "checkbox", id: "confirm-box" });
    const start = h("button", { type: "button", class: "btn primary", disabled: true, text: "Start " + job.title });
    box.addEventListener("change", () => { start.disabled = !box.checked; });
    const dialog = h("dialog", { class: "modal", "aria-labelledby": "confirm-title" },
      h("h2", { id: "confirm-title", text: "Start " + job.title + "?" }),
      h("p", {}, "This job sends ", trafficPill(job.traffic), " to:"),
      h("ul", { class: "plain targets" }, job.targets.map(t => h("li", { class: "mono", text: t }))),
      h("p", { class: "muted", text: "Environment " + job.environment + ". The targets come from " + "testforge.yml"
        + "; the console cannot change them." }),
      h("label", { class: "check", for: "confirm-box" }, box, " These targets are ours, and they may receive this traffic now."),
      h("div", { class: "modal-actions" },
        h("button", { type: "button", class: "btn", text: "Cancel", onclick: () => { dialog.close(); resolve(false); } }),
        start));
    start.addEventListener("click", () => { dialog.close(); resolve(true); });
    dialog.addEventListener("cancel", () => resolve(false));
    dialog.addEventListener("close", () => dialog.remove());
    document.body.append(dialog);
    dialog.showModal();
  });
}

async function jobsView(args) {
  const root = h("div", {});
  let selected = args[0] || null;
  let message = null;
  const logState = { id: null, lines: [], last: 0, dropped: 0 };

  const startJob = async job => {
    let confirmed = false;
    if (job.traffic !== "NONE") {
      confirmed = await confirmTraffic(job);
      if (!confirmed) return;
    }
    const answer = await action("/jobs/" + encodeURIComponent(job.id) + "/start", { confirmTraffic: confirmed });
    if (answer.ok) { selected = answer.body.id; message = null; history.replaceState(null, "", "#/jobs/" + selected); }
    else message = answer.body.error || "the console refused: " + answer.status;
    await draw();
  };

  const cancel = async id => {
    const answer = await action("/executions/" + id + "/cancel");
    if (!answer.ok) message = answer.body.error || "could not cancel: " + answer.status;
    await draw();
  };

  const draw = async () => {
    const catalog = await live("/jobs");
    if (!catalog.ok) { replace(root, h("h1", { text: "Jobs" }), empty("Jobs not readable", catalog.body.error)); return; }
    const c = catalog.body;
    const running = c.executions.find(e => e.state === "RUNNING");
    if (!selected && c.executions.length) selected = c.executions[0].id;
    const current = c.executions.find(e => e.id === selected) || null;
    replace(root,
      h("h1", { text: "Jobs" }),
      h("p", { class: "sub", text: "Only the jobs declared in " + c.file + " can start, one at a time. A job that sends "
        + "traffic asks first; every start, cancel and refusal is written to the audit log." }),
      message ? h("p", { class: "alert", role: "alert", text: message }) : null,
      !c.present ? h("div", { class: "stack" }, empty("No " + c.file + " in the project",
        "Declare the jobs the console may start, review the file like code, then reload."),
      card("Example", h("pre", { class: "code", text: JOBS_EXAMPLE }))) : null,
      c.problems.length ? card("Left out of " + c.file + " (" + c.problems.length + ")",
        h("ul", { class: "plain" }, c.problems.map(p => h("li", { text: p })))) : null,
      c.jobs.length ? card("Declared jobs", table([
        { label: "Job", cell: j => h("div", {}, h("strong", { text: j.title }), h("div", { class: "muted mono", text: j.id })) },
        { label: "Kind", nowrap: true, cell: j => j.kind },
        { label: "Environment", nowrap: true, cell: j => j.environment },
        { label: "Traffic", cell: j => h("div", {}, trafficPill(j.traffic),
          j.targets.length ? h("div", { class: "mono muted small", text: j.targets.join(", ") }) : null) },
        { label: "Command", cell: j => h("code", { class: "cmd", text: j.command.join(" ") }) },
        { label: "", nowrap: true, cell: j => EXPORT ? h("span", { class: "muted", text: "local console only" }) : h("button", { type: "button", class: "btn primary", disabled: !!running,
          title: running ? running.title + " is running" : null, onclick: () => startJob(j),
          text: j.traffic === "NONE" ? "Start" : "Start…" }) },
      ], c.jobs)) : null,
      c.executions.length ? h("div", { class: "grid two" },
        card("Recent runs of jobs", table([
          { label: "Job", cell: e => e.title },
          { label: "State", cell: e => statePill(e.state) },
          { label: "Started", cell: e => when(e.startedAt) },
          { label: "Seconds", num: true, cell: e => fmt(e.seconds) },
          { label: "Exit", num: true, cell: e => e.exitCode === null ? "—" : String(e.exitCode) },
        ], c.executions, row => { selected = row.id; history.replaceState(null, "", "#/jobs/" + row.id); draw(); },
        c.executions.indexOf(current))),
        current ? await executionCard(current, logState, cancel) : null) : null);
    if (current && current.state === "RUNNING") {
      setTimeout(() => { if (root.isConnected) draw(); }, 1000);
    }
  };
  await draw();
  return root;
}

async function executionCard(execution, logState, cancel) {
  if (logState.id !== execution.id) Object.assign(logState, { id: execution.id, lines: [], last: 0, dropped: 0 });
  const answer = await live("/executions/" + execution.id + "?after=" + logState.last);
  if (answer.ok) {
    logState.lines.push(...answer.body.lines.map(l => l.text));
    logState.last = answer.body.last;
    logState.dropped = answer.body.dropped;
    const overflow = logState.lines.length - 2000;
    if (overflow > 0) logState.lines.splice(0, overflow);
  }
  const pre = h("pre", { class: "log", tabindex: "0", "aria-label": "Output of " + execution.title,
    text: logState.lines.join("\n") || (execution.state === "RUNNING" ? "Waiting for output…" : "No output.") });
  setTimeout(() => { pre.scrollTop = pre.scrollHeight; }, 0);
  return card(execution.title,
    h("div", { class: "toolbar" }, statePill(execution.state),
      h("span", { class: "muted", text: fmt(execution.seconds) + " s" + (execution.exitCode === null ? "" : " · exit " + execution.exitCode) }),
      execution.state === "RUNNING" ? h("button", { type: "button", class: "btn danger", text: "Cancel",
        onclick: () => cancel(execution.id) }) : null),
    execution.detail ? h("p", { class: "muted", text: execution.detail }) : null,
    logState.dropped ? h("p", { class: "muted", text: logState.dropped + " earlier lines are not kept." }) : null,
    pre,
    execution.newRuns.length ? h("p", {}, "New runs: ", execution.newRuns.map((r, i) => [i ? ", " : "",
      h("a", { href: "#/runs/" + encodeURIComponent(r), text: r })])) : null);
}

// ---------- generate ----------

const FILE_ACTION = { NEW: ["PASS", "new"], REPLACE: ["WARN", "replaced"], UNCHANGED: [null, "unchanged"],
  DELETE: ["FAIL", "deleted"], KEPT: ["INFO", "kept: the team's"] };
const actionPill = a => pill((FILE_ACTION[a] || [null])[0], (FILE_ACTION[a] || [null, a])[1]);
const CHECKED = v => v === true ? pill("PASS", "checked") : v === false ? pill("FAIL", "check failed")
  : pill(null, "not checked");

const TESTGEN_EXAMPLE = `forge:
  api-discovery:
    specs:
      tasks:
        location: file:openapi/tasks.yaml
  testgen:
    output-dir: generated-tests      # the only directory Generate writes to`;

/**
 * Generate: a spec, a target per kind, then the preview — every file with what would happen to it, each target's
 * own check, what changed for tests, the diff — and only then the write, of exactly that preview.
 */
async function generateView() {
  const root = h("div", {});
  const answer = await live("/generate");
  if (!answer.ok) {
    replace(root, h("h1", { text: "Generate" }), empty("Generate not available", answer.body.error));
    return root;
  }
  const g = answer.body;
  const intro = [h("h1", { text: "Generate" }),
    h("p", { class: "sub", text: "Draft tests from one of the project's API documents. testforge-testgen runs into a "
      + "temporary directory; you see every file it would write before anything is written. Tests and scaffolds the "
      + "team already has are kept as they are; only the model and each target's generated/ are replaced." })];
  if (!g.present) {
    replace(root, ...intro, empty("Nothing to generate from", g.problem),
      card("Example " + g.configFile, h("pre", { class: "code", text: TESTGEN_EXAMPLE })));
    return root;
  }
  const spec = h("select", { id: "g-spec" }, g.specs.map(s => h("option", { value: s.id, text: s.id + " — " + s.location })));
  const api = h("select", { id: "g-api" }, h("option", { value: "", text: "none" }),
    g.kinds.api.map(t => h("option", { value: t, text: t })));
  api.value = g.kinds.api.includes("python-pytest") ? "python-pytest" : "";
  const load = h("input", { type: "checkbox", id: "g-load" });
  const status = h("p", { class: "alert", role: "alert", hidden: true });
  const result = h("div", { class: "stack" });
  const go = h("button", { type: "button", class: "btn primary", text: "Preview", disabled: !g.command,
    title: g.command ? null : "set forge.console.testgen-command" });
  const fail = message => { status.textContent = message; status.hidden = false; };

  go.addEventListener("click", async () => {
    status.hidden = true;
    go.disabled = true;
    go.textContent = "Running testforge-testgen…";
    const preview = await action("/generate/preview", { spec: spec.value, api: api.value || null, load: load.checked });
    go.disabled = false;
    go.textContent = "Preview";
    if (!preview.ok) { fail(preview.body.error || "refused: " + preview.status); replace(result); return; }
    showPreview(preview.body);
  });

  const showPreview = p => {
    const counts = p.counts || {};
    const write = h("button", { type: "button", class: "btn primary", disabled: !p.writable,
      text: "Write to " + p.dir });
    write.addEventListener("click", async () => {
      write.disabled = true;
      const written = await action("/generate/" + p.id + "/apply");
      if (!written.ok) { fail(written.body.error || "not written: " + written.status); write.disabled = false; return; }
      replace(result, card("Written",
        h("p", {}, pill("PASS", "written"), " ", written.body.written.length + " file(s) in ",
          h("span", { class: "mono", text: written.body.dir }), ", " + written.body.deleted.length + " deleted, "
          + written.body.kept.length + " of the team's kept."),
        h("p", { class: "muted", text: "Nothing is committed: review it with git diff. Fill in the review markers, then "
          + "run the tests from Jobs with a job testforge.yml declares for them." }),
        h("p", {}, h("a", { href: "#/jobs", text: "Open Jobs" }))));
    });
    replace(result,
      card("What would be written to " + p.dir,
        h("div", { class: "toolbar" }, ["new", "replace", "delete", "kept", "unchanged"].filter(k => counts[k])
          .map(k => h("span", { class: "muted", text: counts[k] + " " + k }))),
        p.review ? h("p", {}, "Review: ", h("strong", { text: String(p.review).replaceAll("_", " ") }),
          p.needs ? " — " + p.needs + " item(s) for a person to fill in; each fails as a review marker until then" : "")
          : null,
        p.failure ? h("p", { class: "alert", text: p.failure }) : null,
        table([
          { label: "File", cell: f => h("span", { class: "mono", text: f.path }) },
          { label: "Write", nowrap: true, cell: f => actionPill(f.action) },
        ], p.files)),
      (p.scenarios || []).length ? card("Business scenarios",
        h("p", { class: "muted", text: p.scenarios.filter(s => s.test).length + " of " + p.scenarios.length
          + " drafts became a test. Who may do what, and every expected status, is still yours to review." }),
        table([
          { label: "Draft", cell: s => h("strong", { text: s.id }) },
          { label: "Test", nowrap: true, cell: s => s.test ? pill("INFO", "to review") : pill("WARN", "no test") },
          { label: "Calls", cell: s => h("span", { class: "mono", text: (s.calls || []).join(" → ") || "—" }) },
          { label: "Why, or what to write by hand", cell: s => (s.notes || []).length
            ? h("ul", { class: "plain" }, s.notes.map(n => h("li", { text: n }))) : "—" },
        ], p.scenarios)) : null,
      card("Each target's own check", table([
        { label: "Target", cell: t => h("strong", { text: t.target }) },
        { label: "Check", nowrap: true, cell: t => CHECKED(t.checked) },
        { label: "Ran", cell: t => (t.checks || []).join(", ") || "—" },
        { label: "Not run", cell: t => t.checkSkipped || "—" },
      ], p.results || []),
        (p.results || []).flatMap(t => (t.errors || []).map(e => h("p", { class: "mono small", text: t.target + ": " + e }))),
        (p.results || []).flatMap(t => (t.skipped || []).map(s => h("p", { class: "muted small", text: t.target
          + " skipped " + s })))),
      (p.changes || []).length ? card("What changed for tests", h("ul", { class: "plain" },
        p.changes.map(c => h("li", {}, pill(c.impact === "BREAKING" ? "FAIL" : "WARN", c.impact),
          " ", h("span", { class: "mono", text: c.location }), c.detail ? " — " + c.detail : "")))) : null,
      card("Diff", diffView(p.diff)),
      h("div", { class: "modal-actions" },
        p.writable ? null : h("span", { class: "muted", text: (p.files || []).length
          ? "A target's check failed: this generation is not written." : "Nothing was generated, so there is nothing to write." }),
        write));
  };

  replace(root, ...intro,
    g.command ? null : h("p", { class: "alert", text: "Set forge.console.testgen-command to testforge-testgen "
      + "(./gradlew :module-testgen:installDist) to generate from the console." }),
    card("What to generate",
      h("div", { class: "form" },
        h("label", { for: "g-spec", text: "API document" }), spec,
        h("label", { for: "g-api", text: "API and contract tests" }), api,
        h("label", { class: "check", for: "g-load" }, load, " Load: a k6 staircase for module-load"),
        h("p", { class: "muted", text: "Written to " + g.outputDir + (g.role ? ", chains acting as " + g.role : "")
          + ". From " + g.configFile + "; the console cannot change where it writes." })),
      h("div", { class: "modal-actions" }, go)),
    status, result);
  return root;
}

// ---------- start ----------

document.getElementById("drawer-close").addEventListener("click", () => { document.getElementById("drawer").hidden = true; });
document.addEventListener("keydown", e => { if (e.key === "Escape") document.getElementById("drawer").hidden = true; });
document.getElementById("reload").addEventListener("click", () => { state.cache.clear(); project(); route(); });
window.addEventListener("hashchange", route);
project();
route();
