package com.example.web

internal object WebDashboardHtml {
  fun buildPageHtml(port: Int): String = """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1" />
<title>Archive Watcher · ADB Mirror</title>
<style>
  :root {
    --bg: #0f1318;
    --surface: #171c24;
    --surface-2: #1f2631;
    --border: #2b3443;
    --text: #eef2f7;
    --muted: #98a4b7;
    --primary: #7ab3ff;
    --primary-bg: rgba(122, 179, 255, 0.14);
    --green: #4fd18b;
    --green-bg: rgba(79, 209, 139, 0.14);
    --amber: #f5b95b;
    --amber-bg: rgba(245, 185, 91, 0.15);
    --red: #f27474;
    --red-bg: rgba(242, 116, 116, 0.15);
    --radius: 14px;
    --mono: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  }
  @media (prefers-color-scheme: light) {
    :root {
      --bg: #f4f6fa;
      --surface: #ffffff;
      --surface-2: #eef2f8;
      --border: #d7dfec;
      --text: #161d29;
      --muted: #5a6678;
      --primary: #1a66cc;
      --primary-bg: rgba(26, 102, 204, 0.1);
      --green: #14804a;
      --green-bg: rgba(20, 128, 74, 0.1);
      --amber: #a86400;
      --amber-bg: rgba(168, 100, 0, 0.11);
      --red: #c53434;
      --red-bg: rgba(197, 52, 52, 0.1);
    }
  }
  * { box-sizing: border-box; }
  body {
    margin: 0;
    font-family: system-ui, -apple-system, Segoe UI, Roboto, sans-serif;
    background: var(--bg);
    color: var(--text);
    line-height: 1.45;
  }
  .wrap { max-width: 1120px; margin: 0 auto; padding: 20px 18px 40px; }
  .topbar {
    display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between;
    gap: 14px; padding: 18px 20px; border-radius: var(--radius);
    background: var(--surface); border: 1px solid var(--border); margin-bottom: 16px;
  }
  .brand h1 { margin: 0; font-size: 1.28rem; font-weight: 700; display: flex; align-items: center; gap: 10px; }
  .sub { color: var(--muted); font-size: 0.86rem; margin-top: 4px; }
  .pill {
    display: inline-flex; align-items: center; gap: 6px; padding: 3px 10px;
    border-radius: 999px; font-size: 0.74rem; font-weight: 600;
    background: var(--surface-2); border: 1px solid var(--border); color: var(--muted);
  }
  .pill.ok { color: var(--green); background: var(--green-bg); border-color: transparent; }
  .pill.active { color: var(--primary); background: var(--primary-bg); border-color: transparent; }
  .pill.warn { color: var(--amber); background: var(--amber-bg); border-color: transparent; }
  .pill.err { color: var(--red); background: var(--red-bg); border-color: transparent; }
  .actions { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
  button, select, input {
    font: inherit; color: var(--text); border-radius: 10px;
    border: 1px solid var(--border); background: var(--surface-2);
  }
  button {
    cursor: pointer; padding: 8px 14px; font-size: 0.86rem; font-weight: 600;
    transition: transform 0.06s ease, opacity 0.15s ease, background 0.15s ease;
  }
  button:hover { opacity: 0.92; }
  button:active { transform: translateY(1px); }
  button.primary { background: var(--primary); color: #fff; border-color: transparent; }
  button.tonal { background: var(--primary-bg); color: var(--primary); border-color: transparent; }
  button.danger { background: var(--red-bg); color: var(--red); border-color: transparent; }
  button:disabled { opacity: 0.45; cursor: not-allowed; }
  input[type="text"] { padding: 8px 12px; min-width: 220px; font-size: 0.88rem; }
  select { padding: 6px 10px; font-size: 0.82rem; }
  .stats {
    display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
    gap: 10px; margin-bottom: 16px;
  }
  .stat {
    background: var(--surface); border: 1px solid var(--border);
    border-radius: var(--radius); padding: 12px 14px;
  }
  .stat .label { font-size: 0.76rem; color: var(--muted); text-transform: uppercase; letter-spacing: 0.04em; }
  .stat .val { font-size: 1.4rem; font-weight: 700; margin-top: 2px; }
  .grid { display: grid; grid-template-columns: 1.45fr 1fr; gap: 16px; }
  @media (max-width: 860px) { .grid { grid-template-columns: 1fr; } }
  .card {
    background: var(--surface); border: 1px solid var(--border);
    border-radius: var(--radius); padding: 16px; margin-bottom: 16px;
  }
  .card-head {
    display: flex; justify-content: space-between; align-items: center;
    gap: 10px; margin-bottom: 12px; flex-wrap: wrap;
  }
  .card-head h2 { margin: 0; font-size: 1.02rem; }
  .toggles { display: grid; grid-template-columns: repeat(auto-fit, minmax(210px, 1fr)); gap: 10px; }
  .toggle-row {
    display: flex; align-items: center; justify-content: space-between; gap: 10px;
    padding: 10px 12px; border-radius: 10px; background: var(--surface-2);
  }
  .toggle-row span { font-size: 0.86rem; font-weight: 500; }
  .list { display: flex; flex-direction: column; gap: 10px; }
  .item {
    border: 1px solid var(--border); border-radius: 12px; padding: 12px 14px;
    background: var(--surface-2); display: flex; flex-direction: column; gap: 8px;
  }
  .item-top { display: flex; justify-content: space-between; align-items: flex-start; gap: 10px; flex-wrap: wrap; }
  .item-title { font-weight: 650; font-size: 0.94rem; word-break: break-word; }
  .item-detail { font-size: 0.82rem; color: var(--muted); word-break: break-word; }
  .item-actions { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
  .bar-bg { height: 6px; border-radius: 999px; background: var(--border); overflow: hidden; }
  .bar-fill { height: 100%; background: var(--primary); transition: width 0.25s ease; }
  .empty { color: var(--muted); font-size: 0.88rem; padding: 12px 4px; text-align: center; }
  .mono { font-family: var(--mono); font-size: 0.8rem; }
  .toast {
    position: fixed; right: 20px; bottom: 20px; max-width: 360px;
    padding: 11px 16px; border-radius: 10px; background: var(--text); color: var(--bg);
    font-size: 0.86rem; font-weight: 600; box-shadow: 0 10px 26px rgba(0,0,0,0.3);
    opacity: 0; pointer-events: none; transition: opacity 0.2s ease;
  }
  .toast.show { opacity: 1; }
  .add-form { display: flex; gap: 8px; flex-wrap: wrap; margin-bottom: 12px; }
</style>
</head>
<body>
<div class="wrap">
  <div class="topbar">
    <div class="brand">
      <h1>Archive Watcher <span id="connPill" class="pill ok">ADB Connected · :$port</span></h1>
      <div id="summaryLine" class="sub">Connecting to phone…</div>
    </div>
    <div class="actions">
      <a href="/api/shortcut?os=win" download="ArchiveWatcher.bat" style="text-decoration:none;"><button type="button" class="tonal" title="Download Windows one-click launcher">Win Shortcut</button></a>
      <a href="/api/shortcut?os=mac" download="ArchiveWatcher.command" style="text-decoration:none;"><button type="button" class="tonal" title="Download macOS one-click launcher">Mac Shortcut</button></a>
      <a href="/api/shortcut?os=linux" download="ArchiveWatcher.sh" style="text-decoration:none;"><button type="button" class="tonal" title="Download Linux one-click launcher">Linux Shortcut</button></a>
      <button id="syncBtn" class="primary">Sync Now</button>
      <button id="sweepBtn" class="tonal">Sweep Downloads</button>
      <button id="cleanBtn" class="tonal">Clean Stale</button>
    </div>
  </div>

  <div class="stats">
    <div class="stat"><div class="label">Tracked Repos</div><div id="statRepos" class="val">0</div></div>
    <div class="stat"><div class="label">Active Builds</div><div id="statActive" class="val">0</div></div>
    <div class="stat"><div class="label">Ready to Install</div><div id="statReady" class="val">0</div></div>
    <div class="stat"><div class="label">Export Queue</div><div id="statQueue" class="val">0</div></div>
  </div>

  <div class="card">
    <div class="card-head">
      <h2>Automation Controls</h2>
      <div class="actions">
        <label class="sub" for="pollSelect">Check interval:</label>
        <select id="pollSelect">
          <option value="15">15s</option>
          <option value="30">30s</option>
          <option value="60">1m</option>
          <option value="300">5m</option>
        </select>
      </div>
    </div>
    <div class="toggles" id="togglesGrid"></div>
  </div>

  <div class="grid">
    <div>
      <div class="card">
        <div class="card-head">
          <h2>Tracked GitHub Builds</h2>
          <span id="lastUpdated" class="sub mono"></span>
        </div>
        <form id="addRepoForm" class="add-form">
          <input id="repoInput" type="text" placeholder="owner/repo or GitHub URL" autocomplete="off" />
          <button type="submit" class="tonal">Add Repo</button>
        </form>
        <div id="reposList" class="list"></div>
      </div>
    </div>

    <div>
      <div class="card">
        <div class="card-head">
          <h2>Termux &amp; Export Pipeline</h2>
          <span id="pipelineBadge" class="pill">Checking…</span>
        </div>
        <div id="pipelineMeta" class="sub" style="margin-bottom: 10px;"></div>
        <div id="termuxList" class="list"></div>
      </div>

      <div class="card">
        <div class="card-head">
          <h2>Recent Build Activity</h2>
          <button id="clearActivityBtn" class="danger">Clear</button>
        </div>
        <div id="activityList" class="list"></div>
      </div>
    </div>
  </div>
</div>

<div id="toast" class="toast"></div>

<script>
const toastEl = document.getElementById('toast');
let toastTimer = null;
function showToast(msg) {
  if (!msg) return;
  toastEl.textContent = msg;
  toastEl.classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => toastEl.classList.remove('show'), 3200);
}

async function postAction(path, body) {
  try {
    const res = await fetch(path, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body || {})
    });
    const data = await res.json().catch(() => ({ ok: res.ok }));
    if (!res.ok || data.ok === false) {
      showToast(data.message || 'Action failed');
    } else if (data.message) {
      showToast(data.message);
    }
    await refreshState();
  } catch (err) {
    showToast('Phone unreachable via ADB');
  }
}

function el(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined && text !== null) node.textContent = String(text);
  return node;
}

function stageClass(stage) {
  switch (stage) {
    case 'installed': return 'pill ok';
    case 'downloading':
    case 'building':
    case 'queued': return 'pill active';
    case 'staged':
    case 'ready': return 'pill warn';
    case 'failed': return 'pill err';
    default: return 'pill';
  }
}

function fmtTime(ms) {
  if (!ms) return '';
  try { return new Date(ms).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', second: '2-digit' }); }
  catch (_) { return ''; }
}

function renderToggles(state) {
  const grid = document.getElementById('togglesGrid');
  grid.replaceChildren();
  const cfg = state.config || {};
  const pipe = state.autoPipeline || {};
  const items = [
    { label: 'Auto Pipeline (.zip)', on: !!pipe.enabled, action: '/api/actions/toggle-auto-pipeline' },
    { label: 'Auto-Watch', on: !!cfg.autoWatchEnabled, action: '/api/actions/toggle-auto-watch' },
    { label: 'Auto-Download', on: !!cfg.autoDownloadEnabled, action: '/api/actions/toggle-auto-download' },
    { label: 'Auto-Install', on: !!cfg.autoInstallEnabled, action: '/api/actions/toggle-auto-install' },
    { label: 'Confirm Install', on: !!cfg.confirmBeforeInstall, action: '/api/actions/toggle-confirm-install' },
    { label: 'Notifications', on: !!cfg.notificationsEnabled, action: '/api/actions/toggle-notifications' }
  ];
  for (const item of items) {
    const row = el('div', 'toggle-row');
    row.appendChild(el('span', '', item.label));
    const btn = el('button', item.on ? 'tonal' : '', item.on ? 'ON' : 'OFF');
    btn.addEventListener('click', () => postAction(item.action, { enabled: !item.on }));
    row.appendChild(btn);
    grid.appendChild(row);
  }
  const pollSel = document.getElementById('pollSelect');
  if (cfg.pollIntervalSeconds) pollSel.value = String(cfg.pollIntervalSeconds);
}

function renderRepos(state) {
  const list = document.getElementById('reposList');
  list.replaceChildren();
  const repos = (state.snapshot && state.snapshot.repos) || [];
  const variantPrefs = (state.config && state.config.repoVariantPrefs) || {};
  if (!repos.length) {
    list.appendChild(el('div', 'empty', 'No repositories tracked yet. Add one above or from the phone app.'));
    return;
  }
  for (const repo of repos) {
    const card = el('div', 'item');
    const top = el('div', 'item-top');
    const left = el('div');
    left.appendChild(el('div', 'item-title', repo.repoSlug));
    const metaParts = [];
    if (repo.runNumber > 0) metaParts.push('#' + repo.runNumber);
    if (repo.branch) metaParts.push(repo.branch);
    if (repo.apkVersionName) metaParts.push('v' + repo.apkVersionName);
    if (repo.detailText) metaParts.push(repo.detailText);
    left.appendChild(el('div', 'item-detail', metaParts.join(' · ')));
    top.appendChild(left);
    top.appendChild(el('span', stageClass(repo.stage), (repo.stage || 'idle').toUpperCase()));
    card.appendChild(top);

    if (repo.stage === 'downloading' || repo.stage === 'building') {
      const barBg = el('div', 'bar-bg');
      const barFill = el('div', 'bar-fill');
      barFill.style.width = Math.max(5, Math.min(100, repo.progressPercent || 10)) + '%';
      barBg.appendChild(barFill);
      card.appendChild(barBg);
    }

    const actions = el('div', 'item-actions');
    const sel = el('select');
    for (const [val, lbl] of [['', 'Auto variant'], ['debug', 'Debug'], ['release', 'Release']]) {
      const opt = el('option', '', lbl);
      opt.value = val;
      sel.appendChild(opt);
    }
    sel.value = variantPrefs[repo.repoSlug.toLowerCase()] || '';
    sel.addEventListener('change', () => postAction('/api/actions/repo-variant', { slug: repo.repoSlug, variant: sel.value }));
    actions.appendChild(sel);

    if (repo.stage === 'downloading' || repo.stage === 'building' || repo.stage === 'queued') {
      const cancelBtn = el('button', 'danger', 'Cancel');
      cancelBtn.addEventListener('click', () => postAction('/api/actions/cancel', { slug: repo.repoSlug }));
      actions.appendChild(cancelBtn);
    }
    if (repo.stage === 'ready' && repo.downloadUrl) {
      const dlBtn = el('button', 'tonal', 'Download');
      dlBtn.addEventListener('click', () => postAction('/api/actions/download', { slug: repo.repoSlug }));
      actions.appendChild(dlBtn);
    }
    if (repo.stagedApkPath && !repo.isEffectivelyInstalled) {
      const instBtn = el('button', 'primary', 'Install on Phone');
      instBtn.addEventListener('click', () => postAction('/api/actions/install', { slug: repo.repoSlug, apkPath: repo.stagedApkPath }));
      actions.appendChild(instBtn);
    }
    const rmBtn = el('button', 'danger', 'Remove');
    rmBtn.addEventListener('click', () => postAction('/api/actions/remove-repo', { slug: repo.repoSlug }));
    actions.appendChild(rmBtn);

    card.appendChild(actions);
    list.appendChild(card);
  }
}

function renderTermux(state) {
  const pipe = state.autoPipeline || {};
  const termux = state.termux || {};
  const badge = document.getElementById('pipelineBadge');
  badge.className = pipe.enabled ? (pipe.isPipelineReady ? 'pill ok' : 'pill warn') : 'pill';
  badge.textContent = !pipe.enabled ? 'PAUSED' : (pipe.isPipelineReady ? 'READY' : 'SETUP NEEDED');
  document.getElementById('pipelineMeta').textContent =
    (pipe.folderLabel ? 'Folder: ' + pipe.folderLabel + ' · ' : '') +
    (termux.installed ? (termux.hasPermission ? 'Termux ready' : 'Grant Termux permission on phone') : 'Termux not detected');

  const list = document.getElementById('termuxList');
  list.replaceChildren();
  const jobs = termux.recentJobs || [];
  if (!jobs.length) {
    list.appendChild(el('div', 'empty', 'No recent local Termux .zip builds.'));
    return;
  }
  for (const job of jobs) {
    const item = el('div', 'item');
    const top = el('div', 'item-top');
    const left = el('div');
    left.appendChild(el('div', 'item-title', job.projectName || job.zipName || 'Build'));
    left.appendChild(el('div', 'item-detail', (job.statusText || '') + (job.triggeredAtMs ? ' · ' + fmtTime(job.triggeredAtMs) : '')));
    top.appendChild(left);
    const jobActions = el('div', 'item-actions');
    const st = (job.statusText || '').toLowerCase();
    const isStoppedOrDone = !!job.builtApkPath ||
      st.startsWith('finished') ||
      st.startsWith('built') ||
      st.startsWith('installed') ||
      st.startsWith('failed') ||
      st.startsWith('error') ||
      st.startsWith('cancelled') ||
      st.startsWith('cleaned') ||
      st.includes('apk ready');
    if (job.builtApkPath) {
      const inst = el('button', 'primary', 'Install');
      inst.addEventListener('click', () => postAction('/api/actions/install', { slug: job.projectName, apkPath: job.builtApkPath }));
      jobActions.appendChild(inst);
    }
    if (!isStoppedOrDone) {
      const cancelJobBtn = el('button', 'danger', 'Cancel');
      cancelJobBtn.addEventListener('click', () => postAction('/api/actions/cancel-termux', { clearQueue: false }));
      jobActions.appendChild(cancelJobBtn);
    } else if (job.id) {
      const delJobBtn = el('button', 'danger', 'Delete');
      delJobBtn.addEventListener('click', () => postAction('/api/actions/clear-termux-job', { jobId: job.id }));
      jobActions.appendChild(delJobBtn);
    }
    top.appendChild(jobActions);
    item.appendChild(top);
    list.appendChild(item);
  }
}

function renderActivities(state) {
  const list = document.getElementById('activityList');
  list.replaceChildren();
  const items = state.activities || [];
  if (!items.length) {
    list.appendChild(el('div', 'empty', 'No recent build or install events.'));
    return;
  }
  for (const a of items.slice(0, 12)) {
    const item = el('div', 'item');
    const top = el('div', 'item-top');
    const left = el('div');
    left.appendChild(el('div', 'item-title', a.title));
    left.appendChild(el('div', 'item-detail', [a.detail, fmtTime(a.timestampMs)].filter(Boolean).join(' · ')));
    top.appendChild(left);
    top.appendChild(el('span', 'pill', a.typeLabel || a.type));
    item.appendChild(top);
    list.appendChild(item);
  }
}

async function refreshState() {
  const conn = document.getElementById('connPill');
  try {
    const res = await fetch('/api/state', { cache: 'no-store' });
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const state = await res.json();
    conn.className = 'pill ok';
    conn.textContent = 'ADB Connected · :' + (state.serverPort || $port);

    const snap = state.snapshot || {};
    const termux = state.termux || {};
    document.getElementById('summaryLine').textContent =
      (snap.summaryText || 'Ready') + (state.monitorRunning ? ' · Auto-watch active' : '');
    document.getElementById('statRepos').textContent = String((snap.repos || []).length);
    document.getElementById('statActive').textContent = String(snap.activeCount || 0);
    document.getElementById('statReady').textContent = String(snap.readyToInstallCount || 0);
    document.getElementById('statQueue').textContent = String(termux.queuedCount || 0);
    document.getElementById('lastUpdated').textContent = 'Updated ' + fmtTime(Date.now());
    document.getElementById('syncBtn').disabled = !!snap.isSyncing;
    document.getElementById('syncBtn').textContent = snap.isSyncing ? 'Syncing…' : 'Sync Now';

    renderToggles(state);
    renderRepos(state);
    renderTermux(state);
    renderActivities(state);
  } catch (err) {
    conn.className = 'pill err';
    conn.textContent = 'Disconnected';
    document.getElementById('summaryLine').textContent = 'Waiting for phone server on localhost:$port…';
  }
}

document.getElementById('syncBtn').addEventListener('click', () => postAction('/api/actions/sync'));
document.getElementById('sweepBtn').addEventListener('click', () => postAction('/api/actions/export-sweep'));
document.getElementById('cleanBtn').addEventListener('click', () => postAction('/api/actions/clean-artificial-zips'));
document.getElementById('clearActivityBtn').addEventListener('click', () => postAction('/api/actions/clear-activity'));
document.getElementById('pollSelect').addEventListener('change', (e) => {
  postAction('/api/actions/set-poll-interval', { seconds: Number(e.target.value) });
});
document.getElementById('addRepoForm').addEventListener('submit', (e) => {
  e.preventDefault();
  const input = document.getElementById('repoInput');
  const val = input.value.trim();
  if (!val) return;
  input.value = '';
  postAction('/api/actions/add-repo', { slug: val });
});

refreshState();
setInterval(refreshState, 2500);
</script>
</body>
</html>"""
}
