// What the History and Compare views read off quality history entries
// (module-quality's history/run-*.json). Pure functions over the entries as
// the API returns them, oldest first: no DOM, so they can be checked alone.
// Nothing here judges: the gate's verdicts stay in quality.json. These are
// the counts behind them, each labelled with how it was taken.

/** Mean of an entry's recorded dimension scores, or null without any. */
export function meanScore(entry) {
  const values = Object.values(entry.scores || {}).filter(v => typeof v === "number");
  return values.length ? values.reduce((a, b) => a + b, 0) / values.length : null;
}

/** A stable key for an entry: its recordedAt (a runId may be missing or repeated across JVMs). */
export const key = entry => entry.recordedAt;

/** Every dimension that has a score in any entry, with its score per entry (null where not scored). */
export function dimensionSeries(entries) {
  const names = [];
  for (const entry of entries) {
    for (const name of Object.keys(entry.scores || {})) if (!names.includes(name)) names.push(name);
  }
  return names.map(name => ({
    name,
    points: entries.map(entry => ({ key: key(entry), runId: entry.runId, score: (entry.scores || {})[name] ?? null })),
  }));
}

/**
 * Tests flaky by the history, as module-quality counts them: a run recorded the
 * test FLAKY (it passed on a retry), or on one revision it both PASSED and FAILED.
 */
export function flaky(entries) {
  const found = new Map();
  const note = (test, why) => {
    if (!found.has(test)) found.set(test, new Set());
    found.get(test).add(why);
  };
  const byRevision = new Map();
  for (const entry of entries) {
    for (const [test, outcome] of Object.entries(entry.outcomes || {})) {
      if (outcome === "FLAKY") note(test, "passed on a retry in a run of " + (entry.revision || "an unknown revision"));
    }
    if (!entry.revision) continue;
    if (!byRevision.has(entry.revision)) byRevision.set(entry.revision, []);
    byRevision.get(entry.revision).push(entry);
  }
  for (const [revision, runs] of byRevision) {
    const seen = new Map();
    for (const entry of runs) {
      for (const [test, outcome] of Object.entries(entry.outcomes || {})) {
        if (!seen.has(test)) seen.set(test, new Set());
        seen.get(test).add(outcome);
      }
    }
    for (const [test, outcomes] of seen) {
      if (outcomes.has("PASSED") && outcomes.has("FAILED")) note(test, "passed and failed on revision " + revision);
    }
  }
  return [...found].map(([test, reasons]) => ({ test, reasons: [...reasons] }))
    .sort((a, b) => a.test.localeCompare(b.test));
}

export function median(values) {
  if (!values.length) return null;
  const sorted = [...values].sort((a, b) => a - b);
  const mid = Math.floor(sorted.length / 2);
  return sorted.length % 2 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) / 2;
}

/**
 * The newest entry's values of {@code field} ("durations" or "latencies") against the
 * median of the same name over the earlier entries that recorded it — at least
 * {@code minRuns} of them — slowest change first.
 */
export function slower(entries, field, minRuns = 3) {
  if (entries.length < 2) return [];
  const latest = entries[entries.length - 1];
  const earlier = entries.slice(0, -1);
  const rows = [];
  for (const [name, value] of Object.entries(latest[field] || {})) {
    const before = earlier.map(e => (e[field] || {})[name]).filter(v => typeof v === "number");
    if (before.length < minRuns) continue;
    const mid = median(before);
    rows.push({ name, latest: value, median: mid, runs: before.length, ratio: mid > 0 ? value / mid : null });
  }
  return rows.sort((a, b) => (b.ratio ?? 0) - (a.ratio ?? 0));
}

/** Capacity per scenario and plan: runs are comparable only under the same plan. */
export function capacityByPlan(entries) {
  const groups = new Map();
  for (const entry of entries) {
    for (const [scenario, cap] of Object.entries(entry.capacity || {})) {
      const id = scenario + "\u0000" + (cap.plan || "");
      if (!groups.has(id)) groups.set(id, { scenario, plan: cap.plan || "", runs: [] });
      groups.get(id).runs.push({ key: key(entry), runId: entry.runId, recordedAt: entry.recordedAt,
        sustainedRate: cap.sustainedRate ?? null, breakingRate: cap.breakingRate ?? null,
        peak: cap.peakOkRequestsPerSecond ?? null });
    }
  }
  return [...groups.values()];
}

/**
 * Run {@code a} against run {@code b}: scores, tests whose outcome
 * changed, durations and latencies both recorded, capacity per scenario.
 */
export function compare(a, b) {
  const names = [...new Set([...Object.keys(a.scores || {}), ...Object.keys(b.scores || {})])];
  const scores = names.map(name => {
    const before = (a.scores || {})[name] ?? null, after = (b.scores || {})[name] ?? null;
    return { name, a: before, b: after, delta: before !== null && after !== null ? after - before : null };
  });
  const tests = { broke: [], fixed: [], changed: [], added: [], removed: [] };
  const outA = a.outcomes || {}, outB = b.outcomes || {};
  for (const [test, after] of Object.entries(outB)) {
    const before = outA[test];
    if (before === undefined) tests.added.push({ test, b: after });
    else if (before === after) continue;
    else if (after === "FAILED") tests.broke.push({ test, a: before, b: after });
    else if (before === "FAILED") tests.fixed.push({ test, a: before, b: after });
    else tests.changed.push({ test, a: before, b: after });
  }
  for (const [test, before] of Object.entries(outA)) {
    if (!(test in outB)) tests.removed.push({ test, a: before });
  }
  const pairs = field => Object.entries(b[field] || {})
    .filter(([name]) => typeof (a[field] || {})[name] === "number")
    .map(([name, after]) => {
      const before = a[field][name];
      return { name, a: before, b: after, ratio: before > 0 ? after / before : null };
    })
    .sort((x, y) => (y.ratio ?? 0) - (x.ratio ?? 0));
  const scenarios = [...new Set([...Object.keys(a.capacity || {}), ...Object.keys(b.capacity || {})])];
  const capacity = scenarios.map(scenario => {
    const ca = (a.capacity || {})[scenario] || null, cb = (b.capacity || {})[scenario] || null;
    return { scenario, a: ca, b: cb, samePlan: !!(ca && cb && ca.plan === cb.plan) };
  });
  return { scores, tests, durations: pairs("durations"), latencies: pairs("latencies"), capacity,
    revisions: { a: a.revision || null, b: b.revision || null } };
}
