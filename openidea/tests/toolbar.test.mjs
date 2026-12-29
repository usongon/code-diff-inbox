// Run the actual toolbar in a small DOM double. The Wasm side of this protocol
// is exercised with OpenIDEA in tests/host/roundtrip.rs.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import { runInNewContext } from "node:vm";

const web = (file) => readFileSync(new URL("../web/inbox." + file, import.meta.url), "utf8");
const html = web("html");
const script = web("js");

class Element extends EventTarget {
  dataset = {};
  attributes = {};
  value = "";
  setAttribute(key, value) { this.attributes[key] = value; }
  removeAttribute(key) { delete this.attributes[key]; }
  toggleAttribute(key, yes) { if (yes) this.setAttribute(key, ""); else this.removeAttribute(key); }
  fire(type, options) { this.dispatchEvent(Object.assign(new Event(type), options)); }
}

function toolbar() {
  const ids = {};
  const elements = [];
  for (const [, tag, attrs] of html.matchAll(/<([a-z]+)\b([^>]*)>/gi)) {
    const el = new Element();
    elements.push(el);
    const id = attrs.match(/\bid="([^"]+)"/)?.[1];
    if (id) ids[id] = el;
    if (["main", "header"].includes(tag)) ids[tag] = el;
    for (const [, key, value] of attrs.matchAll(/data-(\w+)="([^"]+)"/g)) el.dataset[key] = value;
  }
  const sent = [], mounts = [], timers = new Set();
  let receive;
  const document = {
    documentElement: {},
    getElementById: id => ids[id],
    querySelector: tag => ids[tag],
    querySelectorAll: selector => elements.filter(el => selector.slice(6, -1) in el.dataset),
  };
  const openidea = {
    postMessage: message => sent.push(JSON.parse(message)),
    onMessage: callback => { receive = callback; },
    tab: { review: async (...args) => { mounts.push(args); } },
  };
  runInNewContext(script, {
    document, window: { openidea },
    setTimeout: fn => { timers.add(fn); return fn; },
    clearTimeout: fn => timers.delete(fn),
  });
  const flush = () => {
    const snapshot = [...timers];
    timers.clear();
    for (const fn of snapshot) fn();
  };
  const reply = (changes = {}) => receive(JSON.stringify({
    reply: "ready", revision: 1, lang: "zh-CN", mode: "committed", query: "",
    root: "/project", branch: "feature", base: "main", head: "1234567890",
    start: "abcdef1234", selected: "pair", file: "src/code.ts", markable: true,
    source: true, count: 2, total: 2, position: 1, reviewed: 0, ...changes,
  }));
  assert.deepEqual(sent.shift(), { action: "ready" });
  return { ids, reply, flush, sent, mounts };
}

test("the native slot receives stable comparison keys and clears for no matches", () => {
  const { ids, reply, mounts, sent } = toolbar();
  reply();
  assert.equal(ids.count.textContent, "已审 0/2");
  assert.deepEqual(mounts[0], [ids.native, 1, "pair"]);
  ids.mark.fire("click");
  assert.deepEqual(sent.shift(), { action: "mark", revision: 1, selected: "pair" });
  reply({ reply: "mark", revision: 2, reviewed: 1, marked: true });
  assert.equal(ids.mark.attributes["aria-pressed"], "true");
  reply({ revision: 1 });
  assert.equal(ids.count.textContent, "已审 1/2");
  reply({ revision: 3, lang: "en", count: 0, query: "none", selected: null, source: false, markable: false });
  assert.deepEqual(mounts.at(-1), [null]);
  assert.equal(ids["empty-text"].textContent, "No matching files.");
  assert.ok(ids.mark.disabled && ids.source.disabled);
});

test("native selection updates cannot finish a still pending search or refresh", () => {
  const { ids, reply, sent, flush } = toolbar();
  reply();
  ids.search.value = "层";
  ids.search.fire("input", { isComposing: true });
  flush();
  assert.equal(sent.length, 0);
  ids.search.fire("compositionend");
  assert.equal(sent.shift().query, "层");
  ids.search.value = "层级";
  ids.search.fire("input");
  reply({ reply: null, selected: "other" });
  flush();
  assert.equal(sent.length, 0);
  reply({ reply: "search", revision: 2, query: "层" });
  flush();
  assert.deepEqual(sent.shift(), { action: "search", query: "层级", revision: 2, selected: "pair" });
  reply({ reply: "search", revision: 3, query: "层级" });
  ids.refresh.fire("click");
  assert.equal(sent.shift().action, "refresh");
  reply({ revision: 3, query: "层级", reply: null });
  ids.refresh.fire("click");
  assert.equal(sent.length, 0);
  reply({ revision: 4, query: "层级", reply: "refresh", error: "retry later" });
  assert.equal(ids.header.attributes["aria-busy"], "false");
  assert.equal(ids.error.textContent, "retry later");
});

test("untrusted labels remain literal and a closed review drops its slot", () => {
  const { ids, reply, sent, mounts } = toolbar();
  const value = "<img src=x>";
  reply({ file: value, branch: value, source: false });
  assert.equal(ids.path.textContent, value);
  assert.equal(ids.branch.textContent, value);
  assert.ok(ids.source.disabled);
  ids.disk.fire("click");
  assert.equal(sent.shift().action, "disk");
  reply({ expired: true, error: "reopen" });
  assert.equal(ids.error.textContent, "reopen");
  assert.ok(ids.header.hidden);
  assert.deepEqual(mounts.at(-1), [null]);
});
