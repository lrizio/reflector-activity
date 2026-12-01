// P25, NXDN and M17 activity, read from reflectors' own public web dashboards.
// Passive only: plain HTTP page requests. Nothing joins a reflector and no callsign is sent.
// Coverage is limited to reflectors that publish a readable table; the rest can't be seen this way.
import fs from "node:fs";
import path from "node:path";

const HEADERS = { "user-agent": "reflector-activity/0.1 (personal local tool)" };
const LIST_URL = (m) => `https://www.pistar.uk/downloads/${m.toUpperCase()}_Hosts.txt`; // data provided by DVRef (https://dvref.com/aup/)
export const WEB_MODES = ["p25", "nxdn", "m17"];

const clean = (s) => s.replace(/<[^>]+>/g, " ").replace(/&nbsp;/g, " ").replace(/&amp;/g, "&").replace(/&#?\w+;/g, "").replace(/\s+/g, " ").trim();
// strip everything that adds noise inside table cells (mrefd puts lookup menus and flag tooltips there)
const strip = (html) => html
  .replace(/<!--[\s\S]*?-->/g, "")
  .replace(/<(script|style|svg|form)\b[\s\S]*?<\/\1>/gi, "")
  .replace(/<details\b[\s\S]*?<summary[^>]*>([\s\S]*?)<\/summary>[\s\S]*?<\/details>/gi, "$1");

const CALL_HEAD = /^(call\s*-?\s*sign(\s*\/.*)?|call|source)$/i;
const TIME_HEAD = /(time|last\s*heard|date)/i;
const NOT_TIME = /(tx.?time|dur|uptime|connect|link)/i;
const NOT_ACTIVITY = /(reporting|last\s*seen|connected|linked since|uptime|protocol)/i; // tables of linked gateways, not talkers
const TRAFFIC_HEAD = /^(target|talk\s*group|dest(ination)?|dur(ation)?(\s*\(s\))?|tx.?time(\s*\(s\))?|last\s*heard)$/i;
const STAMP =/(\d{4}[-/.]\d\d[-/.]\d\d|\d\d[-/.]\d\d[-/.]\d{2,4}|\b\d{1,2}\s+[A-Z][a-z]{2}\b|\b[A-Z][a-z]{2}\s+\d{1,2}\b).{0,12}?\d{1,2}:\d\d(:\d\d)?/;

// A page's own clock as a number, for comparing rows from the same page. null if the format is ambiguous.
export function stampMs(t) {
  let m = t.match(/(\d{4})[-/.](\d\d)[-/.](\d\d)\D+(\d{1,2}):(\d\d)(?::(\d\d))?/);
  if (m) return Date.UTC(+m[1], m[2] - 1, +m[3], +m[4], +m[5], +(m[6] ?? 0));
  m = t.match(/(\d\d)\.(\d\d)\.(\d{4})\D+(\d{1,2}):(\d\d)(?::(\d\d))?/); // dd.mm.yyyy (mrefd)
  return m ? Date.UTC(+m[3], m[2] - 1, +m[1], +m[4], +m[5], +(m[6] ?? 0)) : null;
}

const LATE_MS = 10 * 60_000; // a row may be listed a little after newer ones, never much later
const BURST = 20;            // more new rows than this in one poll is a page reloading history, not real traffic

// Which of this poll's rows are genuinely new transmissions? Updates ref.seen / ref.newest.
export function takeNew(ref, rows) {
  const key = (r) => `${r.call}|${r.time}`;
  let fresh = ref.seen ? rows.filter((r) => !ref.seen.has(key(r))) : []; // first snapshot is only a baseline
  // some pages only sometimes include their full log, so "not seen before" alone would count old rows
  fresh = fresh.filter((r) => { const t = stampMs(r.time); return t == null || ref.newest == null || t >= ref.newest - LATE_MS; });
  if (fresh.length > BURST) fresh = [];
  for (const r of rows) { const t = stampMs(r.time); if (t != null && !(t <= ref.newest)) ref.newest = t; }
  // keep old keys too, so a row that drops off the page and returns isn't counted again
  ref.seen = new Set([...(ref.seen ?? []), ...rows.map(key)].slice(-Math.max(600, rows.length * 2)));
  return fresh;
}

// Returns { found: a readable activity table exists, rows: [{call, time, module, target, mode}] }
export function parseActivity(html) {
  const out = new Map();
  let found = false;
  for (const table of strip(html).split(/<\/table>/i)) {
    let cols = null;
    for (const tr of table.split(/<tr\b/i).slice(1)) {
      const cells = [...tr.matchAll(/<(t[hd])\b[^>]*>([\s\S]*?)(?=<\/t[hd]>|<t[hd]\b|<\/tr>|$)/gi)];
      const text = cells.map((c) => clean(c[2]));
      if (!text.length) continue;
      const call = text.findIndex((t) => CALL_HEAD.test(t));
      if (call >= 0) { // header row
        const time = text.findIndex((t) => TIME_HEAD.test(t) && !NOT_TIME.test(t));
        // A bare "Time | Callsign" table is usually the connected-repeater list, whose times refresh
        // on every keep-alive. Only accept tables with a column that shows real traffic.
        cols = time >= 0 && !text.some((t) => NOT_ACTIVITY.test(t)) && text.some((t) => TRAFFIC_HEAD.test(t)) ? {
          n: text.length, call, time,
          module: text.findIndex((t) => /^module$/i.test(t)),
          target: text.findIndex((t) => /^(target|talk\s*group|dest(ination)?)$/i.test(t)),
          mode: text.findIndex((t) => /^mode$/i.test(t)),
        } : null;
        if (cols) found = true;
        continue;
      }
      if (!cols || text.length < cols.n - 1) continue;
      const time = (text[cols.time]?.match(STAMP) || [])[0]; // absolute stamps only: "2 min ago" would re-count forever
      const station = (text[cols.call] || "").toUpperCase().split(/[\s/,(-]+/)[0];
      if (!time || !/^(?=.*\d)[A-Z0-9]{3,10}$/.test(station)) continue;
      out.set(`${station}|${time}`, {
        call: station, time,
        module: cols.module >= 0 ? (text[cols.module] || "").slice(0, 1).toUpperCase() : "",
        target: cols.target >= 0 ? text[cols.target] || "" : "",
        mode: cols.mode >= 0 ? text[cols.mode] || "" : "",
      });
    }
  }
  return { found, rows: [...out.values()] };
}

// Many hosts run several services; only accept a page that really is this mode's dashboard.
function isModeDashboard(mode, html) {
  const head = clean((html.match(/<title[^>]*>[\s\S]*?<\/title>/i)?.[0] ?? "") + " " + (html.match(/<h[1-3][^>]*>[\s\S]*?<\/h[1-3]>/gi)?.slice(0, 4).join(" ") ?? ""));
  if (/xlx|urfd|\bURF\w{3}\b/i.test(head)) return false; // multi-protocol reflector pages mix every mode together
  if (mode === "m17") return /mrefd|m17/i.test(head) || /mrefd/i.test(html);
  if (/mrefd/i.test(html)) return false;
  return mode === "p25" ? /p25|project\s*25/i.test(head) : /nxdn/i.test(head);
}

// Rows that belong to one reflector: right mode, and (P25/NXDN) the right talkgroup.
function rowsFor(ref, rows, shared) {
  return rows.filter((r) => {
    // a "Mode" column only filters when it names a radio mode (mrefd uses it for Stream/Packet)
    if (/DMR|YSF|D-?STAR|P25|NXDN|M17/i.test(r.mode) && !r.mode.toUpperCase().includes(ref.mode.toUpperCase())) return false;
    if (ref.mode === "m17") return !shared;
    const tg = r.target.match(/(?:TG\s*)?\b(\d{1,7})\b/)?.[1];
    if (tg) return tg === ref.id;
    return !shared; // no talkgroup shown: only safe when the host has a single reflector
  });
}

async function getPage(host, ms) {
  const r = await fetch(`http://${host.includes(":") ? `[${host}]` : host}/`, { signal: AbortSignal.timeout(ms), headers: HEADERS });
  if (!r.ok) throw new Error("HTTP " + r.status);
  return r.text();
}

async function pool(list, size, fn) {
  let i = 0;
  await Promise.all(Array.from({ length: size }, async () => { while (i < list.length) await fn(list[i++]); }));
}

export function startWebDashboards({ dataDir, onTransmission }) {
  const state = Object.fromEntries(WEB_MODES.map((m) => [m, { listed: 0, refs: new Map() }]));
  const cacheFile = path.join(dataDir, "web_dashboards.json");

  async function loadHosts(mode) {
    const text = await (await fetch(LIST_URL(mode), { signal: AbortSignal.timeout(30_000), headers: HEADERS })).text();
    const rows = text.split(/\r?\n/).filter((l) => l && !l.startsWith("#")).map((l) => l.trim().split(/\s+/))
      .filter(([id, host, port]) => id && host && Number(port)).map(([id, host, port]) => ({ id, host, port: Number(port) }));
    if (rows.length < 20) throw new Error("unexpected host list content");
    return rows;
  }

  function apply(mode, listed, found) {
    const s = state[mode], next = new Map();
    for (const f of found) next.set(f.id, Object.assign(s.refs.get(f.id) ?? { seen: null, newest: null, lastOk: 0 }, f, { mode }));
    s.refs = next; s.listed = listed;
    console.log(`[${mode}] ${found.length} readable dashboards of ${listed} listed reflectors`);
  }

  async function discover() {
    const cache = {};
    for (const mode of WEB_MODES) {
      try {
        const rows = await loadHosts(mode);
        const byHost = Map.groupBy(rows, (r) => r.host);
        const found = [];
        await pool([...byHost], 20, async ([host, refs]) => {
          try {
            const html = await getPage(host, 8000);
            if (!isModeDashboard(mode, html) || !parseActivity(html).found) return;
            for (const r of refs) found.push({ id: r.id, host, shared: refs.length > 1 });
          } catch { /* no web page */ }
        });
        if (!found.length) throw new Error("no readable dashboards found, keeping the old list");
        cache[mode] = { listed: rows.length, found };
        apply(mode, rows.length, found);
      } catch (e) { console.warn(`[${mode}] discovery failed:`, e.message); }
    }
    if (Object.keys(cache).length === WEB_MODES.length) fs.writeFileSync(cacheFile, JSON.stringify({ ts: Date.now(), modes: cache }));
    poll();
  }

  let busy = false;
  async function poll() {
    if (busy) return;
    busy = true;
    try {
      const refs = WEB_MODES.flatMap((m) => [...state[m].refs.values()]);
      await pool([...Map.groupBy(refs, (r) => `${r.mode}|${r.host}`).values()], 10, async (group) => {
        try {
          const page = parseActivity(await getPage(group[0].host, 10_000));
          if (!page.found) return;
          for (const ref of group) {
            ref.lastOk = Date.now();
            const rows = rowsFor(ref, page.rows, ref.shared);
            for (const r of takeNew(ref, rows)) onTransmission(ref, r);
          }
        } catch { /* unreachable this round */ }
      });
    } finally { busy = false; }
  }

  let age = Infinity;
  try {
    const c = JSON.parse(fs.readFileSync(cacheFile, "utf8"));
    for (const m of WEB_MODES) apply(m, c.modes[m].listed, c.modes[m].found);
    age = Date.now() - c.ts;
  } catch { /* no cache yet */ }
  if (age > 7 * 86400_000) discover(); else poll();
  setInterval(poll, 60_000);
  setInterval(discover, 7 * 86400_000);
  return state;
}
