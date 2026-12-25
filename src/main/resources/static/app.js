const app = document.querySelector("#app");
const toast = document.querySelector("#toast");
const TOKEN_KEY = "orbit.scheduler.token";
const USER_KEY = "orbit.scheduler.user";

const state = {
  token: sessionStorage.getItem(TOKEN_KEY),
  user: JSON.parse(sessionStorage.getItem(USER_KEY) || "null"),
  jobs: [],
  workers: [],
  statuses: {},
  metrics: null,
  activeView: "overview",
  search: "",
  toastTimer: null
};

function escapeHtml(value) {
  return String(value ?? "").replace(/[&<>"']/g, character => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;"
  })[character]);
}

function formatDate(value) {
  if (!value) return "—";
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? escapeHtml(value) : date.toLocaleString();
}

function formatScheduledDate(value) {
  if (!value) return "—";
  const date = new Date(`${value}Z`);
  return Number.isNaN(date.getTime()) ? escapeHtml(value) : date.toLocaleString();
}

function titleCase(value) {
  return String(value || "").replaceAll("_", " ").toLowerCase().replace(/\b\w/g, letter => letter.toUpperCase());
}

function showToast(message, bad = false) {
  toast.textContent = message;
  toast.classList.toggle("bad", bad);
  toast.classList.add("show");
  clearTimeout(state.toastTimer);
  state.toastTimer = setTimeout(() => toast.classList.remove("show"), 3300);
}

async function api(path, options = {}) {
  const headers = new Headers(options.headers || {});
  if (state.token) headers.set("Authorization", `Bearer ${state.token}`);
  if (options.body && !(options.body instanceof FormData)) headers.set("Content-Type", "application/json");
  let response;
  try {
    response = await fetch(path, { ...options, headers });
  } catch {
    throw new Error("Cannot reach the scheduler API. Check that the backend is running.");
  }
  const text = await response.text();
  let result = text;
  if (text) {
    try { result = JSON.parse(text); } catch { /* Plain-text API responses are supported. */ }
  }
  if (response.status === 401 && state.token) {
    logout(false);
    throw new Error("Your session expired. Please sign in again.");
  }
  if (!response.ok) {
    const message = typeof result === "string" ? result : Object.values(result || {}).join(" ");
    throw new Error(message || `Request failed (${response.status}).`);
  }
  return result;
}

function saveSession(data) {
  state.token = data.accessToken;
  state.user = { username: data.username, role: data.role };
  sessionStorage.setItem(TOKEN_KEY, state.token);
  sessionStorage.setItem(USER_KEY, JSON.stringify(state.user));
}

function logout(showMessage = true) {
  state.token = null;
  state.user = null;
  sessionStorage.removeItem(TOKEN_KEY);
  sessionStorage.removeItem(USER_KEY);
  renderAuth();
  if (showMessage) showToast("Signed out.");
}

function brand() {
  return '<div class="brand"><span class="brand-mark">◈</span><span>orbit<span style="color:var(--green)">.</span></span></div>';
}

