"use strict";

const byId = (id) => document.getElementById(id);
const page = document.querySelector("main");
const search = byId("search");
const labels = {
  committed: ["Committed", "已提交"], disk: ["Disk snapshot", "磁盘快照"],
  worktree: ["Review another worktree", "审查其他工作树"],
  refresh: ["Refresh to latest", "刷新至最新"], settings: ["Base branch settings", "基准分支设置"],
  base: ["Base", "基准"], find: ["Filter files or packages", "筛选文件或包名"],
  prev: ["Previous file", "上一个文件"], next: ["Next file", "下一个文件"],
  source: ["Open live source", "打开源文件"], unavailable: ["Source is unavailable in this project", "当前项目中没有可打开的源文件"],
  reviewed: ["Reviewed", "已审"], remaining: ["Pending", "待审"],
  hide: ["Show only files left to review", "只显示待审文件"], show: ["Show all files", "显示全部文件"],
  mark: ["Mark reviewed", "标为已审"], unmark: ["Mark unreviewed", "取消已审"],
  resumed: ["Resumed the saved commits. Refresh to compare the latest local revisions.", "已恢复上次的提交。刷新后可比较最新本地版本。"],
  busy: ["Reading local changes…", "正在读取本地改动…"],
  done: ["All files reviewed.", "全部文件已审完。"],
  empty: ["No changes since the merge base.", "相对于共同祖先没有改动。"],
  noMatch: ["No matching files.", "没有匹配的文件。"], clear: ["Clear filter", "清除筛选"],
  retry: ["Retry", "重试"], noReply: ["The review did not load. Reopen Code Diff Inbox from Tools.", "无法加载审查。请从工具菜单重新打开 Code Diff Inbox。"],
};
let language = 0;
let state;
let timer;
let sendingSearch = false;
let busy = null;
const t = (name) => labels[name][language];
const tip = (button, text) => { button.title = text; button.setAttribute("aria-label", text); };

function report(error) {
  byId("error").hidden = !error;
  byId("error").textContent = error || "";
}

function post(action, query) {
  const msg = { action, query, revision: state?.revision, selected: state?.selected };
  window.openidea.postMessage(JSON.stringify(msg));
}

function updateSearch() {
  clearTimeout(timer);
  if (!state || sendingSearch || busy || state.query === search.value) return;
  sendingSearch = true;
  post("search", search.value);
}

function perform(action) {
  if (busy || !state) return;
  if (["refresh", "disk", "committed", "worktree"].includes(action)) {
    if (state.mode === action) return;
    busy = action;
    byId("notice").hidden = false;
    byId("notice").textContent = t("busy");
    document.querySelector("header").setAttribute("aria-busy", "true");
  }
  post(action);
}

function render(s) {
  if (s.expired) {
    clearTimeout(timer);
    busy = "expired";
    state = s;
    report(s.error);
    page.removeAttribute("data-files");
    byId("empty-text").textContent = "";
    document.querySelector("header").hidden = true;
    window.openidea.tab.review(null).catch((e) => report(e.message));
    return;
  }
  // Native selection and Locate events can arrive while the user is
  // typing or refreshing. Only a reply to that action unlocks it.
  if (s.reply === "search") sendingSearch = false;
  if (s.reply === busy) busy = null;
  const first = !state || state.expired;
  if (!first && s.revision < state.revision) return;
  const changed = first || s.revision !== state.revision;
  if (first) search.value = s.query;
  state = s;
  language = s.lang.startsWith("zh") ? 1 : 0;
  document.documentElement.lang = language ? "zh-CN" : "en";
  const header = document.querySelector("header");
  header.hidden = false;
  header.setAttribute("aria-busy", String(Boolean(busy)));
  for (const el of document.querySelectorAll("[data-i18n]")) el.textContent = t(el.dataset.i18n);
  for (const el of document.querySelectorAll("[data-tip]")) tip(el, t(el.dataset.tip));
  for (const mode of ["disk", "committed"]) byId(mode).setAttribute("aria-pressed", String(s.mode === mode));
  byId("branch").textContent = s.branch;
  tip(byId("worktree"), t("worktree") + "\n" + s.root);
  byId("head").textContent = s.head;
  byId("base").textContent = t("base") + "  " + s.base;
  tip(byId("settings"), t("settings") + "\n" + s.base + " · " + s.start + " → " + s.branch + " · " + s.head);
  byId("notice").textContent = busy ? t("busy") : s.resumed ? t("resumed") : "";
  byId("notice").hidden = !busy && !s.resumed;
  search.placeholder = t("find");
  search.setAttribute("aria-label", t("find"));
  byId("counter").textContent = (s.position || 0) + " / " + s.count;
  byId("prev").disabled = !s.count || s.position === 1;
  byId("next").disabled = !s.count || s.position === s.count;
  byId("path").textContent = byId("path").title = s.file || "";
  byId("filter").setAttribute("aria-pressed", String(s.pending));
  tip(byId("filter"), t(s.pending ? "show" : "hide"));
  byId("arc").setAttribute("stroke-dasharray", (s.total ? 100 * s.reviewed / s.total : 0) + " 100");
  byId("count").textContent = s.pending ? t("remaining") + " " + (s.total - s.reviewed)
    : t("reviewed") + " " + s.reviewed + "/" + s.total;
  byId("mark").setAttribute("aria-pressed", String(s.marked));
  byId("mark").disabled = !s.markable;
  byId("mark-label").textContent = t(s.marked ? "reviewed" : "mark");
  tip(byId("mark"), t(s.marked ? "unmark" : "mark"));
  byId("source").disabled = !s.source;
  tip(byId("source"), t(s.source ? "source" : "unavailable"));
  report(s.error);
  page.toggleAttribute("data-files", s.count > 0);
  byId("empty-text").textContent = t(!s.total ? "empty" : s.query ? "noMatch" : "done");
  byId("retry").hidden = s.count > 0 || (!s.query && !s.pending);
  byId("retry").textContent = t(s.query ? "clear" : "show");
  if (changed || s.reveal) {
    const mounted = s.count ? window.openidea.tab.review(byId("native"), s.revision, s.selected || undefined)
      : window.openidea.tab.review(null);
    mounted.catch((e) => { if (state.revision === s.revision) report(e.message); });
  }
  if (s.query !== search.value) {
    clearTimeout(timer);
    timer = setTimeout(updateSearch, 90);
  }
}

for (const btn of document.querySelectorAll("[data-action]")) {
  btn.addEventListener("click", () => perform(btn.dataset.action));
}
search.addEventListener("input", (e) => {
  clearTimeout(timer);
  if (!e.isComposing) timer = setTimeout(updateSearch, 120);
});
search.addEventListener("compositionend", updateSearch);
search.addEventListener("keydown", (e) => {
  if (e.isComposing) return;
  if (e.key === "Escape") {
    e.preventDefault();
    search.value = "";
    updateSearch();
  } else if (e.key === "ArrowDown" || e.key === "ArrowUp") {
    e.preventDefault();
    perform(e.key === "ArrowDown" ? "next" : "prev");
  }
});
byId("retry").addEventListener("click", () => {
  if (!state) return post("ready");
  if (state.query) {
    search.value = "";
    updateSearch();
  } else if (state.pending) perform("filter");
});

window.openidea.onMessage((text) => {
  try { render(JSON.parse(text)); } catch (e) { report(e.message); }
});
post("ready");
setTimeout(() => { if (!state) post("ready"); }, 1200);
setTimeout(() => {
  if (state) return;
  byId("empty-text").textContent = t("noReply");
  byId("retry").hidden = false;
}, 5500);
