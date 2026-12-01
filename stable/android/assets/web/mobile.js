/* ===== MCLite 手机版：PC 页面之上的手机适配 =====
 *
 * PC 的 app.js 不认识「运行环境」「存储授权」这些手机概念，
 * 这里只做增量：
 *   1) 首页插一张「手机运行环境」卡片（运行环境检测、接入、打开）
 *   2) 没给存储权限时提示去授权
 *   3) 把「未检测到 Java」的提示纠正成「由运行环境提供」
 * 其余页面/交互完全走 PC 版逻辑。
 */
(() => {
  "use strict";

  const $ = (s, r = document) => r.querySelector(s);
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

  function toast(msg, kind = "") {
    const wrap = $("#toastWrap");
    if (!wrap) return;
    const el = document.createElement("div");
    el.className = "toast " + kind;
    el.textContent = msg;
    wrap.appendChild(el);
    setTimeout(() => {
      el.style.transition = "opacity .3s, transform .3s";
      el.style.opacity = "0";
      el.style.transform = "translateX(14px)";
      setTimeout(() => el.remove(), 320);
    }, kind === "err" ? 5200 : 3000);
  }

  async function japi(path, opts = {}) {
    const res = await fetch(path, {
      method: opts.body ? "POST" : "GET",
      headers: opts.body ? { "Content-Type": "application/json" } : {},
      body: opts.body ? JSON.stringify(opts.body) : undefined,
    });
    let data;
    try {
      data = await res.json();
    } catch {
      throw new Error("服务返回异常 (" + res.status + ")");
    }
    if (!res.ok || data.ok === false) throw new Error(data.error || "请求失败");
    return data;
  }

  async function pollTask(id, onTick) {
    for (let i = 0; i < 3600; i++) {
      const d = await japi("/api/tasks");
      const t = (d.tasks || []).find((x) => x.id === id);
      if (t) {
        if (onTick) onTick(t);
        if (t.status === "success") return t;
        if (t.status === "error") throw new Error(t.error || "失败");
        if (t.status === "canceled") throw new Error("已取消");
      }
      await sleep(800);
    }
    throw new Error("等待超时");
  }

  // ---------------- 卡片 ----------------

  function buildCard() {
    const hero = $("#page-home .hero");
    if (!hero || $("#mobileEnvCard")) return;
    const card = document.createElement("div");
    card.className = "panel mobile-env";
    card.id = "mobileEnvCard";
    card.innerHTML = `
      <div style="display:flex;align-items:center;justify-content:space-between;gap:8px">
        <h3 style="margin:0">手机运行环境</h3>
        <span class="muted" id="meState" style="font-size:11px">检测中…</span>
      </div>
      <p class="panel-desc" style="margin:6px 0 4px">
        Java 版的画面必须由设备上带 LWJGL/OpenGL 移植层的运行环境渲染。
        MCLite 负责下载版本、整合包、模组，装好这里之后「启动游戏」会把游戏交给它。
      </p>
      <div id="meBody"></div>
    `;
    if (hero.insertAdjacentElement) hero.insertAdjacentElement("afterend", card);
    else hero.parentNode.insertBefore(card, hero.nextSibling);
    card.addEventListener("click", onClick);
  }

  let envCache = null;
  let busy = false;

  async function onClick(e) {
    const btn = e.target.closest("[data-me]");
    if (!btn) return;
    const act = btn.dataset.me;
    if (busy) return;

    if (act === "storage") {
      try {
        await japi("/api/mobile/request-storage", { body: {} });
        toast("打开「所有文件访问」开关后回到启动器");
      } catch (err) { toast(err.message, "err"); }
      return;
    }

    if (act === "refresh") {
      await refreshEnv(true);
      return;
    }

    if (act === "selfcheck") {
      sessionStorage.removeItem("mclite.sc.done");
      await checkSelf(true, true);
      return;
    }

    if (act === "use") {
      const dir = btn.dataset.dir;
      try {
        await japi("/api/mobile/use-runtime", { body: { dir } });
        toast("已接入，正在刷新…");
        setTimeout(() => location.reload(), 600);
      } catch (err) { toast(err.message, "err"); }
      return;
    }

    if (act === "open") {
      try {
        await japi("/api/mobile/open-runtime", { body: { pkg: btn.dataset.pkg } });
      } catch (err) { toast(err.message, "err"); }
    }
  }

  async function refreshEnv(force) {
    const body = $("#meBody");
    if (!body) return;
    try {
      const d = await japi("/api/mobile/env");
      envCache = d;
      render(d);
      patchHints(d);
    } catch (err) {
      if (body.querySelector(".me-row") == null) {
        body.innerHTML = `<div class="me-warn">读取运行环境失败：${esc(err.message)}</div>`;
      }
      if (force) toast("读取运行环境失败：" + err.message, "err");
    }
  }

  function esc(s) {
    return String(s == null ? "" : s).replace(/[&<>"']/g, (c) => (
      { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]
    ));
  }

  function render(d) {
    const body = $("#meBody");
    const state = $("#meState");
    if (!body) return;
    if (state) state.textContent = "";

    const parts = [];
    if (!d.storageOk) {
      parts.push(`<div class="me-warn">
        还没给「所有文件访问」权限。不给也能用，但游戏会装进应用私有目录，
        别的启动器读不到。点右边授权后回来刷新。
        <div style="margin-top:7px"><button class="ghost-btn" data-me="storage">去授权</button></div>
      </div>`);
    }

    const rs = (d.runtimes || []);
    const installed = rs.filter((r) => r.installed);
    const usable = rs.filter((r) => r.installed && r.exists && r.writable);

    if (!installed.length) {
      parts.push(`<div class="me-row" style="display:block">
        <div class="me-name">没有检测到运行环境</div>
        <div class="me-dir">Java 版需要一个带渲染层的运行环境。本启动器不下载第三方运行环境；Java 8/17/21 运行时可以在设置页安装（走自建镜像）。</div>
      </div>`);
    } else if (installed.every((r) => !r.exists)) {
      parts.push(`<div class="me-warn" style="background:rgba(87,166,240,.08);border-color:rgba(87,166,240,.28);color:#9fc4ec">
        运行环境还没建过游戏目录。先点它的「打开」进一次运行环境，让它把 .minecraft 建出来，
        再回来点「接入」。
      </div>`);
    }

    for (const r of installed) {
      const badge = r.writable
        ? '<span class="me-badge">目录可写</span>'
        : '<span class="me-badge" style="background:rgba(232,176,74,.12);color:#e8b04a">目录只读</span>';
      const actions = [];
      if (r.pkg) actions.push(`<button class="ghost-btn" data-me="open" data-pkg="${esc(r.pkg)}">打开</button>`);
      if (r.writable && !r.current) actions.push(`<button class="primary-btn" data-me="use" data-dir="${esc(r.dir)}">接入</button>`);
      if (r.current) actions.push('<span class="me-ok" style="font-size:11px">当前目录</span>');
      parts.push(`<div class="me-row">
        <div style="flex:1 1 auto;min-width:150px">
          <div class="me-name">${esc(runtimeLabel(r))}${badge}</div>
          <div class="me-dir">${esc(r.dir)}${r.versions ? " · " + r.versions + " 个版本" : ""}</div>
        </div>
        <div class="me-actions">${actions.join("")}</div>
      </div>`);
    }

    parts.push(`<div class="me-row">
      <div style="flex:1 1 auto;min-width:150px">
        <div class="me-name" style="font-weight:500">当前游戏目录</div>
        <div class="me-dir">${esc(d.gameDir || "-")}</div>
      </div>
      <div class="me-actions">
        <button class="ghost-btn" data-me="refresh">刷新</button>
        <button class="primary-btn" data-me="selfcheck">自检</button>
      </div>
    </div>`);

    if (usable.length && d.gameDir && !usable.some((r) => r.dir === d.gameDir)) {
      parts.push(`<div class="me-warn" style="background:rgba(87,166,240,.08);border-color:rgba(87,166,240,.28);color:#9fc4ec">
        当前游戏目录不在运行环境里。点上面那个「接入」把下载目录切过去，
        你下的版本和模组才会出现在它的启动列表里。
      </div>`);
    }

    body.innerHTML = parts.join("");
  }

  /** 把 PC 版「未检测到 Java」的提示改成手机上的真相。 */
  function patchHints(d) {
    const usable = (d.runtimes || []).filter((r) => r.installed);
    const hint = $("#playHint");
    if (!usable.length) {
      if (hint && /未检测到 Java/.test(hint.textContent)) {
        hint.textContent = "请先自行安装 Java 版运行环境，再点启动";
      }
      const j0 = $("#envJava");
      if (j0 && /未检测到 Java/.test(j0.textContent)) {
        j0.textContent = "未安装手机运行环境";
      }
      return;
    }
    const name = runtimeLabel(usable[0]);
    const j = $("#envJava");
    if (j && /未检测到 Java/.test(j.textContent)) {
      j.textContent = "由 " + name + " 提供（无需单独安装）";
    }
    if (hint && /未检测到 Java/.test(hint.textContent)) {
      hint.textContent = "启动会交给 " + name + "，请在它里面选版本开始游戏";
    }
  }

  /** 手机版和 PC 版的物理差异，改几句文案，别让人照着 PC 的说明找东西。 */
  function patchTexts() {
    document.querySelectorAll("#page-settings .panel").forEach((p) => {
      const h = p.querySelector("h3");
      if (h && h.textContent.includes("Java 自动下载")) {
        const d = p.querySelector(".panel-desc");
        if (d) {
          d.textContent = "开启后，安装或启动游戏时若缺少匹配版本的 Java，"
            + "会自动下载 Android arm64 专用运行时（Amethyst 构建），无需手动操作。";
        }
      }
    });
    const add = $(".java-add span");
    if (add) add.textContent = "缺少 Java？下载 Android 专用 Java 运行时：";

    // 基岩版：PC 版写的是 Windows/winget，手机上换成应用商店语义
    const bedSub = $("#page-bedrock .sub");
    if (bedSub) bedSub.textContent = "手机安装状态、附加包下载与导入";
    const bedPanel = $("#page-bedrock .game-download-panel");
    if (bedPanel) {
      const h = bedPanel.querySelector("h3");
      if (h) h.textContent = "游戏本体 · 从手机应用商店安装";
      const d = bedPanel.querySelector(".panel-desc");
      if (d) {
        d.textContent = "基岩版是付费应用，请从手机自带应用商店或 Google Play 购买安装。"
          + "装好后回到「游戏」页能看到版本号，附加包也能直接交给它导入。";
      }
    }
    ["btnInstallBedrockGame", "btnDownloadInstaller", "btnLaunchInstaller",
      "bedrockGameEnv"].forEach((id) => {
      const e = document.getElementById(id);
      if (e) e.style.display = "none";
    });
    const store = $("#btnOpenStore");
    if (store) store.textContent = "打开应用商店 ↗";
    const storeWeb = $("#btnOpenStoreWeb");
    if (storeWeb) storeWeb.textContent = "打不开商店？用 Play 网页版 ↗";

    const grid = $("#page-multiplayer .mp-grid");
    if (grid && !$("#mpMobileNote")) {
      const n = document.createElement("div");
      n.id = "mpMobileNote";
      n.className = "me-warn";
      n.style.margin = "0 0 12px";
      n.innerHTML = "手机版不提供「开互通房间」：那需要在本机跑 Java 服务端 + Geyser。"
        + "想 Java / 基岩互通，请在<b>电脑版</b>开房间，手机直接加入；"
        + "下面的「局域网扫描」和「加入服务器」在手机上照常可用。";
      grid.parentNode.insertBefore(n, grid);
    }
  }

  // ---------------- 宽度兜底 ----------------
  // 某些 WebView / 无头浏览器里，PC 布局的百分比宽度会被内容撑开（select 的
  // min-content 特别容易把祖先撑到 450+），这里按真实视口宽度直接钉死页面宽度。
  function fitWidth() {
    // 只有竖屏的窄屏才需要钉宽度；横屏（>=600px 且 landscape）走 PC 侧边栏布局，
    // 页面宽度由 flex 决定，别把内联宽度留在上面。
    const narrow = window.matchMedia("(max-width: 900px) and (orientation: portrait)").matches;
    const w = Math.max(280, window.innerWidth - 24);
    document.querySelectorAll(".page").forEach((p) => {
      if (narrow) {
        p.style.setProperty("width", w + "px", "important");
        p.style.setProperty("max-width", w + "px", "important");
      } else {
        p.style.removeProperty("width");
        p.style.removeProperty("max-width");
      }
    });
  }
  fitWidth();
  window.addEventListener("resize", fitWidth);

  // 下载管理默认收起，别挡着首页
  setTimeout(() => {
    const dock = $("#taskDock");
    if (dock && !dock.classList.contains("collapsed")) {
      const btn = $("#taskToggle");
      if (btn) btn.click();
    }
  }, 1600);

  // ---------------- 自建镜像 ----------------
  function buildMirrorPanel() {
    if ($("#mirrorPanel") || !$("#page-settings")) return;
    const grid = $("#page-settings .settings-grid");
    if (!grid) return;
    const panel = document.createElement("div");
    panel.className = "panel";
    panel.id = "mirrorPanel";
    panel.innerHTML = `
      <h3>自建镜像源</h3>
      <p class="panel-desc">
        电脑上启动 MCLite 镜像后，手机和电脑在同一个 WiFi 会自动发现它；
        也可以手动填电脑的地址。手机下载版本、依赖库、资源和 Java 运行时都会优先走它。
      </p>
      <div style="display:flex;flex-wrap:wrap;gap:8px">
        <input id="mirrorUrl" placeholder="http://192.168.1.10:8723"
               style="flex:1 1 220px;min-width:0">
        <button class="ghost-btn" id="mirrorSave">保存并使用</button>
        <button class="ghost-btn" id="mirrorAuto">自动发现</button>
        <button class="ghost-btn" id="mirrorReset">切回 BMCLAPI</button>
      </div>
      <div id="mirrorStatus" class="muted" style="font-size:11.5px;margin-top:8px;line-height:1.6"></div>`;
    grid.parentNode.insertBefore(panel, grid);

    $("#mirrorSave").addEventListener("click", async () => {
      const url = ($("#mirrorUrl").value || "").trim();
      if (!url) return toast("先填镜像地址，或点「自动发现」", "err");
      try {
        const d = await japi("/api/mobile/mirror", { body: { url } });
        renderMirrorStatus(d);
        toast("已切换到自建镜像");
      } catch (err) { toast(err.message, "err"); }
    });
    $("#mirrorAuto").addEventListener("click", async () => {
      toast("正在局域网里找镜像…");
      try {
        const d = await japi("/api/mobile/mirror/discover", { body: {} });
        renderMirrorStatus(d);
        toast("已发现并接入镜像：" + (d.url || ""));
        refreshEnv(true);
      } catch (err) { toast(err.message, "err"); }
    });
    $("#mirrorReset").addEventListener("click", async () => {
      try {
        const d = await japi("/api/mobile/mirror/reset", { body: {} });
        renderMirrorStatus(d);
        toast("已切回 BMCLAPI");
      } catch (err) { toast(err.message, "err"); }
    });
    refreshMirrorStatus();
  }

  function renderMirrorStatus(d) {
    const box = $("#mirrorStatus");
    if (!box) return;
    const url = d && d.url ? d.url : "";
    const health = d && d.health;
    const local = d && d.local;
    let line;
    if (url && health && health.ok) {
      line = `<span style="color:var(--green)">✓ 正在使用自建镜像</span> · ${esc(url)}`
        + ` · 版本 JSON ${health.versionJsons || 0} 个 · Java ${(health.java || []).length} 个`;
    } else if (url) {
      line = `<span style="color:var(--amber)">镜像不可达</span> · ${esc(url)}`
        + ` · ${esc((health && health.error) || "请检查电脑镜像是否启动")}`;
    } else {
      line = "当前使用 BMCLAPI（没有配置自建镜像；同一 WiFi 下会自动发现）";
    }
    if (local && local.ok) {
      line += `<br><span style="color:var(--blue)">本机镜像已启动</span> · ${esc(local.url || "")}`
        + ` · 手机自己也能当镜像源`;
    }
    box.innerHTML = line;
  }

  async function refreshMirrorStatus() {
    if (!$("#mirrorStatus")) return;
    try {
      const d = await japi("/api/mobile/mirror");
      const input = $("#mirrorUrl");
      if (input && !input.value) input.value = d.mirror_url || "";
      renderMirrorStatus(d);
    } catch (err) { /* 忽略 */ }
  }

  // ---------------- 启动自检 ----------------
  let scTaskId = null;
  let scState = null;
  let scResult = null;
  let scDone = false;

  function runtimeLabel(r) {
    if (!r) return "运行环境";
    return String(r.name || "运行环境");
  }

  function scEnsure() {
    if ($("#scMask")) return;
    const mask = document.createElement("div");
    mask.id = "scMask";
    mask.className = "sc-mask";
    mask.hidden = true;
    mask.innerHTML = `
      <div class="sc-box">
        <div class="sc-head">
          <div>
            <strong>启动自检</strong>
            <span id="scSub">检查缺失组件并自动下载</span>
          </div>
          <button class="sc-x" id="scClose">×</button>
        </div>
        <div class="sc-steps" id="scSteps"></div>
        <div class="sc-track"><i id="scFill"></i></div>
        <div class="sc-log" id="scLog">准备自检…</div>
        <div id="scNote"></div>
        <div class="sc-actions">
          <button class="ghost-btn" id="scStorage">去授权</button>
          <button class="ghost-btn" id="scAccount">去账号</button>
          <button class="ghost-btn" id="scRerun">重新自检</button>
          <button class="primary-btn" id="scLater">后台继续</button>
        </div>
      </div>`;
    document.body.appendChild(mask);

    mask.addEventListener("click", (e) => { if (e.target === mask) scOpen(false); });
    $("#scClose").addEventListener("click", () => scOpen(false));
    $("#scLater").addEventListener("click", () => {
      if (scDone) location.reload();
      else scOpen(false);
    });
    $("#scStorage").addEventListener("click", async () => {
      try {
        await japi("/api/mobile/request-storage", { body: {} });
        toast("打开「所有文件访问」开关后回来点「重新自检」");
      } catch (err) { toast(err.message, "err"); }
    });
    $("#scAccount").addEventListener("click", () => {
      scOpen(false);
      const b = document.querySelector('.nav-item[data-page="accounts"]');
      if (b) b.click();
    });
    $("#scRerun").addEventListener("click", () => {
      sessionStorage.removeItem("mclite.sc.done");
      runSelfCheck();
    });
  }

  function scOpen(open) {
    const m = $("#scMask");
    if (m) m.hidden = !open;
  }

  function scStep(icon, title, detail, cls) {
    return `<div class="sc-step ${cls || ""}">
      <span class="sc-ico">${icon}</span>
      <span class="sc-txt">${esc(title)}<small>${esc(detail || "")}</small></span>
    </div>`;
  }

  function scRenderSteps(d, res) {
    const storage = res ? !!res.storageOk : !!(d && d.storageOk);
    const runtime = res ? !!res.runtimeReady : !!(d && d.runtimeReady);
    const runtimePending = !!(res && res.runtimePending);
    const javaNeeded = res && res.javaMajor ? res.javaMajor
      : (d && d.java && d.java.needed ? d.java.needed : 21);
    const javaReady = res ? !!res.javaReady : !!(d && d.java && d.java.ready);
    const gameReady = res ? !!res.gameReady : !!(d && d.game && d.game.ready);
    const target = (res && res.targetVersion) || (d && d.targetVersion)
      || (d && d.game && d.game.latest) || "";
    const accounts = res && typeof res.accountCount === "number" ? res.accountCount
      : (d && typeof d.accountCount === "number" ? d.accountCount : 0);

    const html = [
      scStep(storage ? "✓" : "!", "存储权限",
        storage ? "已授权「所有文件访问」" : "未授权：游戏会装进应用私有目录，运行环境读不到",
        storage ? "ok" : "warn"),
      scStep(runtime ? "✓" : (runtimePending ? "…" : "!"), "手机运行环境",
        runtime ? "运行环境已安装" : "未检测到，请自行安装 Java 版运行环境",
        runtime ? "ok" : "warn"),
      scStep(javaReady ? "✓" : "!", "Java " + javaNeeded,
        javaReady ? "运行时已就绪" : "缺少 Java " + javaNeeded + "，自检会下载 Android 专用运行时",
        javaReady ? "ok" : "warn"),
      scStep(gameReady ? "✓" : "!", "Java 版游戏",
        gameReady ? (target || "已安装") + " 文件完整"
          : (target ? target + " 需要下载 / 补齐" : "还没有安装任何版本，自检会下载最新正式版"),
        gameReady ? "ok" : "warn"),
      scStep(accounts > 0 ? "✓" : "!", "账号",
        accounts > 0 ? "已保存 " + accounts + " 个账号" : "还没有账号，启动前请添加一个离线账号",
        accounts > 0 ? "ok" : "warn"),
    ];
    const box = $("#scSteps");
    if (box) box.innerHTML = html.join("");
  }

  function scSetLog(text) {
    const el = $("#scLog");
    if (el) el.textContent = text;
  }

  function scFinish(ok, error) {
    const res = scResult || {};
    const st = scState || {};
    const merged = {
      storageOk: res.storageOk !== undefined ? res.storageOk : st.storageOk,
      runtimeReady: res.runtimeReady !== undefined ? res.runtimeReady : st.runtimeReady,
      runtimePending: !!res.runtimePending,
      javaMajor: res.javaMajor || (st.java && st.java.needed) || 21,
      javaReady: res.javaReady !== undefined ? res.javaReady : !!(st.java && st.java.ready),
      gameReady: res.gameReady !== undefined ? res.gameReady : !!(st.game && st.game.ready),
      targetVersion: res.targetVersion || st.targetVersion
        || (st.game && st.game.latest) || "",
      accountCount: res.accountCount !== undefined ? res.accountCount
        : (st.accountCount || 0),
    };
    $("#scFill").style.width = ok ? "100%" : "0%";
    $("#scSub").textContent = ok ? "自检完成" : ("自检失败：" + (error || "未知错误"));
    scRenderSteps(st, merged);

    const notes = [];
    if (!merged.runtimeReady) {
      notes.push("没有检测到运行环境：本启动器不代下第三方运行环境；可先在设置页安装 Java 运行时。");
    }
    if (res.storageOk === false) {
      notes.push("还没有存储权限：点「去授权」打开「所有文件访问」，回来重新自检，"
        + "之后下载的游戏运行环境才能读到。");
    }
    if ((res.accountCount || 0) === 0) {
      notes.push("还没有账号：点「去账号」加一个离线账号（名字随便），启动游戏需要它。");
    }
    if (ok && !merged.javaReady) {
      notes.push("Java 运行时未就绪：可点「重新自检」重试，或到设置页手动安装。");
    }
    if (ok && !merged.gameReady) {
      notes.push("Java 版还没准备好：可点「重新自检」继续下载；网络不好时建议接 WiFi。");
    }
    if (ok && merged.gameReady) {
      notes.push(merged.runtimeReady
        ? "Java 版已就绪：" + (merged.targetVersion || "") + "，可以直接回首页启动。"
        : "Java 版文件已就绪，但还缺运行环境；装好运行环境后再启动。");
    }
    const note = $("#scNote");
    if (note) {
      const allGood = ok && merged.storageOk && merged.runtimeReady
        && merged.javaReady && merged.gameReady && (merged.accountCount || 0) > 0;
      note.innerHTML = notes.length
        ? `<div class="sc-note ${allGood ? "good" : ""}">${notes.map(esc).join("<br>")}</div>`
        : "";
    }

    scDone = ok && !res.runtimePending && merged.storageOk
      && merged.runtimeReady && merged.javaReady && merged.gameReady;
    const later = $("#scLater");
    if (later) later.textContent = scDone ? "刷新页面" : "后台继续";
    toast(ok ? ("自检完成：" + (res.summary || "")) : ("自检失败：" + (error || "")),
      ok ? "" : "err");
    refreshEnv(true);
  }

  async function watchSelf() {
    for (let i = 0; i < 3600; i++) {
      let d;
      try { d = await japi("/api/tasks"); } catch (err) { await sleep(900); continue; }
      const t = (d.tasks || []).find((x) => x.id === scTaskId);
      if (!t) { await sleep(800); continue; }
      const pct = Math.max(0, Math.min(100, t.percent || 0));
      $("#scFill").style.width = pct + "%";
      $("#scSub").textContent = (t.stage || "自检中")
        + (t.current ? " · " + String(t.current).slice(0, 46) : "") + " · " + Math.round(pct) + "%";
      const logs = (t.logs || []).slice(-12);
      scSetLog(logs.join("\n"));
      const logBox = $("#scLog");
      if (logBox) logBox.scrollTop = logBox.scrollHeight;
      if (t.status === "success") {
        scResult = t.result || {};
        scDone = true;
        scFinish(true, "");
        return;
      }
      if (t.status === "error" || t.status === "canceled") {
        scResult = t.result || {};
        scFinish(false, t.error || (t.status === "canceled" ? "已取消" : "未知错误"));
        return;
      }
      await sleep(800);
    }
    scFinish(false, "等待超时");
  }

  async function runSelfCheck() {
    scEnsure();
    scOpen(true);
    scResult = null;
    scDone = false;
    $("#scSub").textContent = "正在提交自检任务…";
    $("#scFill").style.width = "0%";
    $("#scNote").innerHTML = "";
    scSetLog("正在检查存储、运行环境、Java、游戏文件…");
    $("#scLater").textContent = "后台继续";
    try {
      const r = await japi("/api/mobile/selfcheck/run", { body: {} });
      scTaskId = r.task_id;
      await watchSelf();
    } catch (err) {
      scFinish(false, err.message);
    }
  }

  async function checkSelf(auto, forceOpen) {
    scEnsure();
    if (auto && sessionStorage.getItem("mclite.sc.done") === "1") return;
    let d;
    try {
      d = await japi("/api/mobile/selfcheck");
      scState = d;
    } catch (err) {
      if (forceOpen) toast("自检失败：" + err.message, "err");
      return;
    }
    if (forceOpen) {
      scOpen(true);
      scResult = null;
      scDone = false;
      scRenderSteps(d, null);
      $("#scFill").style.width = d.needRun ? "0%" : "100%";
      $("#scLater").textContent = "关闭";
      scSetLog(d.needRun ? "发现缺失项，开始自动补齐…" : "全部就绪，没有需要下载的东西。");
      $("#scSub").textContent = d.needRun ? "发现缺失项，准备自动补齐…" : "全部就绪";
      $("#scNote").innerHTML = "";
    }
    if (d.needRun) {
      // 先落标记再跑，避免自检下载过程中刷新页面又从头下一遍
      sessionStorage.setItem("mclite.sc.done", "1");
      await runSelfCheck();
    } else if (forceOpen) {
      toast("自检通过：没有需要下载的组件");
    }
  }

  // ---------------- 启动 ----------------

  buildCard();
  patchTexts();
  // 直达链接（?page=mods）时，PC 的 gotoPage 可能早于 loadStatus 完成，
  // 页面上会看到「无已安装版本」。等状态就绪后再点一次当前标签刷新数据。
  setTimeout(() => {
    const active = document.querySelector(".nav-item.active");
    if (active && location.search.indexOf("debug=1") < 0) active.click();
  }, 1400);
  document.querySelectorAll(".nav-item").forEach((b) => {
    b.addEventListener("click", () => {
      setTimeout(patchTexts, 80);
      if (b.dataset.page === "settings") {
        setTimeout(() => { buildMirrorPanel(); refreshMirrorStatus(); }, 100);
      }
    });
  });
  refreshEnv(false);
  // 打开 App 后自动自检：缺什么补什么（Java / 游戏 / 运行环境）。
  // 同一次会话只自动跑一次；弹窗里「重新自检」可以手动再来。
  setTimeout(() => checkSelf(true, false), 1600);
  setInterval(() => { if (!$("#page-home").classList.contains("active")) return; refreshEnv(false); }, 5000);
  setInterval(() => { if (envCache) patchHints(envCache); }, 2200);

  // PC 版基岩版页在「没装」时会写「可用下方按钮一键下载安装」，
  // 但手机上我们隐藏了 winget 按钮，改成指去应用商店。
  setInterval(() => {
    const s = $("#bedrockState");
    if (s && /可用下方按钮/.test(s.textContent)) {
      s.textContent = "未检测到基岩版，请用下方商店链接安装";
    }
  }, 1500);

  // PC 的「用 Java 版加入」是给启动命令加 --server；安卓上命令交给运行环境，
  // 没法把参数塞进去。这里至少把地址复制好，并提示去运行环境里添加。
  document.addEventListener("click", (e) => {
    const b = e.target.closest("#btnMpJoin");
    if (!b) return;
    const addr = ($("#mpJoinAddr").value || "").trim();
    if (!addr) return;
    try {
      if (typeof Android !== "undefined" && Android.copyText) Android.copyText(addr);
      else if (navigator.clipboard) navigator.clipboard.writeText(addr);
    } catch (err) { /* 复制失败不影响拉起运行环境 */ }
    toast("地址已复制。运行环境打开后到「多人游戏 → 添加服务器」粘贴地址");
  }, true);

  // 转换器产物：<a download> 在 WebView 里可能被当成页面打开。
  // 这里走原生桥下载到应用的下载目录，再提示路径。
  let dlSeq = 0;
  const dlPending = {};
  window.__mcliteResolve = (id, ok, payload) => {
    const p = dlPending[id];
    if (!p) return;
    delete dlPending[id];
    ok ? p.resolve(payload) : p.reject(new Error(payload || "下载失败"));
  };

  function nativeDownload(url, name) {
    return new Promise((resolve, reject) => {
      if (typeof Android === "undefined" || !Android.download) {
        return reject(new Error("请在 MCLite 应用里使用"));
      }
      const id = --dlSeq;
      dlPending[id] = { resolve, reject };
      try {
        Android.download(url, name, id);
      } catch (err) {
        delete dlPending[id];
        reject(err);
      }
    });
  }

  document.addEventListener("click", async (e) => {
    const a = e.target.closest('a[href^="/api/convert/download"]');
    if (!a) return;
    e.preventDefault();
    const href = a.getAttribute("href");
    toast("开始下载转换结果…");
    try {
      const path = await nativeDownload(location.origin + href, "MCLite-convert.zip");
      toast("已保存：" + path);
    } catch (err) {
      toast("下载失败：" + err.message, "err");
    }
  }, true);

  // 页面切回首页时刷一次
  document.querySelectorAll('.nav-item[data-page="home"]').forEach((b) => {
    b.addEventListener("click", () => setTimeout(() => refreshEnv(false), 120));
  });

  // 设置页的自建镜像面板（直接打开 ?page=settings 时也建出来）
  setTimeout(() => { buildMirrorPanel(); refreshMirrorStatus(); }, 600);
})();