function renderAuth(register = false, error = "") {
  app.innerHTML = `
    <main class="auth-wrap">
      <section class="auth-card">
        ${brand()}
        <div class="eyebrow">Distributed job scheduler</div>
        <h1>${register ? "Create your account" : "Welcome back"}</h1>
        <p class="subhead">${register ? "Sign up to schedule and monitor jobs." : "Sign in to your scheduler workspace."}</p>
        <form id="auth-form">
          <label class="field">Username
            <input class="input" name="username" autocomplete="username" minlength="3" maxlength="50" required>
          </label>
          <label class="field">Password
            <input class="input" name="password" type="password" autocomplete="${register ? "new-password" : "current-password"}" minlength="6" maxlength="100" required>
          </label>
          <div class="auth-error">${escapeHtml(error)}</div>
          <button class="button primary" type="submit" style="width:100%;margin-top:5px">${register ? "Create account" : "Sign in"}</button>
        </form>
        <p class="auth-switch">${register ? "Already have an account?" : "New to Orbit?"}
          <button class="text-button" id="auth-toggle">${register ? "Sign in" : "Create account"}</button>
        </p>
      </section>
    </main>`;

  document.querySelector("#auth-toggle").addEventListener("click", () => renderAuth(!register));
  document.querySelector("#auth-form").addEventListener("submit", async event => {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    const credentials = { username: form.get("username").trim(), password: form.get("password") };
    const submit = event.currentTarget.querySelector("button[type=submit]");
    submit.disabled = true;
    try {
      if (register) await api("/auth/register", { method: "POST", body: JSON.stringify(credentials) });
      const session = await api("/auth/login", { method: "POST", body: JSON.stringify(credentials) });
      saveSession(session);
      state.activeView = "overview";
      await refresh();
      showToast(register ? "Account created. Welcome to Orbit." : "Signed in.");
    } catch (error) {
      document.querySelector(".auth-error").textContent = error.message;
      submit.disabled = false;
    }
  });
}

function statusPill(status) {
  const key = String(status || "unknown").toLowerCase();
  return `<span class="status-pill status-${escapeHtml(key)}">${escapeHtml(titleCase(status))}</span>`;
}

function priorityPill(priority) {
  const key = String(priority || "").toLowerCase();
  return `<span class="priority-pill priority-${escapeHtml(key)}">${escapeHtml(titleCase(priority))}</span>`;
}

function jobRows(jobs) {
  if (!jobs.length) return '<tr><td class="empty" colspan="6">No jobs yet. Create one to start scheduling work.</td></tr>';
  return jobs.map(job => `
    <tr>
      <td><div class="job-name" title="${escapeHtml(job.name)}">${escapeHtml(job.name)}</div><div class="mono">#${escapeHtml(job.id)} · ${escapeHtml(job.type)}</div></td>
      <td>${statusPill(job.status)}</td>
      <td>${priorityPill(job.priority)}</td>
      <td class="mono">${formatScheduledDate(job.scheduledAt)}</td>
      <td class="mono">${escapeHtml(job.ownerUsername || state.user?.username || "—")}</td>
      <td><button class="button small" data-action="details" data-id="${escapeHtml(job.id)}">Details</button></td>
    </tr>`).join("");
}

function currentJobs() {
  const query = state.search.trim().toLowerCase();
  return state.jobs.filter(job => !query || [job.name, job.status, job.priority, job.type, job.ownerUsername]
    .some(value => String(value || "").toLowerCase().includes(query)));
}

function renderOverview() {
  const metrics = state.metrics || {};
  const successRate = Number(metrics.successRate || 0);
  const statuses = state.statuses || {};
  const workers = state.workers || [];
  const activeWorkers = workers.filter(worker => worker.status === "ACTIVE").length;
  const queueTotal = Number(metrics.highPriorityQueueLength || 0) + Number(metrics.mediumPriorityQueueLength || 0) + Number(metrics.lowPriorityQueueLength || 0);
  return `
    <div class="stats">
      <article class="stat-card"><div class="stat-head"><span>Total jobs</span><span>◷</span></div><div class="stat-value">${escapeHtml(metrics.totalJobs ?? state.jobs.length)}</div><div class="stat-note">Scheduled in this workspace</div></article>
      <article class="stat-card"><div class="stat-head"><span>Running now</span><span style="color:var(--blue)">◉</span></div><div class="stat-value">${escapeHtml(metrics.runningJobs ?? statuses.RUNNING ?? 0)}</div><div class="stat-note">Active executions</div></article>
      <article class="stat-card"><div class="stat-head"><span>Success rate</span><span style="color:var(--green)">↗</span></div><div class="stat-value">${successRate.toFixed(1)}<small style="font-size:15px">%</small></div><div class="stat-note">Across completed attempts</div></article>
      <article class="stat-card"><div class="stat-head"><span>Queue depth</span><span style="color:var(--amber)">≋</span></div><div class="stat-value">${queueTotal}</div><div class="stat-note">${activeWorkers} active worker${activeWorkers === 1 ? "" : "s"}</div></article>
    </div>
    <div class="grid">
      <section class="panel">
        <header class="panel-header"><div><h2>Recent jobs</h2><p>Latest scheduled work and current status</p></div><button class="button small" data-view="jobs">All jobs ↗</button></header>
        <div class="table-wrap"><table><thead><tr><th>Job</th><th>Status</th><th>Priority</th><th>Next run</th><th>Owner</th><th></th></tr></thead><tbody>${jobRows([...state.jobs].sort((a,b) => new Date(b.createdAt || 0) - new Date(a.createdAt || 0)).slice(0, 6))}</tbody></table></div>
      </section>
      <div>
        <section class="panel">
          <header class="panel-header"><div><h2>Queue overview</h2><p>Waiting jobs by priority</p></div><span class="mono">${queueTotal} queued</span></header>
          <div class="panel-body">
            ${[
              ["High priority", metrics.highPriorityQueueLength || 0, "var(--red)"],
              ["Medium priority", metrics.mediumPriorityQueueLength || 0, "var(--amber)"],
              ["Low priority", metrics.lowPriorityQueueLength || 0, "var(--green)"]
            ].map(([label, count, color]) => `<div class="list-row"><span class="list-label">${label}</span><span class="list-number">${escapeHtml(count)}</span></div><div class="metric-track"><div class="metric-fill" style="width:${queueTotal ? Math.min(100, Number(count) / queueTotal * 100) : 0}%;background:${color}"></div></div>`).join("")}
          </div>
        </section>
        <section class="panel workers">
          <header class="panel-header"><div><h2>Workers</h2><p>Latest heartbeat registry</p></div><span class="mono">${activeWorkers} online</span></header>
          <div class="panel-body">${workers.length ? workers.slice(0, 4).map(worker => `<div class="list-row"><span class="worker-id" title="${escapeHtml(worker.id)}">${escapeHtml(worker.id)}</span>${statusPill(worker.status)}</div>`).join("") : '<div class="empty">No worker heartbeats yet.</div>'}</div>
        </section>
      </div>
    </div>
    <p class="note">Worker execution is currently a built-in demo handler. Jobs with “fail” or “timeout” in the name can be used to see retry and timeout behavior.</p>`;
}

function renderJobs() {
  return `
    <section class="panel">
      <header class="panel-header"><div><h2>All jobs</h2><p>${state.jobs.length} job${state.jobs.length === 1 ? "" : "s"} visible to your account</p></div><button class="button primary" data-action="new-job">＋ New job</button></header>
      <div class="filters"><input class="input" id="job-search" type="search" placeholder="Search jobs, status, or priority…" value="${escapeHtml(state.search)}"><button class="button" data-action="refresh">Refresh</button></div>
      <div class="table-wrap"><table><thead><tr><th>Job</th><th>Status</th><th>Priority</th><th>Next run</th><th>Owner</th><th></th></tr></thead><tbody>${jobRows(currentJobs())}</tbody></table></div>
    </section>
    <p class="note">Recurring schedules use Spring’s six-field cron format, for example <span class="mono">0 0 12 * * *</span> for noon every day.</p>`;
}

function renderWorkers() {
  return `<section class="panel">
    <header class="panel-header"><div><h2>Worker nodes</h2><p>Registered workers and their latest heartbeat</p></div><button class="button" data-action="refresh">Refresh</button></header>
    <div class="table-wrap"><table><thead><tr><th>Worker ID</th><th>Status</th><th>Last heartbeat</th><th>Registered</th></tr></thead><tbody>
      ${state.workers.length ? state.workers.map(worker => `<tr><td class="worker-id">${escapeHtml(worker.id)}</td><td>${statusPill(worker.status)}</td><td class="mono">${formatDate(worker.lastHeartbeat)}</td><td class="mono">${formatDate(worker.createdAt)}</td></tr>`).join("") : '<tr><td class="empty" colspan="4">No workers have registered yet.</td></tr>'}
    </tbody></table></div>
  </section>`;
}

function renderFailed() {
  return `<section class="panel">
    <header class="panel-header"><div><h2>Failed executions</h2><p>Failed attempts available to review</p></div><button class="button" data-action="refresh">Refresh</button></header>
    <div class="table-wrap"><table><thead><tr><th>Execution</th><th>Job ID</th><th>Attempt</th><th>Worker</th><th>Failed at</th><th>Error</th></tr></thead><tbody>
      ${state.failed?.length ? state.failed.map(execution => `<tr><td class="mono">#${escapeHtml(execution.id)}</td><td class="mono">#${escapeHtml(execution.jobId)}</td><td>${escapeHtml(execution.attemptNumber)}</td><td class="worker-id">${escapeHtml(execution.workerId)}</td><td class="mono">${formatDate(execution.completedAt)}</td><td title="${escapeHtml(execution.errorMessage)}">${escapeHtml(execution.errorMessage || "—").slice(0, 75)}</td></tr>`).join("") : '<tr><td class="empty" colspan="6">No failed executions found.</td></tr>'}
    </tbody></table></div>
  </section>`;
}

function render() {
  if (!state.token || !state.user) {
    renderAuth();
    return;
  }
  const view = state.activeView;
  const titles = {
    overview: ["Overview", "A live look at your distributed workload."],
    jobs: ["Jobs", "Create, inspect, and manage scheduled work."],
    workers: ["Workers", "Monitor worker availability and heartbeats."],
    failed: ["Failed runs", "Review execution errors and retry history."]
  };
  app.innerHTML = `
    <div class="shell">
      <aside class="sidebar">
        ${brand()}
        <div class="nav-caption">Workspace</div>
        <button class="nav-link ${view === "overview" ? "active" : ""}" data-view="overview"><span class="nav-icon">⌂</span>Overview</button>
        <button class="nav-link ${view === "jobs" ? "active" : ""}" data-view="jobs"><span class="nav-icon">◷</span>Jobs</button>
        <button class="nav-link ${view === "workers" ? "active" : ""}" data-view="workers"><span class="nav-icon">⎈</span>Workers</button>
        <button class="nav-link ${view === "failed" ? "active" : ""}" data-view="failed"><span class="nav-icon">⚠</span>Failed runs</button>
        <div class="sidebar-bottom"><div class="account-name">${escapeHtml(state.user.username)}</div><div class="account-role">${escapeHtml(titleCase(state.user.role))}</div><button class="button" data-action="logout" style="width:100%">Sign out</button></div>
      </aside>
      <main class="main">
        <header class="topbar">
          <div><div class="eyebrow">Scheduler control plane</div><h1>${titles[view][0]}</h1><p class="subhead">${titles[view][1]}</p></div>
          <div class="actions"><span id="health" class="health"><i class="health-dot"></i>API connected</span>${view === "jobs" ? "" : '<button class="button primary" data-action="new-job">＋ New job</button>'}</div>
        </header>
        <div id="view-content">${view === "overview" ? renderOverview() : view === "jobs" ? renderJobs() : view === "workers" ? renderWorkers() : renderFailed()}</div>
      </main>
    </div>`;
  bindEvents();
}

async function refresh() {
  if (!state.token) return;
  try {
    const results = await Promise.all([
      api("/jobs"),
      api("/jobs/status"),
      api("/jobs/metrics"),
      api("/jobs/workers"),
      api("/jobs/failed-jobs")
    ]);
    [state.jobs, state.statuses, state.metrics, state.workers, state.failed] = results;
    render();
  } catch (error) {
    if (state.token) {
      const health = document.querySelector("#health");
      if (health) {
        health.classList.add("error");
        health.lastChild.textContent = "API unavailable";
      }
      showToast(error.message, true);
    }
  }
}

function bindEvents() {
  document.querySelectorAll("[data-view]").forEach(button => button.addEventListener("click", () => {
    state.activeView = button.dataset.view;
    render();
  }));
  document.querySelectorAll("[data-action]").forEach(button => button.addEventListener("click", () => handleAction(button)));
  const search = document.querySelector("#job-search");
  if (search) search.addEventListener("input", () => {
    state.search = search.value;
    const body = document.querySelector("tbody");
    if (body) body.innerHTML = jobRows(currentJobs());
    document.querySelectorAll("[data-action]").forEach(item => item.addEventListener("click", () => handleAction(item)));
  });
}

async function handleAction(button) {
  const action = button.dataset.action;
  const id = button.dataset.id;
  if (action === "logout") return logout();
  if (action === "new-job") return openJobForm();
  if (action === "refresh") return refresh();
  if (action === "details") return showDetails(id);
  if (action === "delete") {
    if (!confirm("Delete this job and its execution history?")) return;
    try {
      await api(`/jobs/${encodeURIComponent(id)}`, { method: "DELETE" });
      closeModal();
      await refresh();
      showToast("Job deleted.");
    } catch (error) { showToast(error.message, true); }
  }
  if (action === "retry") {
    try {
      await api(`/jobs/retry/${encodeURIComponent(id)}`, { method: "POST" });
      closeModal();
      await refresh();
      showToast("Job scheduled for an immediate retry.");
    } catch (error) { showToast(error.message, true); }
  }
}

function openJobForm() {
  const nextMinute = new Date(Date.now() + 60000);
  nextMinute.setSeconds(0, 0);
  const defaultTime = new Date(nextMinute.getTime() - nextMinute.getTimezoneOffset() * 60000).toISOString().slice(0, 16);
  openModal(`
    <header class="modal-head"><div><h2>Schedule a job</h2><p class="subhead">Set a one-time run or recurring schedule.</p></div><button class="close-button" data-action="close">×</button></header>
    <div class="modal-body">
      <form id="job-form">
        <div class="form-grid">
          <label class="field full">Job name<input class="input" name="name" maxlength="255" placeholder="e.g. Daily usage report" required></label>
          <label class="field">Schedule type<select class="select" name="type"><option value="ONETIME">One-time</option><option value="RECURRING">Recurring</option></select></label>
          <label class="field">Priority<select class="select" name="priority"><option>HIGH</option><option selected>MEDIUM</option><option>LOW</option></select></label>
          <label class="field full" id="schedule-field">Run at<input class="input" name="scheduleTime" type="datetime-local" value="${defaultTime}"></label>
          <label class="field full" id="cron-field" hidden>Cron expression<input class="input" name="cronExpression" placeholder="0 0 12 * * *"><span class="note">Six fields: second minute hour day-of-month month day-of-week.</span></label>
          <label class="field">Max retries<input class="input" name="retryCount" type="number" min="0" max="10" value="3"></label>
          <label class="field">Timeout (seconds)<input class="input" name="timeout" type="number" min="1" max="3600" value="60"></label>
        </div>
        <div class="form-error" id="job-error"></div>
        <div class="form-actions"><button class="button" type="button" data-action="close">Cancel</button><button class="button primary" type="submit">Create job</button></div>
      </form>
    </div>`);
  const form = document.querySelector("#job-form");
  const type = form.elements.type;
  type.addEventListener("change", () => {
    document.querySelector("#schedule-field").hidden = type.value !== "ONETIME";
    document.querySelector("#cron-field").hidden = type.value !== "RECURRING";
  });
  form.addEventListener("submit", async event => {
    event.preventDefault();
    const data = new FormData(form);
    const body = {
      name: data.get("name").trim(),
      type: data.get("type"),
      priority: data.get("priority"),
      retryCount: Number(data.get("retryCount")),
      timeout: Number(data.get("timeout"))
    };
    if (body.type === "ONETIME") {
      const localScheduleTime = data.get("scheduleTime");
      body.scheduleTime = localScheduleTime ? new Date(localScheduleTime).toISOString().slice(0, 19) : null;
    }
    if (body.type === "RECURRING") body.cronExpression = data.get("cronExpression").trim();
    const submit = form.querySelector('button[type="submit"]');
    submit.disabled = true;
    try {
      await api("/jobs", { method: "POST", body: JSON.stringify(body) });
      closeModal();
      await refresh();
      showToast("Job created.");
    } catch (error) {
      document.querySelector("#job-error").textContent = error.message;
      submit.disabled = false;
    }
  });
}

async function showDetails(id) {
  try {
    const detail = await api(`/jobs/${encodeURIComponent(id)}`);
    const job = detail.job;
    const executions = detail.executions || [];
    const canRetry = state.user.role === "ROLE_ADMIN" && ["FAILED", "FAILED_PERMANENTLY"].includes(job.status);
    openModal(`
      <header class="modal-head"><div><h2>${escapeHtml(job.name)}</h2><p class="subhead">Job #${escapeHtml(job.id)} · ${escapeHtml(job.type)}</p></div><button class="close-button" data-action="close">×</button></header>
      <div class="modal-body">
        <div class="details-grid">
          ${[["Status", titleCase(job.status)], ["Priority", titleCase(job.priority)], ["Next run", formatScheduledDate(job.scheduledAt)], ["Retries", `${job.retryCount} / ${job.maxRetries}`], ["Timeout", `${job.timeout}s`], ["Owner", job.ownerUsername || "—"]].map(([label, value]) => `<div class="detail-tile"><div class="detail-label">${escapeHtml(label)}</div><div class="detail-value">${escapeHtml(value)}</div></div>`).join("")}
        </div>
        <h2 style="margin-bottom:10px">Execution history</h2>
        <div class="table-wrap"><table><thead><tr><th>Run</th><th>Status</th><th>Attempt</th><th>Worker</th><th>Started</th><th>Result</th></tr></thead><tbody>
          ${executions.length ? executions.map(run => `<tr><td class="mono">#${escapeHtml(run.id)}</td><td>${statusPill(run.status)}</td><td>${escapeHtml(run.attemptNumber)}</td><td class="worker-id">${escapeHtml(run.workerId)}</td><td class="mono">${formatDate(run.startedAt)}</td><td title="${escapeHtml(run.errorMessage)}">${escapeHtml(run.errorMessage || formatDate(run.completedAt))}</td></tr>`).join("") : '<tr><td colspan="6" class="empty">No executions yet.</td></tr>'}
        </tbody></table></div>
        <div class="form-actions">
          ${canRetry ? `<button class="button" data-action="retry" data-id="${escapeHtml(job.id)}">Retry now</button>` : ""}
          <button class="button danger" data-action="delete" data-id="${escapeHtml(job.id)}">Delete job</button>
          <button class="button" data-action="close">Close</button>
        </div>
      </div>`);
  } catch (error) { showToast(error.message, true); }
}

function openModal(content) {
  closeModal();
  const backdrop = document.createElement("div");
  backdrop.className = "modal-backdrop";
  backdrop.id = "modal-backdrop";
  backdrop.innerHTML = `<section class="modal wide">${content}</section>`;
  backdrop.addEventListener("click", event => {
    if (event.target === backdrop) closeModal();
    const button = event.target.closest("[data-action=close]");
    if (button) closeModal();
    const actionButton = event.target.closest("[data-action=retry], [data-action=delete]");
    if (actionButton) handleAction(actionButton);
  });
  document.body.append(backdrop);
}

function closeModal() {
  document.querySelector("#modal-backdrop")?.remove();
}

if (state.token && state.user) {
  render();
  refresh();
  setInterval(refresh, 10000);
} else {
  renderAuth();
}
