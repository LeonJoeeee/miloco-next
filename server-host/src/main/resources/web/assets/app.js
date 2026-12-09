// Miloco v4 Web UI — 1:1 Mi Home App + Modern Flagship Chatbot (Zero External Dependencies)

const ICONS = {
  home: `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M3.5 10.5L12 3.5l8.5 7V19a2 2 0 0 1-2 2h-13a2 2 0 0 1-2-2v-8.5z"/><path d="M9.5 21v-6h5v6"/></svg>`,
  butler: `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M21 11.5a8.38 8.38 0 0 1-.9 3.8 8.5 8.5 0 0 1-7.6 4.7 8.38 8.38 0 0 1-3.8-.9L3 21l1.9-5.7a8.38 8.38 0 0 1-.9-3.8 8.5 8.5 0 0 1 4.7-7.6 8.38 8.38 0 0 1 3.8-.9h.5a8.48 8.48 0 0 1 8 8v.5z"/></svg>`,
  smart: `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M13 2L4.5 13.5H12L11 22l8.5-11.5H12L13 2z"/></svg>`,
  mine: `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="8" r="4"/><path d="M4.5 20a7.5 7.5 0 0 1 15 0"/></svg>`,
  refresh: `<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M21 12a9 9 0 1 1-2.64-6.36"/><path d="M21 3v6h-6"/></svg>`,
  sun: `<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M4.93 4.93l1.41 1.41M17.66 17.66l1.41 1.41M2 12h2M20 12h2M4.93 19.07l1.41-1.41M17.66 6.34l1.41-1.41"/></svg>`,
  moon: `<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M21 12.79A9 9 0 1 1 11.21 3a7 7 0 0 0 9.79 9.79z"/></svg>`,
  power: `<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round"><path d="M12 3.5v7.5"/><path d="M6.8 6.8a7.5 7.5 0 1 0 10.4 0"/></svg>`,
  spinner: `<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round"><path d="M21 12a9 9 0 1 1-6.2-8.55"/></svg>`,
  mic: `<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><rect x="9" y="2.5" width="6" height="11" rx="3"/><path d="M5.5 10.5a6.5 6.5 0 0 0 13 0M12 17v4M8.5 21h7"/></svg>`,
  LIGHT: `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M9 18h6M10 21h4M12 3a6 6 0 0 0-3.5 10.9c.7.5 1 1.2 1 2.1h5c0-.9.3-1.6 1-2.1A6 6 0 0 0 12 3z"/></svg>`,
  AIR_CONDITIONER: `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="5" width="18" height="9" rx="2.5"/><path d="M7 10h10M8 17.5c0 1.2-.8 2-1.5 2.5M12 17.5v3M16 17.5c0 1.2.8 2 1.5 2.5"/></svg>`,
  POWER_PLUG: `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><rect x="4" y="4" width="16" height="16" rx="3.5"/><path d="M9 9v3M15 9v3M12 14.5v1.5"/></svg>`,
  CLIMATE_SENSOR: `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M14 14.76V5a2 2 0 1 0-4 0v9.76a4 4 0 1 0 4 0z"/></svg>`,
  CAMERA: `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="10" r="6"/><circle cx="12" cy="10" r="2.2"/><path d="M7 20h10l-1.5-3.5h-7L7 20z"/></svg>`,
  SPEAKER: `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><rect x="6" y="3" width="12" height="18" rx="3"/><circle cx="12" cy="14" r="3"/><circle cx="12" cy="7.5" r="1"/></svg>`,
  TELEVISION: `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="5" width="18" height="12" rx="2"/><path d="M8 20h8M12 17v3"/></svg>`,
  LOCK: `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><rect x="5" y="10" width="14" height="10" rx="2.5"/><path d="M8 10V7a4 4 0 1 1 8 0v3"/></svg>`,
  CURTAIN: `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M3 4h18M5 4v16M19 4v16M9 4c0 6-1 10-4 13M15 4c0 6 1 10 4 13"/></svg>`,
  SENSOR: `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="2.5"/><path d="M7.8 7.8a6 6 0 0 0 0 8.4M16.2 7.8a6 6 0 0 1 0 8.4M4.9 4.9a10 10 0 0 0 0 14.2M19.1 4.9a10 10 0 0 1 0 14.2"/></svg>`,
};

const HOUSE_MODE_LABELS = {
  HOME: '在家',
  AWAY: '离家',
  SLEEP: '睡眠',
  VACATION: '度假',
  GUEST: '访客',
};

const SLASH_COMMANDS = [
  { cmd: '/init', aliases: ['/initialize', '/初始化', '/建档'], desc: '开始或增量更新 3 分钟管家入职建档访谈', local: false },
  { cmd: '/profile', aliases: ['/档案', '/家庭档案'], desc: '打开「家庭档案与常客认识」（添加人物与参考照）', local: true },
  { cmd: '/mind', aliases: ['/心智', '/认知'], desc: '打开工程模式「心智状态」实时认知板', local: true },
  { cmd: '/cameras', aliases: ['/摄像头', '/画面'], desc: '打开工程模式「视觉机位」实时 MJPEG 视频流', local: true },
  { cmd: '/memory', aliases: ['/记忆', '/家规'], desc: '打开「管家记忆中心」管理家规与习惯', local: true },
  { cmd: '/privacy', aliases: ['/隐私', '/遮罩'], desc: '打开「隐私遮罩与感知休眠」控制面板', local: true },
  { cmd: '/help', aliases: ['/帮助', '/?'], desc: '列出全部快捷斜杠命令（不消耗模型 Token）', local: true },
];

const state = {
  tab: 'butler',
  theme: localStorage.getItem('miloco_theme') || 'light',
  selectedRoom: 'ALL',
  engOpen: false,
  engTab: 'mind',
  selectedEpisodeId: null,
  nextTurnReasoningEffort: '',
  pausedMjpegCams: new Set(),
  eyesRenderedCamSig: '',
  slashActiveIdx: 0,
  slashVisibleItems: [],
  wsConnected: false,
  overview: null,
  world: null,
  miotStatus: null,
  weather: null,
  profile: null,
  situation: null,
  memories: [],
  proposals: [],
  camerasLive: [],
  aiSettings: null,
  scenes: [],
  schedules: [],
  semanticWatches: [],
  billing: null,
  episodes: [],
  events: [],
  decisionsOverview: null,
  browserMic: {
    active: false,
    roomId: 'living_room',
    ws: null,
    stream: null,
    audioCtx: null,
    processor: null,
    dbfs: -96,
    speaking: false,
    error: null,
  },
  chatItems: [], // { id, clientRequestId, role, text, status, phaseLabel, episode }
  pendingDeviceBusy: new Set(),
  recording: false,
  mediaRecorder: null,
};

// ---------------- Utilities ----------------
function esc(s) {
  return String(s ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function fmtTime(ms) {
  if (!ms) return '--:--';
  const d = new Date(ms);
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}:${String(d.getSeconds()).padStart(2, '0')}`;
}

function fmtShortDate(isoDate) {
  if (!isoDate || isoDate.length < 10) return isoDate || '';
  const d = new Date(isoDate + 'T00:00:00');
  const weeks = ['周日', '周一', '周二', '周三', '周四', '周五', '周六'];
  const today = new Date();
  const todayStr = `${today.getFullYear()}-${String(today.getMonth() + 1).padStart(2, '0')}-${String(today.getDate()).padStart(2, '0')}`;
  if (isoDate === todayStr) return '今天';
  return `${isoDate.slice(5)} ${weeks[d.getDay()] || ''}`;
}

function renderMarkdown(text) {
  const safe = esc(text || '').trim();
  if (!safe) return '';
  const lines = safe.split('\n');
  let html = '';
  let inList = false;
  for (const raw of lines) {
    const line = raw.trim();
    if (!line) {
      if (inList) { html += '</ul>'; inList = false; }
      continue;
    }
    const formatted = line
      .replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>')
      .replace(/`([^`]+)`/g, '<code style="background:var(--code-bg);padding:1px 5px;border-radius:5px;font-size:0.9em">$1</code>');
    if (/^[-•*]\s+/.test(line)) {
      if (!inList) { html += '<ul>'; inList = true; }
      html += `<li>${formatted.replace(/^[-•*]\s+/, '')}</li>`;
    } else {
      if (inList) { html += '</ul>'; inList = false; }
      html += `<p>${formatted}</p>`;
    }
  }
  if (inList) html += '</ul>';
  return html;
}

let toastTimer = null;
function showToast(msg) {
  const el = document.getElementById('toast');
  el.textContent = msg;
  el.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { el.hidden = true; }, 2400);
}

async function apiJson(url, opts = {}) {
  const res = await fetch(url, {
    credentials: 'same-origin',
    headers: { 'Content-Type': 'application/json', ...(opts.headers || {}) },
    ...opts,
  });
  if (res.status === 401) {
    document.getElementById('authGate').hidden = false;
    throw new Error('需要登录认证');
  }
  const txt = await res.text();
  let data = null;
  try { data = txt ? JSON.parse(txt) : null; } catch (_) { data = { raw: txt }; }
  if (!res.ok) {
    throw new Error(data?.error || `HTTP ${res.status}`);
  }
  return data;
}

// ---------------- Theme ----------------
function applyTheme(theme) {
  state.theme = theme;
  document.documentElement.setAttribute('data-theme', theme);
  localStorage.setItem('miloco_theme', theme);
  document.getElementById('metaThemeColor').setAttribute('content', theme === 'dark' ? '#0F1115' : '#F5F6F8');
  const icon = theme === 'dark' ? ICONS.sun : ICONS.moon;
  document.getElementById('themeToggleBtn').innerHTML = icon;
  document.getElementById('mineThemeBtn').innerHTML = icon;
}

// ---------------- Navigation ----------------
function switchTab(tab) {
  state.tab = tab;
  document.querySelectorAll('.nav-item').forEach(btn => {
    btn.classList.toggle('active', btn.dataset.tab === tab);
  });
  ['devices', 'butler', 'smart', 'mine'].forEach(id => {
    const sec = document.getElementById(`view-${id}`);
    const active = id === tab;
    sec.hidden = !active;
    sec.classList.toggle('active', active);
  });
  if (tab === 'devices') renderDevicesView();
  if (tab === 'smart') renderSmartView();
  if (tab === 'mine') {
    refreshCamerasLive().then(renderMineView);
    renderMineView();
  }
  if (tab === 'butler') scrollChatToBottom(false);
}

// ---------------- Data Loading ----------------
async function bootstrapAll() {
  try {
    const auth = await apiJson('/api/auth/status');
    if (!auth.authenticated && auth.passcodeRequired) {
      document.getElementById('authGate').hidden = false;
      return;
    }
    document.getElementById('authGate').hidden = true;
  } catch (_) {}

  await Promise.allSettled([
    refreshWorldAndOverview(),
    refreshWeather(false),
    refreshCamerasLive(),
    refreshAiSettings(),
    refreshEpisodesAndEvents(),
    refreshSituation(),
    refreshSmartData(),
  ]);

  seedInitialChatFromEpisodes();
  renderAll();
  connectWebSocket();
}

async function refreshWorldAndOverview() {
  const [ov, world, miot, prof] = await Promise.allSettled([
    apiJson('/api/overview'),
    apiJson('/api/world'),
    apiJson('/api/miot/status'),
    apiJson('/api/profile'),
  ]);
  if (ov.status === 'fulfilled') state.overview = ov.value;
  if (world.status === 'fulfilled') state.world = world.value;
  if (miot.status === 'fulfilled') state.miotStatus = miot.value;
  if (prof.status === 'fulfilled') state.profile = prof.value;
}

async function refreshWeather(force = false) {
  try {
    const w = await apiJson(`/api/weather${force ? '?refresh=true' : ''}`);
    if (w && typeof w.currentTempC === 'number') state.weather = w;
  } catch (_) {}
}

async function refreshCamerasLive() {
  try {
    state.camerasLive = await apiJson('/api/cameras/live');
  } catch (_) {}
}

async function refreshAiSettings() {
  try {
    state.aiSettings = await apiJson('/api/settings/ai');
  } catch (_) {}
}

async function refreshEpisodesAndEvents() {
  const [eps, evs, dec] = await Promise.allSettled([
    apiJson('/api/episodes?limit=25'),
    apiJson('/api/events?limit=80'),
    apiJson('/api/decisions/recent?limit=24'),
  ]);
  if (eps.status === 'fulfilled' && Array.isArray(eps.value)) {
    state.episodes = eps.value;
    if (!state.selectedEpisodeId && state.episodes.length) {
      state.selectedEpisodeId = state.episodes[0].episodeId;
    }
  }
  if (evs.status === 'fulfilled' && Array.isArray(evs.value)) {
    state.events = evs.value;
  }
  if (dec.status === 'fulfilled' && dec.value) {
    state.decisionsOverview = dec.value;
  }
}

async function refreshSituation() {
  try {
    state.situation = await apiJson('/api/situation');
  } catch (_) {}
}

async function refreshMemories() {
  try {
    const list = await apiJson('/api/memories');
    if (Array.isArray(list)) state.memories = list;
  } catch (_) {}
}

async function refreshSmartData() {
  const [sc, rem, sw, prop, bill] = await Promise.allSettled([
    apiJson('/api/scenes'),
    apiJson('/api/schedules'),
    apiJson('/api/semantic-watches'),
    apiJson('/api/proposals'),
    apiJson('/api/billing/summary'),
  ]);
  if (sc.status === 'fulfilled') state.scenes = sc.value || [];
  if (rem.status === 'fulfilled') state.schedules = rem.value || [];
  if (sw.status === 'fulfilled') state.semanticWatches = sw.value || [];
  if (prop.status === 'fulfilled') state.proposals = prop.value || [];
  if (bill.status === 'fulfilled') state.billing = bill.value;
}

function seedInitialChatFromEpisodes() {
  if (state.chatItems.length > 0) return;
  const chatEps = [...state.episodes]
    .filter(e => e.userPrompt && e.userPrompt.trim().length > 0)
    .reverse()
    .slice(-12);
  for (const ep of chatEps) {
    state.chatItems.push({ id: `u_${ep.episodeId}`, role: 'user', text: ep.userPrompt });
    state.chatItems.push({ id: `a_${ep.episodeId}`, role: 'assistant', text: ep.auditSummary, status: 'done', episode: ep });
  }
}

async function refreshEpisodesAndChatFromServer() {
  const prevTopId = state.episodes[0]?.episodeId || null;
  const prevTopTrace = state.decisionsOverview?.traces?.[0]?.traceId || null;
  const prevAccel = state.decisionsOverview?.hardware?.activeAccelerator || '';
  await refreshEpisodesAndEvents();
  const knownEpIds = new Set(state.chatItems.filter(x => x.episode).map(x => x.episode.episodeId));
  const hasPending = state.chatItems.some(x => x.status === 'pending');
  if (!hasPending) {
    const newChatEps = [...state.episodes]
      .filter(e => e.userPrompt && e.userPrompt.trim().length > 0 && !knownEpIds.has(e.episodeId))
      .reverse();
    if (newChatEps.length) {
      for (const ep of newChatEps) {
        state.chatItems.push({ id: `u_${ep.episodeId}`, role: 'user', text: ep.userPrompt });
        state.chatItems.push({ id: `a_${ep.episodeId}`, role: 'assistant', text: ep.auditSummary, status: 'done', episode: ep });
      }
      renderChatMessagesFull();
    }
  }
  const curTopTrace = state.decisionsOverview?.traces?.[0]?.traceId || null;
  const curAccel = state.decisionsOverview?.hardware?.activeAccelerator || '';
  if (curAccel !== prevAccel) {
    renderChatGreeting();
  }
  if (state.engOpen && (state.episodes[0]?.episodeId !== prevTopId || curTopTrace !== prevTopTrace || curAccel !== prevAccel)) {
    if (state.episodes[0]?.episodeId !== prevTopId) {
      state.selectedEpisodeId = state.episodes[0]?.episodeId || state.selectedEpisodeId;
    }
    renderEngineeringBody();
  }
}

// ---------------- WebSocket Real-Time Push ----------------
let ws = null;
let wsRetryMs = 1000;
function connectWebSocket() {
  if (ws && (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING)) return;
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  ws = new WebSocket(`${proto}//${location.host}/ws`);
  ws.onopen = () => {
    state.wsConnected = true;
    wsRetryMs = 1000;
    updateHealthDot();
  };
  ws.onclose = () => {
    state.wsConnected = false;
    updateHealthDot();
    setTimeout(connectWebSocket, wsRetryMs);
    wsRetryMs = Math.min(8000, wsRetryMs * 1.6);
  };
  ws.onmessage = (ev) => {
    try {
      const msg = JSON.parse(ev.data);
      handleWsEvent(msg);
    } catch (_) {}
  };
}

function handleWsEvent(msg) {
  const type = msg.type;
  if (type === 'butler_progress') {
    const reqId = msg.clientRequestId || msg.progress?.clientRequestId;
    if (!reqId) return;
    const item = state.chatItems.find(x => x.clientRequestId === reqId && x.status === 'pending');
    if (item && msg.progress?.phaseLabel) {
      item.phaseLabel = msg.progress.phaseLabel;
      const labelEl = document.querySelector(`[data-req-id="${CSS.escape(reqId)}"] .assistant-waiting-label`);
      if (labelEl) labelEl.textContent = item.phaseLabel;
    }
    return;
  }

  if (type === 'device_updated') {
    applyLiveDevicePropUpdate(msg.deviceId, msg.property, msg.value);
    if (state.tab === 'devices') renderDevicesView();
    return;
  }

  if (type === 'event_ingested' && msg.event) {
    state.events.unshift(msg.event);
    if (state.events.length > 120) state.events.pop();
    if (state.engOpen && (state.engTab === 'ears' || state.engTab === 'nerves')) {
      renderEngineeringBody();
    }
    if (state.engOpen && state.engTab === 'traces') {
      clearTimeout(state._decisionRefreshTimer);
      state._decisionRefreshTimer = setTimeout(() => {
        refreshEpisodesAndChatFromServer();
      }, 650);
    }
    return;
  }

  if (type === 'wake_completed') {
    refreshEpisodesAndChatFromServer();
    refreshSituation().then(() => {
      if (state.engOpen && state.engTab === 'mind') renderEngineeringBody();
    });
    return;
  }

  if (type === 'emergency_alert') {
    showEmergencyBanner(msg.severity || 'EMERGENCY', msg.title || '家庭安全警报', msg.body || '请立即查看现场状态！');
    return;
  }

  if (type === 'camera_status') {
    const cam = state.camerasLive.find(c => c.cameraId === msg.cameraId);
    if (cam) {
      cam.connected = msg.connected;
      cam.protocol = msg.protocol || cam.protocol;
      cam.codec = msg.codec || cam.codec;
      cam.lastFrameAtMs = msg.lastFrameAtMs || cam.lastFrameAtMs;
      cam.error = msg.error || null;
      if (state.engOpen && state.engTab === 'eyes') updateEyesStatusInPlace();
      if (state.tab === 'mine') renderMineView();
      if (state.tab === 'devices') renderDevicesView();
    }
    return;
  }

  if (type === 'approval_queued') {
    refreshWorldAndOverview().then(renderApprovalBanner);
  }
}

function applyLiveDevicePropUpdate(deviceId, property, value) {
  if (!state.world?.rooms) return;
  for (const r of state.world.rooms) {
    const dev = r.devices.find(d => d.id === deviceId);
    if (dev) {
      dev.properties = { ...(dev.properties || {}), [property]: value };
      if (property.startsWith('switch_')) {
        const swKeys = Object.keys(dev.properties).filter(k => k.startsWith('switch_'));
        if (swKeys.length >= 2) {
          dev.properties.on = swKeys.some(k => dev.properties[k] === true);
        }
      }
      break;
    }
  }
}

// Reconcile pending chat item if mobile browser suspended fetch while in background
document.addEventListener('visibilitychange', async () => {
  if (document.visibilityState !== 'visible') return;
  const pending = state.chatItems.find(x => x.status === 'pending');
  if (pending) {
    await refreshEpisodesAndEvents();
    const matched = state.episodes.find(e => e.userPrompt && pending.userText && e.userPrompt.trim() === pending.userText.trim() && e.createdAtMs >= pending.sentAtMs - 5000);
    if (matched) {
      settleAssistantItem(pending, matched);
    }
  }
  connectWebSocket();
});

// ---------------- Render All ----------------
function renderAll() {
  updateHealthDot();
  renderApprovalBanner();
  renderOnboardingBanner();
  renderChatGreeting();
  renderChatMessagesFull();
  renderDevicesView();
  if (state.tab === 'smart') renderSmartView();
  if (state.tab === 'mine') renderMineView();
  if (state.engOpen) renderEngineeringBody();
}

function isProfileEffectivelyEmpty(p) {
  if (!p) return true;
  return !(p.members && p.members.length > 0) &&
    !(p.dailyRoutines && p.dailyRoutines.trim()) &&
    !(p.homeLayoutSummary && p.homeLayoutSummary.trim()) &&
    !(p.deviceProtectionRules && p.deviceProtectionRules.trim()) &&
    !(p.roomConnections && p.roomConnections.length > 0);
}

function renderOnboardingBanner() {
  const slot = document.getElementById('onboardingBannerSlot');
  if (!slot) return;
  const dismissed = localStorage.getItem('miloco_onboard_dismissed') === '1';
  if (dismissed || !isProfileEffectivelyEmpty(state.profile)) {
    slot.hidden = true;
    slot.innerHTML = '';
    return;
  }
  slot.hidden = false;
  slot.innerHTML = `
    <div class="onboarding-card">
      <div class="onboarding-head">
        <div class="onboarding-title"><span class="eng-badge accent">初次引导</span> 花 3 分钟让我认识这个家</div>
        <button type="button" class="onboarding-dismiss" id="onboardDismissBtn">先跳过</button>
      </div>
      <div class="onboarding-sub">告诉我家里住着谁、常来玩的朋友（如阿明）、饭点吃药和禁断电插座，我就能像真人管家一样照料全家；之后随时可在输入框发 <code>/init</code> 重新引导。</div>
      <div class="onboarding-actions">
        <button type="button" class="primary-btn" id="onboardStartChatBtn" style="height:34px;padding:0 14px;font-size:13px">开始对话建档 (/init)</button>
        <button type="button" class="secondary-btn" id="onboardOpenFormBtn" style="height:34px;padding:0 12px;font-size:13px">表单建档 + 传参考照</button>
      </div>
    </div>
  `;
  slot.querySelector('#onboardDismissBtn')?.addEventListener('click', () => {
    localStorage.setItem('miloco_onboard_dismissed', '1');
    renderOnboardingBanner();
  });
  slot.querySelector('#onboardStartChatBtn')?.addEventListener('click', () => {
    sendChatMessage('/init');
  });
  slot.querySelector('#onboardOpenFormBtn')?.addEventListener('click', () => {
    openHouseholdProfileSheet();
  });
}

function updateHealthDot() {
  const dot = document.getElementById('hostHealthDot');
  const authBad = state.miotStatus?.authHealth?.state === 'AUTH_EXPIRED';
  dot.className = 'status-dot ' + (authBad ? 'err' : state.wsConnected ? 'ok' : 'warn');
  const model = state.aiSettings?.primaryModel || 'gpt-6.1-terra';
  dot.title = authBad
    ? '小米登录已失效，请在「我的」重新扫码'
    : state.wsConnected
      ? `在线 · ${model}`
      : '正在重连主机…';
}

// ---------------- TAB 2: 管家 (Zero-Jump Flagship Chatbot) ----------------
function getActiveHomeDisplayName() {
  const homes = state.miotStatus?.availableXiaomiHomes || [];
  const selId = state.miotStatus?.selectedXiaomiHomeId;
  const active = homes.find(h => h.homeId === selId);
  return active?.homeName || state.world?.homeName || '我的家';
}

function renderChatGreeting() {
  const home = getActiveHomeDisplayName();
  document.getElementById('chatGreetingTitle').textContent = `你好，我是${home}的家庭管家`;
  const parts = [];
  if (state.weather) {
    parts.push(`${state.weather.locationLabel} ${Math.round(state.weather.currentTempC)}°C ${state.weather.currentConditionLabel}`);
  }
  const activeCams = state.camerasLive.filter(c => c.enabled).length;
  if (activeCams > 0) parts.push(`${activeCams} 路摄像头已接入`);
  const hwBadge = formatNativeHardwareBadge();
  if (hwBadge) parts.push(hwBadge);
  if (state.aiSettings?.primaryModel) parts.push(state.aiSettings.primaryModel);
  document.getElementById('chatGreetingSub').textContent = parts.length ? parts.join(' · ') : '随时问我画面、温湿度、天气或控制设备';
}

function formatNativeHardwareBadge() {
  const hw = state.decisionsOverview?.hardware;
  const accel = hw?.activeAccelerator || state.aiSettings?.nativeActiveAccelerator || '';
  if (!accel) return '';
  if (/CUDA/i.test(accel)) return 'NVIDIA CUDA · Gemma 4';
  if (/Hexagon|HTP/i.test(accel)) return 'Hexagon HTP0 · Gemma 4';
  if (/CPU/i.test(accel)) return 'x86 CPU · Gemma 4';
  return accel;
}

function routePillClass(route) {
  switch (route) {
    case 'HARD_SAFETY_FAST_TRACK':
    case 'SEMANTIC_DANGER_VERIFY':
      return 'route-danger';
    case 'SEMANTIC_DANGER_CHECK':
      return 'route-warn';
    case 'LOCAL_SHARED_KV':
      return 'route-local';
    case 'CLOUD_NATIVE_AUDIO':
    case 'CLOUD_LOCAL_HANDOFF':
    case 'CLOUD_ONLY_DIRECT':
      return 'route-cloud';
    default:
      return 'route-silent';
  }
}

function renderFastQaProbBar(label, prob, color) {
  const clamped = Math.max(0, Math.min(1, Number(prob || 0)));
  const pct = Math.round(clamped * 100);
  return `
    <div class="fqa-bar-row">
      <span class="fqa-bar-label">${esc(label)}</span>
      <div class="fqa-bar-track"><div class="fqa-bar-fill" style="width:${pct}%;background:${color}"></div></div>
      <span class="fqa-bar-pct">${pct}%</span>
    </div>
  `;
}

function formatCompactAccelerator(rawAccel) {
  const s = String(rawAccel || '').trim();
  if (!s) return '纯云端';
  if (/CUDA/i.test(s)) {
    const gpuMatch = s.match(/RTX\s*\d+\w*|A\d+\w*|L\d+\w*|H\d+\w*|GTX\s*\d+\w*/i);
    return gpuMatch ? `NVIDIA CUDA · ${gpuMatch[0]}` : 'NVIDIA CUDA';
  }
  if (/Hexagon|HTP/i.test(s)) return 'Hexagon HTP0 NPU';
  if (/Adreno|OpenCL/i.test(s)) return 'Adreno GPU';
  if (/CPU/i.test(s)) return 'x86 CPU';
  return s.slice(0, 24);
}

function renderFastQaTraceCard(tr) {
  if (!tr || !tr.vector) return '';
  const v = tr.vector;
  const mtpText = tr.usedMtp ? ` · MTP ${tr.mtpAccepted || 0}/${tr.mtpDrafted || 0}` : '';
  const compactAcc = formatCompactAccelerator(tr.accelerator);
  const visionBadges = [];
  if (v.peopleCountLabel != null) {
    visionBadges.push(`<span class="fqa-hw-pill ${v.peopleCountLabel !== '0' ? 'ok' : ''}">人数 ${esc(v.peopleCountLabel)}</span>`);
  }
  if (v.pSleeping != null) {
    const sleeping = v.pSleeping >= 0.65;
    visionBadges.push(`<span class="fqa-hw-pill ${sleeping ? 'warn' : 'ok'}">${sleeping ? `睡眠中 ${Math.round(v.pSleeping * 100)}%` : '清醒'}</span>`);
  }
  if (v.pOkToVoiceInterrupt != null || v.pSleeping != null) {
    const canVoice = (v.pSleeping == null || v.pSleeping < 0.65) && (v.pOkToVoiceInterrupt == null || v.pOkToVoiceInterrupt >= 0.45);
    visionBadges.push(`<span class="fqa-hw-pill ${canVoice ? 'ok' : 'warn'}">${canVoice ? '可语音播报' : '静默免打扰'}</span>`);
  }
  if (tr.visionPulledOnDemand) {
    visionBadges.push(`<span class="fqa-hw-pill ok">按需拉图</span>`);
  }
  if (tr.cloudAudioMode) {
    visionBadges.push(`<span class="fqa-hw-pill">${esc(tr.cloudAudioMode)}</span>`);
  }
  return `
    <div class="fqa-trace-box">
      <div class="fqa-trace-head">
        <span class="fqa-route-pill ${routePillClass(tr.route)}">${esc(tr.route || 'UNKNOWN')}</span>
        <span class="eng-meta" title="${esc(tr.accelerator || 'local')}">${fmtTime(tr.timestampMs)} · ${esc(tr.roomId || '全屋')} · ${esc(compactAcc)}</span>
      </div>
      ${renderFastQaProbBar('需回应 p_react', v.pNeedReact, 'var(--accent)')}
      ${renderFastQaProbBar('危险度 p_danger', v.pDanger, 'var(--danger)')}
      ${renderFastQaProbBar('需记忆 p_mem', v.pMemorize, '#2563eb')}
      ${renderFastQaProbBar('敏感控 p_sens', v.pSensitive, '#d97706')}
      ${renderFastQaProbBar('需上云 p_cloud', v.pNeedCloud, '#7c3aed')}
      ${visionBadges.length ? `<div class="fqa-hw-row">${visionBadges.join('')}</div>` : ''}
      <div class="eng-meta">prefill ${tr.prefillMs || 0}ms · FastQA ${tr.fastQaMs || 0}ms · decode ${tr.decodeMs || 0}ms${mtpText}</div>
      ${tr.recordedNote ? `<div class="eng-code" style="margin-top:4px;border-left:3px solid var(--accent)">静默记忆原文：${esc(tr.recordedNote)}</div>` : ''}
      ${tr.verifierSummary ? `<div class="eng-code" style="margin-top:4px;border-left:3px solid var(--danger)">安全复核详情：${esc(tr.verifierSummary)}</div>` : ''}
      ${tr.note ? `<div class="eng-meta">${esc(tr.note)}</div>` : ''}
    </div>
  `;
}

function stopBrowserAmbientMic() {
  const m = state.browserMic;
  m.active = false;
  m.speaking = false;
  m.dbfs = -96;
  try { m.processor?.disconnect(); } catch (_) {}
  try { m.audioCtx?.close(); } catch (_) {}
  try { m.stream?.getTracks?.().forEach(t => t.stop()); } catch (_) {}
  try { m.ws?.close(); } catch (_) {}
  m.processor = null;
  m.audioCtx = null;
  m.stream = null;
  m.ws = null;
}

async function startBrowserAmbientMic(roomId) {
  const m = state.browserMic;
  m.error = null;
  if (!window.isSecureContext || !navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
    m.error = '局域网浏览器麦需启用 --tls，或通过 --mic-device 使用宿主本机麦';
    return;
  }
  stopBrowserAmbientMic();
  m.roomId = roomId || 'living_room';
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  const wsUrl = `${proto}//${location.host}/ws/audio-in?roomId=${encodeURIComponent(m.roomId)}&sourceId=browser_web_mic`;
  try {
    const stream = await navigator.mediaDevices.getUserMedia({ audio: { channelCount: 1, echoCancellation: true, noiseSuppression: false, autoGainControl: true } });
    const AudioCtx = window.AudioContext || window.webkitAudioContext;
    const audioCtx = new AudioCtx();
    const src = audioCtx.createMediaStreamSource(stream);
    const processor = audioCtx.createScriptProcessor(4096, 1, 1);
    const ws = new WebSocket(wsUrl);
    ws.binaryType = 'arraybuffer';
    m.stream = stream;
    m.audioCtx = audioCtx;
    m.processor = processor;
    m.ws = ws;
    m.active = true;

    ws.onmessage = (ev) => {
      try {
        const msg = JSON.parse(ev.data);
        if (msg.type === 'mic_level' || msg.type === 'meter') {
          m.dbfs = Number(msg.dbfs ?? -96);
          m.speaking = Boolean(msg.active ?? msg.speaking);
          const fill = document.getElementById('browserMicMeterFill');
          const txt = document.getElementById('browserMicMeterText');
          if (fill) {
            const pct = Math.max(0, Math.min(100, Math.round(((m.dbfs + 72) / 72) * 100)));
            fill.style.width = `${pct}%`;
          }
          if (txt) {
            const mutedHint = msg.mutedByEchoGuard ? '（回声保护静音）' : '';
            txt.textContent = `${m.dbfs.toFixed(1)} dBFS · ${m.speaking ? '检出人声/响动' : '静默监听'}${mutedHint}`;
          }
        }
      } catch (_) {}
    };
    ws.onclose = () => {
      if (m.active) {
        stopBrowserAmbientMic();
        if (state.engOpen && state.engTab === 'ears') renderEngineeringBody();
      }
    };

    const inRate = audioCtx.sampleRate || 48000;
    const ratio = inRate / 16000;
    processor.onaudioprocess = (ev) => {
      if (!m.active || !m.ws || m.ws.readyState !== WebSocket.OPEN) return;
      const input = ev.inputBuffer.getChannelData(0);
      const outLen = Math.max(1, Math.floor(input.length / ratio));
      const pcm = new Int16Array(outLen);
      let sumSq = 0;
      for (let i = 0; i < outLen; i++) {
        const idx = Math.min(input.length - 1, Math.floor(i * ratio));
        const s = Math.max(-1, Math.min(1, input[idx]));
        pcm[i] = s < 0 ? Math.round(s * 32768) : Math.round(s * 32767);
        sumSq += s * s;
      }
      const rms = Math.sqrt(sumSq / outLen);
      const localDbfs = rms > 1e-6 ? 20 * Math.log10(rms) : -96;
      const fill = document.getElementById('browserMicMeterFill');
      if (fill) {
        const pct = Math.max(0, Math.min(100, Math.round(((localDbfs + 72) / 72) * 100)));
        fill.style.width = `${pct}%`;
      }
      m.ws.send(pcm.buffer);
    };
    src.connect(processor);
    processor.connect(audioCtx.destination);
  } catch (err) {
    stopBrowserAmbientMic();
    m.error = err?.message || '无法打开浏览器麦克风';
  }
}

function showEmergencyBanner(severity, title, body) {
  const el = document.getElementById('emergencyBanner');
  if (!el) return;
  el.hidden = false;
  el.innerHTML = `
    <div>
      <div class="emergency-banner-title">紧急安全警报 · ${esc(title)}</div>
      <div class="emergency-banner-body">${esc(body)}</div>
    </div>
    <button type="button" class="emergency-banner-close" id="emergencyDismissBtn">知道了</button>
  `;
  el.querySelector('#emergencyDismissBtn')?.addEventListener('click', () => {
    el.hidden = true;
  });
  try {
    const AudioCtx = window.AudioContext || window.webkitAudioContext;
    if (AudioCtx) {
      const ctx = new AudioCtx();
      const osc = ctx.createOscillator();
      const gain = ctx.createGain();
      osc.type = 'sine';
      osc.frequency.value = 880;
      gain.gain.value = 0.14;
      osc.connect(gain);
      gain.connect(ctx.destination);
      osc.start();
      osc.stop(ctx.currentTime + 0.35);
    }
  } catch (_) {}
}

function renderApprovalBanner() {
  const slot = document.getElementById('approvalBannerSlot');
  const list = state.overview?.pendingApprovals || [];
  if (!list.length) {
    slot.hidden = true;
    slot.innerHTML = '';
    return;
  }
  const pinConfigured = state.overview?.adultPinConfigured !== false;
  slot.hidden = false;
  slot.innerHTML = list.map(ap => `
    <div class="approval-card" data-token="${esc(ap.token)}">
      <div class="approval-title">高危操作待成年住户确认：${esc(ap.deviceName)} · ${esc(ap.property)} → ${esc(JSON.stringify(ap.targetValue))}</div>
      ${pinConfigured ? '' : '<div style="font-size:12px;color:var(--danger);margin-bottom:6px">尚未初始化成年审批 PIN：请使用 --adult-pin 或环境变量 MILOCO_ADULT_PIN 启动主机后再确认。</div>'}
      <div class="approval-row">
        <input type="password" class="approval-pin-input" placeholder="输入成年审批 PIN" ${pinConfigured ? '' : 'disabled'} />
        <button type="button" class="primary-btn approval-confirm-btn" data-token="${esc(ap.token)}" ${pinConfigured ? '' : 'disabled'}>确认执行</button>
      </div>
    </div>
  `).join('');
  slot.querySelectorAll('.approval-confirm-btn').forEach(btn => {
    btn.addEventListener('click', async () => {
      const card = btn.closest('.approval-card');
      const pin = card.querySelector('.approval-pin-input').value.trim();
      try {
        await apiJson(`/api/approvals/${encodeURIComponent(btn.dataset.token)}/confirm`, {
          method: 'POST',
          body: JSON.stringify({ adultPin: pin || null }),
        });
        showToast('已通过审批并执行');
        await refreshWorldAndOverview();
        renderApprovalBanner();
      } catch (e) {
        showToast(e.message);
      }
    });
  });
}

function buildAssistantInnerHtml(item) {
  if (item.status === 'pending') {
    return `
      <div class="assistant-waiting">
        <span class="breathe-dots"><i></i><i></i><i></i></span>
        <span class="assistant-waiting-label">${esc(item.phaseLabel || '正在思考…')}</span>
      </div>
    `;
  }
  const ep = item.episode;
  let receiptHtml = '';
  if (ep) {
    const tools = (ep.stepTraces || []).flatMap(s => s.toolCalls || []);
    const hasImg = tools.some(t => t.evidenceFrameId) || (ep.evidenceFrameRefs?.length > 0);
    const secs = ep.latencyMs ? `${(ep.latencyMs / 1000).toFixed(1)}s` : '';
    const bits = [];
    if (hasImg) bits.push('已看实图');
    else if (tools.length) bits.push(`已调用 ${tools.map(t => friendlyToolShort(t.toolName)).slice(0, 2).join('、')}`);
    if (secs) bits.push(secs);
    if (bits.length) {
      receiptHtml = `<button type="button" class="msg-receipt" data-ep-id="${esc(ep.episodeId)}">${esc(bits.join(' · '))} ▸</button>`;
    }
  }
  const cleanedText = String(item.text || '').replace(/^\s*\[(?:NO_OP|ACTED|SILENT|AWAITING_APPROVAL|WATCHING)\]\s*/i, '');
  return `<div class="assistant-prose">${renderMarkdown(cleanedText)}</div>${receiptHtml}`;
}

function friendlyToolShort(name) {
  const m = {
    inspect_camera: '查看摄像头',
    control_device: '控制设备',
    trigger_scene: '执行场景',
    ask_via_speaker: '小爱播报',
    get_weather: '查询天气',
    manage_schedule: '设置提醒',
    manage_semantic_watch: '设置看护',
    update_household_profile: '更新档案',
    update_situation_state: '更新情景认知',
    pin_directive: '记住家规',
  };
  return m[name] || name;
}

function renderChatMessagesFull() {
  const wrap = document.getElementById('chatMessages');
  const empty = document.getElementById('chatEmptyState');
  empty.hidden = state.chatItems.length > 0;
  wrap.innerHTML = '';
  for (const item of state.chatItems) {
    wrap.appendChild(createChatRowEl(item));
  }
  scrollChatToBottom(false);
}

function createChatRowEl(item) {
  const row = document.createElement('div');
  row.className = `msg-row ${item.role}`;
  if (item.clientRequestId) row.dataset.reqId = item.clientRequestId;
  if (item.role === 'user') {
    row.innerHTML = `<div class="user-bubble">${esc(item.text)}</div>`;
  } else {
    row.innerHTML = buildAssistantInnerHtml(item);
    bindReceiptClick(row);
  }
  return row;
}

function bindReceiptClick(container) {
  container.querySelectorAll('.msg-receipt').forEach(btn => {
    btn.addEventListener('click', () => {
      state.selectedEpisodeId = btn.dataset.epId;
      state.engTab = 'traces';
      setEngineeringOpen(true);
    });
  });
}

function settleAssistantItem(item, episode, errorText = null) {
  if (item.status === 'done') return;
  item.status = 'done';
  item.episode = episode || null;
  item.text = errorText || episode?.auditSummary || '已完成处理。';
  if (episode) {
    state.episodes = [episode, ...state.episodes.filter(e => e.episodeId !== episode.episodeId)].slice(0, 30);
    state.selectedEpisodeId = episode.episodeId;
  }
  const row = document.querySelector(`[data-req-id="${CSS.escape(item.clientRequestId)}"]`);
  if (row) {
    row.innerHTML = buildAssistantInnerHtml(item);
    bindReceiptClick(row);
  } else {
    renderChatMessagesFull();
  }
  scrollChatToBottom(true);
  if (state.engOpen) renderEngineeringBody();
}

function scrollChatToBottom(smooth = true) {
  const sc = document.getElementById('chatScroll');
  requestAnimationFrame(() => {
    sc.scrollTo({ top: sc.scrollHeight, behavior: smooth ? 'smooth' : 'auto' });
  });
}

function closeSlashMenu() {
  const menu = document.getElementById('slashMenu');
  if (menu) {
    menu.hidden = true;
    menu.innerHTML = '';
  }
  state.slashVisibleItems = [];
  state.slashActiveIdx = 0;
}

function updateSlashMenuFromInput(rawVal) {
  const menu = document.getElementById('slashMenu');
  if (!menu) return;
  const trimmed = (rawVal || '').trimStart();
  if (!trimmed.startsWith('/') || /\s/.test(trimmed)) {
    closeSlashMenu();
    return;
  }
  const q = trimmed.toLowerCase();
  const matches = SLASH_COMMANDS.filter(item =>
    item.cmd.startsWith(q) || item.aliases.some(a => a.toLowerCase().startsWith(q))
  );
  if (!matches.length) {
    closeSlashMenu();
    return;
  }
  state.slashVisibleItems = matches;
  if (state.slashActiveIdx >= matches.length) state.slashActiveIdx = 0;
  menu.innerHTML = matches.map((item, idx) => `
    <button type="button" class="slash-item ${idx === state.slashActiveIdx ? 'active' : ''}" data-slash-idx="${idx}" role="option" aria-selected="${idx === state.slashActiveIdx}">
      <span class="slash-cmd">${esc(item.cmd)}</span>
      <span class="slash-desc">${esc(item.desc)}</span>
    </button>
  `).join('');
  menu.hidden = false;
  menu.querySelectorAll('.slash-item').forEach(btn => {
    btn.addEventListener('mousedown', (ev) => {
      ev.preventDefault(); // Keep textarea focus alive until click fires
    });
    btn.addEventListener('click', () => {
      const picked = state.slashVisibleItems[Number(btn.dataset.slashIdx)];
      if (picked) executePickedSlashCommand(picked);
    });
  });
}

function executePickedSlashCommand(item) {
  closeSlashMenu();
  const input = document.getElementById('chatInput');
  input.value = '';
  input.style.height = 'auto';
  document.getElementById('sendBtn').disabled = true;
  if (item.local) {
    runLocalSlashCommand(item.cmd);
  } else {
    sendChatMessage(item.cmd);
  }
}

function appendLocalAssistantNote(userCmdText, markdownText) {
  const reqId = `local_${Date.now()}_${Math.random().toString(36).slice(2, 6)}`;
  const userItem = { id: `u_${reqId}`, role: 'user', text: userCmdText };
  const asstItem = { id: `a_${reqId}`, clientRequestId: reqId, role: 'assistant', status: 'done', text: markdownText, episode: null };
  state.chatItems.push(userItem, asstItem);
  document.getElementById('chatEmptyState').hidden = true;
  const wrap = document.getElementById('chatMessages');
  wrap.appendChild(createChatRowEl(userItem));
  wrap.appendChild(createChatRowEl(asstItem));
  scrollChatToBottom(true);
}

function matchSlashCommand(rawText) {
  const trimmed = (rawText || '').trim();
  if (!trimmed.startsWith('/')) return null;
  const firstToken = trimmed.split(/\s+/, 1)[0].toLowerCase();
  return SLASH_COMMANDS.find(item => item.cmd === firstToken || item.aliases.includes(firstToken)) || null;
}

function runLocalSlashCommand(canonicalCmd, rawText = canonicalCmd) {
  switch (canonicalCmd) {
    case '/profile':
      openHouseholdProfileSheet();
      return true;
    case '/mind':
      state.engTab = 'mind';
      setEngineeringOpen(true);
      return true;
    case '/cameras':
      state.engTab = 'eyes';
      setEngineeringOpen(true);
      return true;
    case '/memory':
      openMemoryCenterSheet();
      return true;
    case '/privacy':
      openPrivacyAndMaskSheet();
      return true;
    case '/help': {
      const lines = SLASH_COMMANDS.map(c => `- \`${c.cmd}\` — ${c.desc}`).join('\n');
      appendLocalAssistantNote(rawText, `**可用快捷斜杠命令**\n${lines}`);
      return true;
    }
    default:
      return false;
  }
}

async function sendChatMessage(rawText, inputChannel = 'TEXT_CHAT') {
  const text = (rawText || '').trim();
  if (!text) return;
  closeSlashMenu();

  const input = document.getElementById('chatInput');
  input.value = '';
  input.style.height = 'auto';
  document.getElementById('sendBtn').disabled = true;

  // Handle instant zero-token local slash commands directly on the client
  const matchedSlash = matchSlashCommand(text);
  if (matchedSlash?.local) {
    runLocalSlashCommand(matchedSlash.cmd, text);
    return;
  }
  const isInitSlash = matchedSlash?.cmd === '/init';

  const clientRequestId = `req_${Date.now()}_${Math.random().toString(36).slice(2, 7)}`;
  const userItem = { id: `u_${clientRequestId}`, role: 'user', text };
  const asstItem = {
    id: `a_${clientRequestId}`,
    clientRequestId,
    role: 'assistant',
    status: 'pending',
    phaseLabel: '正在理解意图…',
    userText: text,
    sentAtMs: Date.now(),
  };

  state.chatItems.push(userItem, asstItem);
  document.getElementById('chatEmptyState').hidden = true;
  const wrap = document.getElementById('chatMessages');
  wrap.appendChild(createChatRowEl(userItem));
  wrap.appendChild(createChatRowEl(asstItem));
  scrollChatToBottom(true);

  try {
    const payload = {
      request: text,
      inputChannel,
      clientRequestId,
    };
    if (state.nextTurnReasoningEffort) {
      payload.reasoningEffort = state.nextTurnReasoningEffort;
    }
    const ep = await apiJson('/api/butler/ask', {
      method: 'POST',
      body: JSON.stringify(payload),
    });
    settleAssistantItem(asstItem, ep);
    if (isInitSlash) {
      localStorage.setItem('miloco_onboard_dismissed', '1');
    }
    await Promise.allSettled([refreshWorldAndOverview(), refreshSituation()]);
    renderApprovalBanner();
    renderOnboardingBanner();
    if (state.tab === 'devices') renderDevicesView();
    if (state.engOpen && state.engTab === 'mind') renderEngineeringBody();
  } catch (err) {
    settleAssistantItem(asstItem, null, `抱歉，本轮请求遇到异常：${err.message}`);
  }
}

// ---------------- Engineering Mode X-Ray & Mind Inspector ----------------
function stopMjpegStreamsIn(container) {
  if (!container) return;
  container.querySelectorAll('img.mjpeg-live-img').forEach(img => {
    img.removeAttribute('src');
    img.src = '';
  });
}

function setEngineeringOpen(open) {
  const prevOpen = state.engOpen;
  state.engOpen = open;
  const panel = document.getElementById('engPanel');
  const btn = document.getElementById('engToggleBtn');
  if (!open && prevOpen) {
    stopMjpegStreamsIn(document.getElementById('engBody'));
    state.eyesRenderedCamSig = '';
  }
  panel.hidden = !open;
  btn.classList.toggle('active', open);
  btn.setAttribute('aria-pressed', String(open));
  if (open) {
    refreshEpisodesAndEvents().then(() => { if (state.engOpen && state.engTab !== 'eyes') renderEngineeringBody(); });
    refreshSituation().then(() => { if (state.engOpen && state.engTab === 'mind') renderEngineeringBody(); });
    refreshCamerasLive().then(() => {
      if (state.engOpen && state.engTab === 'eyes') {
        const nextSig = buildEyesCamSig();
        if (nextSig !== state.eyesRenderedCamSig) renderEngineeringBody(true);
        else updateEyesStatusInPlace();
      }
    });
    renderEngineeringBody(true);
  }
}

function buildEyesCamSig() {
  return (state.camerasLive || [])
    .map(c => `${c.cameraId}:${c.enabled ? 1 : 0}:${c.audioListening ? 1 : 0}:${state.pausedMjpegCams.has(c.cameraId) ? 1 : 0}`)
    .join('|');
}

function updateEyesStatusInPlace() {
  const body = document.getElementById('engBody');
  if (!body) return;
  for (const c of (state.camerasLive || [])) {
    const card = body.querySelector(`[data-eyes-cam="${CSS.escape(c.cameraId)}"]`);
    if (!card) continue;
    const stEl = card.querySelector('.eyes-cam-status');
    if (stEl) {
      stEl.style.color = c.connected ? 'var(--accent)' : 'var(--text-3)';
      stEl.textContent = c.connected ? `${c.protocol} · ${c.codec}` : (c.enabled ? (c.error || '连接中') : '未勾选接入');
    }
    const ageEl = card.querySelector('.eyes-cam-age');
    if (ageEl) {
      const age = c.lastFrameAtMs ? `${Math.max(0, Math.round((Date.now() - c.lastFrameAtMs) / 1000))}s 前` : '等待关键帧';
      ageEl.textContent = `机位 ID: ${c.cameraId} · 拾音: ${c.audioListening ? '已开' : '关'} · 最新帧: ${age}`;
    }
  }
}

function classifyEpisodeSpeechBadge(ep) {
  const acts = ep?.actionsTaken || [];
  if (acts.some(a => a.startsWith('ask_speaker(') || a.startsWith('voice_reply_speaker('))) {
    return `<span class="eng-badge cool">音箱播报</span>`;
  }
  if (acts.some(a => a.startsWith('scene:') || (a.includes('.') && a.includes('=') && !a.startsWith('QUEUED_APPROVAL:')))) {
    return `<span class="eng-badge accent">静默执行</span>`;
  }
  if (acts.some(a => a.startsWith('update_situation('))) {
    return `<span class="eng-badge warm">静默记录</span>`;
  }
  if (ep?.decision === 'ESCALATED') {
    return `<span class="eng-badge danger">紧急上报</span>`;
  }
  return `<span class="eng-badge">${esc(ep?.decision || 'NO_OP')}</span>`;
}

function renderEngineeringBody(forceRebuildEyes = false) {
  const body = document.getElementById('engBody');
  document.querySelectorAll('.eng-tab').forEach(b => b.classList.toggle('active', b.dataset.engTab === state.engTab));

  if (state.engTab !== 'eyes') {
    if (state.eyesRenderedCamSig) {
      stopMjpegStreamsIn(body);
      state.eyesRenderedCamSig = '';
    }
  }

  // TAB 1: 心智状态 (Living Situation State Inspector)
  if (state.engTab === 'mind') {
    const sit = state.situation;
    const paused = state.overview?.perceptionPaused === true;
    const rooms = sit ? Object.values(sit.roomSituations || {}) : [];
    const notes = sit?.conversationNotes || [];
    const tasks = sit?.ongoingTasks || [];
    const outreaches = sit?.recentOutreach || [];
    const deferred = sit?.deferredReminders || [];
    const activeApps = (state.world?.appliances || []).filter(a => a.phase && a.phase !== 'IDLE');

    const occBadge = (st) => {
      if (st === 'PRESENT') return `<span class="eng-badge accent">在场</span>`;
      if (st === 'RECENTLY_LEFT') return `<span class="eng-badge warm">刚离开</span>`;
      if (st === 'ABSENT') return `<span class="eng-badge">无人</span>`;
      return `<span class="eng-badge">未知</span>`;
    };

    body.innerHTML = `
      <div class="eng-card">
        <div class="eng-card-head">
          <span>管家实时心智板 (Living Situation)</span>
          <div style="display:flex;gap:6px;align-items:center">
            ${paused ? `<span class="eng-badge danger">感知已休眠</span>` : `<span class="eng-badge accent">24h 守候中</span>`}
            <button type="button" class="eng-mini-btn" id="engRefreshMindBtn">刷新</button>
          </div>
        </div>
        <div class="eng-meta">家庭作用域: ${esc(sit?.homeScopeId || 'home_default')} · 更新于: ${sit?.updatedAtMs ? fmtTime(sit.updatedAtMs) : '等待首次情景写入'}</div>
      </div>

      <div class="eng-card">
        <div class="eng-card-head"><span>各房间在场人物与活动</span><span class="eng-meta">${rooms.length} 间有记录</span></div>
        ${rooms.length ? rooms.map(r => `
          <div class="mind-room-row">
            <div style="display:flex;justify-content:space-between;align-items:center;gap:6px">
              <strong>${esc(r.roomName || r.roomId)}</strong>
              <div style="display:flex;gap:6px;align-items:center">${occBadge(r.occupancyState)}<span class="eng-meta">${r.updatedAtMs ? fmtTime(r.updatedAtMs) : ''}</span></div>
            </div>
            <div class="mind-people-strip">
              ${(r.presentPeople || []).length ? r.presentPeople.map(p => `<span class="eng-badge cool">${esc(p)}</span>`).join('') : `<span class="eng-meta">人物待确认</span>`}
            </div>
            <div class="eng-meta">${esc(r.activitySummary || '暂无活动备注')}</div>
          </div>
        `).join('') : `<div class="eng-meta">暂无房间人物情景记录（开启机位看图或日常对话 90 秒后自动归并）。</div>`}
      </div>

      <div class="eng-card">
        <div class="eng-card-head"><span>进行中的家务与厨电状态</span><span class="eng-meta">${tasks.length + activeApps.length} 项</span></div>
        ${(tasks.length || activeApps.length) ? `
          ${activeApps.map(a => `<div class="eng-feed-row" style="margin-top:6px"><span class="eng-badge warm">${esc(a.phase)}</span> <strong>${esc(a.deviceName || a.deviceId)}</strong> ${a.temperatureC != null ? `腔温 ${Math.round(a.temperatureC)}°C` : ''}${a.targetTempC != null ? ` / 目标 ${Math.round(a.targetTempC)}°C` : ''}</div>`).join('')}
          ${tasks.map(t => `<div class="eng-feed-row" style="margin-top:6px">${esc(t)}</div>`).join('')}
        ` : `<div class="eng-meta">当前无进行中的加热/家务任务。</div>`}
      </div>

      <div class="eng-card">
        <div class="eng-card-head"><span>近期吸收的家庭对话脉络</span><span class="eng-meta">${notes.length} 条</span></div>
        ${notes.length ? notes.slice(-8).reverse().map(n => `
          <div class="eng-feed-row" style="margin-top:6px">
            <span class="eng-feed-ts">${fmtTime(n.timestampMs)}</span>
            ${n.speakersHint ? `<span class="eng-badge">${esc(n.speakersHint)}</span> ` : ''}
            <span>${esc(n.summary)}</span>
          </div>
        `).join('') : `<div class="eng-meta">听到客厅/书房日常聊天时，管家会默默把脉络沉淀于此而不打断聊天。</div>`}
      </div>

      <div class="eng-card">
        <div class="eng-card-head"><span>主动关怀冷却与无人在家暂缓提醒</span><span class="eng-meta">冷却 ${outreaches.length} · 暂缓 ${deferred.length}</span></div>
        ${outreaches.slice(-5).reverse().map(o => `<div class="eng-feed-row" style="margin-top:6px"><span class="eng-feed-ts">${fmtTime(o.sentAtMs)}</span><span class="eng-badge warm">${esc(o.topicKey)}</span> ${esc(o.summary)}</div>`).join('')}
        ${deferred.map(d => `<div class="eng-feed-row" style="margin-top:6px"><span class="eng-badge danger">人不在已暂缓</span> <strong>${esc(d.title)}</strong> · ${esc(d.instruction)}</div>`).join('')}
        ${(!outreaches.length && !deferred.length) ? `<div class="eng-meta">暂无冷却或暂缓中的提醒。</div>` : ''}
      </div>
    `;

    body.querySelector('#engRefreshMindBtn')?.addEventListener('click', async () => {
      await Promise.allSettled([refreshSituation(), refreshWorldAndOverview()]);
      renderEngineeringBody();
      showToast('心智状态已刷新');
    });
    return;
  }

  // TAB 2: 视觉机位 (Smooth Live MJPEG Stream — ZERO 3s innerHTML flicker!)
  if (state.engTab === 'eyes') {
    const sig = buildEyesCamSig();
    if (!forceRebuildEyes && sig === state.eyesRenderedCamSig && body.querySelector('[data-eyes-cam]')) {
      updateEyesStatusInPlace();
      return;
    }
    stopMjpegStreamsIn(body);
    state.eyesRenderedCamSig = sig;
    const cams = state.camerasLive || [];
    if (!cams.length) {
      body.innerHTML = `<div class="eng-card"><div class="eng-meta">未在当前住宅发现米家摄像头。</div></div>`;
      return;
    }

    body.innerHTML = cams.map(c => {
      const paused = state.pausedMjpegCams.has(c.cameraId);
      const streamUrl = `/api/cameras/${encodeURIComponent(c.cameraId)}/stream.mjpg?s=${Date.now()}`;
      const snapUrl = `/api/cameras/${encodeURIComponent(c.cameraId)}/snapshot.jpg?t=${Date.now()}`;
      const age = c.lastFrameAtMs ? `${Math.max(0, Math.round((Date.now() - c.lastFrameAtMs) / 1000))}s 前` : '等待关键帧';
      return `
        <div class="eng-card" data-eyes-cam="${esc(c.cameraId)}">
          <div class="eng-card-head">
            <span>${esc(c.name)}</span>
            <span class="eng-meta eyes-cam-status" style="color:${c.connected ? 'var(--accent)' : 'var(--text-3)'}">${c.connected ? `${esc(c.protocol)} · ${esc(c.codec)}` : (c.enabled ? esc(c.error || '连接中') : '未勾选接入')}</span>
          </div>
          <div class="eng-meta eyes-cam-age">机位 ID: ${esc(c.cameraId)} · 拾音: ${c.audioListening ? '已开' : '关'} · 最新帧: ${age}</div>
          ${c.enabled ? `
            <div class="mjpeg-stage">
              <span class="mjpeg-live-pill ${paused ? 'paused' : ''}"><i></i>${paused ? '已暂停' : 'MJPEG 实时流'}</span>
              ${paused
                ? `<div class="mjpeg-placeholder"><span>实时画面流已暂停（省流）</span><button type="button" class="eng-mini-btn" data-mjpeg-toggle="${esc(c.cameraId)}">恢复实时画面</button></div>`
                : `<img class="mjpeg-live-img" src="${esc(streamUrl)}" alt="${esc(c.name)}" data-cam-id="${esc(c.cameraId)}" data-cam-name="${esc(c.name)}" />
                   <div class="mjpeg-placeholder" hidden><span>实时流暂未出图或已断开</span><button type="button" class="eng-mini-btn" data-mjpeg-retry="${esc(c.cameraId)}">重新拉流</button></div>`
              }
            </div>
            <div class="eng-toolbar" style="margin-top:8px">
              <div style="display:flex;gap:6px;flex-wrap:wrap">
                <button type="button" class="eng-mini-btn" data-mjpeg-toggle="${esc(c.cameraId)}">${paused ? '恢复流' : '暂停流'}</button>
                <button type="button" class="eng-mini-btn" data-snap-zoom="${esc(snapUrl)}" data-snap-name="${esc(c.name)}">抓拍放大</button>
                <button type="button" class="eng-mini-btn" data-edit-mask="${esc(c.cameraId)}">隐私遮罩</button>
              </div>
              <div style="display:flex;gap:6px">
                <button type="button" class="eng-mini-btn ${c.audioListening ? 'active' : ''}" data-eye-aud="${esc(c.cameraId)}" data-eye-aud-cur="${c.audioListening ? '1' : '0'}">${c.audioListening ? '拾音开' : '拾音关'}</button>
                <button type="button" class="eng-mini-btn" data-eye-disable="${esc(c.cameraId)}">停用</button>
              </div>
            </div>
          ` : `
            <div class="eng-toolbar" style="margin-top:8px">
              <span class="eng-meta">开启接入后直接在此看局域网实时流</span>
              <button type="button" class="eng-mini-btn active" data-eye-enable="${esc(c.cameraId)}">接入画面</button>
            </div>
          `}
        </div>
      `;
    }).join('');

    body.querySelectorAll('img.mjpeg-live-img').forEach(img => {
      img.addEventListener('error', () => {
        img.hidden = true;
        const ph = img.parentElement?.querySelector('.mjpeg-placeholder');
        if (ph) ph.hidden = false;
      });
      img.addEventListener('click', () => {
        const cid = img.dataset.camId;
        openLightbox(`/api/cameras/${encodeURIComponent(cid)}/snapshot.jpg?t=${Date.now()}`, `${img.dataset.camName || cid} 实时抓拍`);
      });
    });
    body.querySelectorAll('[data-mjpeg-retry]').forEach(btn => {
      btn.addEventListener('click', () => {
        const card = btn.closest('[data-eyes-cam]');
        const img = card?.querySelector('img.mjpeg-live-img');
        const ph = card?.querySelector('.mjpeg-placeholder');
        if (img && ph) {
          ph.hidden = true;
          img.hidden = false;
          img.src = `/api/cameras/${encodeURIComponent(btn.dataset.mjpegRetry)}/stream.mjpg?s=${Date.now()}`;
        }
      });
    });
    body.querySelectorAll('[data-mjpeg-toggle]').forEach(btn => {
      btn.addEventListener('click', () => {
        const cid = btn.dataset.mjpegToggle;
        if (state.pausedMjpegCams.has(cid)) state.pausedMjpegCams.delete(cid);
        else state.pausedMjpegCams.add(cid);
        renderEngineeringBody(true);
      });
    });
    body.querySelectorAll('[data-snap-zoom]').forEach(btn => {
      btn.addEventListener('click', () => {
        const base = btn.dataset.snapZoom.split('?')[0];
        openLightbox(`${base}?t=${Date.now()}`, `${btn.dataset.snapName} 实时抓拍`);
      });
    });
    body.querySelectorAll('[data-edit-mask]').forEach(btn => {
      btn.addEventListener('click', () => openPrivacyAndMaskSheet(btn.dataset.editMask));
    });
    body.querySelectorAll('[data-eye-enable]').forEach(btn => {
      btn.addEventListener('click', async () => {
        try {
          await apiJson(`/api/cameras/${encodeURIComponent(btn.dataset.eyeEnable)}/access`, {
            method: 'POST',
            body: JSON.stringify({ enabled: true, audioListening: false }),
          });
          await refreshCamerasLive();
          renderEngineeringBody(true);
          showToast('已接入摄像头实时画面');
        } catch (e) { showToast(e.message); }
      });
    });
    body.querySelectorAll('[data-eye-disable]').forEach(btn => {
      btn.addEventListener('click', async () => {
        try {
          await apiJson(`/api/cameras/${encodeURIComponent(btn.dataset.eyeDisable)}/access`, {
            method: 'POST',
            body: JSON.stringify({ enabled: false, audioListening: false }),
          });
          await refreshCamerasLive();
          renderEngineeringBody(true);
          showToast('已停止摄像头画面连接');
        } catch (e) { showToast(e.message); }
      });
    });
    body.querySelectorAll('[data-eye-aud]').forEach(btn => {
      btn.addEventListener('click', async () => {
        const nextAud = btn.dataset.eyeAudCur !== '1';
        try {
          await apiJson(`/api/cameras/${encodeURIComponent(btn.dataset.eyeAud)}/access`, {
            method: 'POST',
            body: JSON.stringify({ enabled: true, audioListening: nextAud }),
          });
          await refreshCamerasLive();
          renderEngineeringBody(true);
          showToast(nextAud ? '已开启本地离线拾音' : '已关闭拾音');
        } catch (e) { showToast(e.message); }
      });
    });
    return;
  }

  // TAB 3: 推理与实图 (Unified Gemma 4 FastQA Traces + Turn Context Preview + Effort Selector + Copy JSON)
  if (state.engTab === 'traces') {
    const hw = state.decisionsOverview?.hardware;
    const fastQaOn = Boolean(state.decisionsOverview?.fastQaEnabled || state.aiSettings?.fastQaEnabled);
    const activeAccel = hw?.activeAccelerator || state.aiSettings?.nativeActiveAccelerator || '未载入本地模型（纯云端）';
    const loadedModel = hw?.loadedButlerModelFile || state.aiSettings?.nativeModelLoaded || '';
    const recentTraces = state.decisionsOverview?.traces || [];

    const hwCard = `
      <div class="eng-card">
        <div class="eng-card-head">
          <span style="white-space:nowrap">统一 FastQA 决策底座</span>
          <span class="fqa-hw-pill ${fastQaOn ? 'ok' : ''}" title="${esc(activeAccel)}">${esc(formatCompactAccelerator(activeAccel))}</span>
        </div>
        <div class="fqa-hw-row">
          ${loadedModel ? `<span class="fqa-hw-pill ok">${esc(loadedModel)}</span>` : ''}
          <span class="fqa-hw-pill ${(hw?.mtmdAudioReady || state.aiSettings?.mtmdAudioReady) ? 'ok' : ''}">mtmd 音频</span>
          <span class="fqa-hw-pill ${(hw?.mtmdVisionReady || state.aiSettings?.mtmdVisionReady) ? 'ok' : ''}">mtmd 视觉</span>
          <span class="fqa-hw-pill ${(hw?.mtpSpeculativeReady || state.aiSettings?.mtpSpeculativeReady) ? 'ok' : ''}">MTP 投机加速</span>
        </div>
        ${recentTraces.length ? `
          <details open style="margin-top:8px">
            <summary class="eng-meta" style="cursor:pointer">最近 FastQA 快问快答决策流（${recentTraces.length} 条，含静默决策）</summary>
            ${recentTraces.slice(0, 8).map(tr => renderFastQaTraceCard(tr)).join('')}
          </details>
        ` : `<div class="eng-meta" style="margin-top:6px">尚无 FastQA 决策记录；收到音频、视觉或传感器事件后将实时展示概率条与路由结论。</div>`}
      </div>
    `;

    const effortBar = `
      <div class="eng-card">
        <div class="eng-toolbar">
          <span class="eng-meta">下轮对话思考深度覆盖</span>
          <div style="display:flex;gap:6px;align-items:center">
            <select id="engTurnEffortSel" class="mi-select" style="height:28px;font-size:12px">
              <option value="" ${state.nextTurnReasoningEffort === '' ? 'selected' : ''}>跟随全局</option>
              <option value="none" ${state.nextTurnReasoningEffort === 'none' ? 'selected' : ''}>none</option>
              <option value="low" ${state.nextTurnReasoningEffort === 'low' ? 'selected' : ''}>low</option>
              <option value="medium" ${state.nextTurnReasoningEffort === 'medium' ? 'selected' : ''}>medium</option>
              <option value="high" ${state.nextTurnReasoningEffort === 'high' ? 'selected' : ''}>high</option>
            </select>
            ${state.episodes.length ? `<button type="button" class="eng-mini-btn" id="engCopyTraceBtn">复制 JSON</button>` : ''}
          </div>
        </div>
      </div>
    `;
    if (!state.episodes.length) {
      body.innerHTML = hwCard + effortBar + `<div class="eng-card"><div class="eng-meta">暂无对话或巡检推理记录，发送一条消息后可在此查看完整推理链与实际送图。</div></div>`;
      body.querySelector('#engTurnEffortSel')?.addEventListener('change', (ev) => { state.nextTurnReasoningEffort = ev.target.value; });
      return;
    }
    const selEp = state.episodes.find(e => e.episodeId === state.selectedEpisodeId) || state.episodes[0];
    state.selectedEpisodeId = selEp.episodeId;

    const chipsHtml = `<div class="eng-ep-strip">${state.episodes.slice(0, 12).map(e => {
      const label = (e.userPrompt || e.auditSummary || e.episodeId).slice(0, 14);
      return `<button type="button" class="eng-ep-chip ${e.episodeId === selEp.episodeId ? 'active' : ''}" data-ep-pick="${esc(e.episodeId)}">${esc(label)}</button>`;
    }).join('')}</div>`;

    const cacheRate = selEp.usage?.promptTokens > 0
      ? Math.round((selEp.usage.cachedPromptTokens / selEp.usage.promptTokens) * 100)
      : 0;

    let stepsHtml = `
      <div class="eng-card">
        <div class="eng-card-head">
          <span>${esc(selEp.modelUsed || 'gpt-6.1-terra')} ${classifyEpisodeSpeechBadge(selEp)}</span>
          <span class="eng-meta">${selEp.latencyMs ? `${(selEp.latencyMs / 1000).toFixed(2)}s` : ''} · effort=${esc(selEp.reasoningEffortUsed || '-')}</span>
        </div>
        <div class="eng-meta">Prompt ${selEp.usage?.promptTokens || 0} (Cache ${cacheRate}%) · Completion ${selEp.usage?.completionTokens || 0} · Steps ${selEp.stepsUsed || 0}</div>
        ${selEp.decisionTrace ? renderFastQaTraceCard(selEp.decisionTrace) : ''}
        ${selEp.userPrompt ? `<div class="eng-code">输入：${esc(selEp.userPrompt)}</div>` : ''}
        ${selEp.contextBreakdown ? `
          <details style="margin-top:6px">
            <summary class="eng-meta" style="cursor:pointer">完整 Context 构成（${esc(selEp.contextBreakdown.inputChannel)} · 角色 ${esc(selEp.contextBreakdown.callerRole)} · 历史 ${selEp.contextBreakdown.historyTurnCount || 0} 轮 · 工具 ${(selEp.contextBreakdown.toolDeclarations || []).length} 个 · 约 ${selEp.contextBreakdown.estimatedPromptChars || 0} 字）</summary>
            <details style="margin:6px 0 0 10px"><summary class="eng-meta" style="cursor:pointer">1. System Prompt & 房屋图谱（${(selEp.contextBreakdown.systemPrompt || '').length} 字）</summary><div class="eng-code">${esc(selEp.contextBreakdown.systemPrompt || '')}</div></details>
            <details style="margin:6px 0 0 10px"><summary class="eng-meta" style="cursor:pointer">2. 挂载 Tools（${(selEp.contextBreakdown.toolDeclarations || []).length} 个）</summary><div class="eng-code">${esc((selEp.contextBreakdown.toolDeclarations || []).join(', '))}</div></details>
            <details style="margin:6px 0 0 10px"><summary class="eng-meta" style="cursor:pointer">3. 家庭档案 / 家规 / 记忆 / 情景认知</summary><div class="eng-code">${esc(selEp.contextBreakdown.householdAndMemoryBlock || '（空）')}</div></details>
            <details style="margin:6px 0 0 10px"><summary class="eng-meta" style="cursor:pointer">4. 历史会话与 KV-Cache 边界（${selEp.contextBreakdown.historyTurnCount || 0} 轮 · hash=${esc(selEp.contextBreakdown.kvPrefixHash || '-')}）</summary><div class="eng-code">${esc(selEp.contextBreakdown.historyPreview || '（无前序历史轮次）')}</div></details>
            <details style="margin:6px 0 0 10px"><summary class="eng-meta" style="cursor:pointer">5. 本轮实时快照与输入增量</summary><div class="eng-code">${esc(selEp.contextBreakdown.currentTurnDelta || '')}</div></details>
            ${(selEp.contextBreakdown.attachedMediaRefs || []).length ? `<div class="eng-code" style="margin:6px 0 0 10px">6. 实际送入媒体：${esc(selEp.contextBreakdown.attachedMediaRefs.join(', '))}</div>` : ''}
          </details>
        ` : (selEp.turnContextPreview ? `<details style="margin-top:6px"><summary class="eng-meta" style="cursor:pointer">本轮增量上下文预览（前 4000 字，${selEp.turnContextPreview.length} 字）</summary><div class="eng-code">${esc(selEp.turnContextPreview)}</div></details>` : '')}
      </div>
    `;

    for (const st of (selEp.stepTraces || [])) {
      let toolsHtml = '';
      for (const tc of (st.toolCalls || [])) {
        let evidenceImgHtml = '';
        if (tc.evidenceCameraId && tc.evidenceFrameId) {
          const imgUrl = `/api/media/frames/${encodeURIComponent(tc.evidenceCameraId)}/${encodeURIComponent(tc.evidenceFrameId)}`;
          const kb = tc.evidenceBytesSize ? `${(tc.evidenceBytesSize / 1024).toFixed(1)} KB` : '';
          evidenceImgHtml = `
            <div class="eng-evidence-wrap" data-lightbox-src="${esc(imgUrl)}" data-lightbox-cap="送入 ${esc(st.modelUsed)} 的真实摄像头画面 · ${esc(tc.evidenceCameraId)} (${esc(kb)})">
              <img class="eng-evidence-img" src="${esc(imgUrl)}" alt="送入大模型的真实画面" width="320" height="180" loading="lazy" />
              <div class="eng-evidence-bar">
                <span>实际送图证据 (${esc(tc.evidenceCameraId)})</span>
                <span>${esc(kb)} · 点击放大</span>
              </div>
            </div>
          `;
        }
        toolsHtml += `
          <div style="margin-top:8px;padding-top:8px;border-top:0.5px solid var(--line)">
            <div class="eng-card-head" style="margin-bottom:3px">
              <span style="color:${tc.succeeded ? 'var(--accent)' : 'var(--danger)'}">${esc(tc.toolName)}</span>
              <span class="eng-meta">${tc.durationMs}ms · ${tc.succeeded ? 'OK' : 'FAIL'}</span>
            </div>
            <div class="eng-code">入参: ${esc(tc.argumentsJson)}\n回执: ${esc(tc.resultText)}</div>
            ${evidenceImgHtml}
          </div>
        `;
      }
      stepsHtml += `
        <div class="eng-card">
          <div class="eng-card-head">
            <span>Step ${st.stepIndex} · ${esc(st.modelUsed)}</span>
            <span class="eng-meta">${st.llmLatencyMs}ms · ${esc(st.finishReason)}</span>
          </div>
          ${st.reasoningContent ? `<details><summary class="eng-meta" style="cursor:pointer">思考过程 (${st.reasoningContent.length} 字)</summary><div class="eng-code">${esc(st.reasoningContent)}</div></details>` : ''}
          ${toolsHtml}
        </div>
      `;
    }

    body.innerHTML = hwCard + effortBar + chipsHtml + stepsHtml;
    body.querySelector('#engTurnEffortSel')?.addEventListener('change', (ev) => {
      state.nextTurnReasoningEffort = ev.target.value;
      showToast(ev.target.value ? `下轮将使用 reasoning=${ev.target.value}` : '已恢复跟随全局思考深度');
    });
    body.querySelector('#engCopyTraceBtn')?.addEventListener('click', async () => {
      try {
        await navigator.clipboard.writeText(JSON.stringify(selEp, null, 2));
        showToast('已复制完整 JSON Trace');
      } catch (_) {
        showToast('浏览器未授权剪贴板写入');
      }
    });
    body.querySelectorAll('[data-ep-pick]').forEach(b => {
      b.addEventListener('click', () => {
        state.selectedEpisodeId = b.dataset.epPick;
        renderEngineeringBody();
      });
    });
    body.querySelectorAll('[data-lightbox-src]').forEach(el => {
      el.addEventListener('click', () => openLightbox(el.dataset.lightboxSrc, el.dataset.lightboxCap));
    });
    return;
  }

  // TAB 4: 听觉流 (Zero-Model AdaptiveAcousticGate + Browser Ambient Mic WS /ws/audio-in + Native Gemma 4 Audio)
  if (state.engTab === 'ears') {
    const audioEvs = state.events.filter(e => e.modality === 'AUDIO');
    const engineName = state.aiSettings?.asrEngine || 'gemma4-e4b-mtmd-native-audio';
    const hostMic = state.aiSettings?.hostMicDevice || '';
    const meter = state.decisionsOverview?.acousticMeter;
    const secureMicOk = Boolean(window.isSecureContext && navigator.mediaDevices && navigator.mediaDevices.getUserMedia);
    const rooms = (state.world?.rooms || []).map(r => ({ id: r.roomId, name: r.roomName || r.roomId }));
    if (!rooms.length) rooms.push({ id: 'living_room', name: '客厅' });
    const m = state.browserMic;
    const meterPct = Math.max(0, Math.min(100, Math.round((((m.active ? m.dbfs : (meter?.dbfs ?? -96)) + 72) / 72) * 100)));

    body.innerHTML = `
      <div class="eng-card">
        <div class="eng-card-head">
          <span>零模型声学门控 & 原生听觉</span>
          <span class="fqa-hw-pill ok">${esc(engineName)}</span>
        </div>
        <div class="eng-meta">纯代码自适应噪底门控 + 40ms 撞击瞬态直通，切段后直接喂入 Gemma 4 E4B 原生音频 FastQA，无需唤醒词即可区分旁听、控家与呼救；原始 PCM 仅驻留易失内存 90 秒不落盘。</div>
        <div class="fqa-hw-row">
          <span class="fqa-hw-pill ${hostMic ? 'ok' : ''}">宿主本机麦：${esc(hostMic || '未配置 (--mic-device)')}</span>
          ${meter ? `<span class="fqa-hw-pill">门控底噪 ${Math.round(meter.noiseFloorRms || 0)} RMS</span>` : ''}
        </div>
      </div>
      <div class="eng-card">
        <div class="eng-card-head">
          <span>浏览器环境麦（WS /ws/audio-in）</span>
          <span class="fqa-hw-pill ${m.active ? 'ok' : secureMicOk ? '' : 'warn'}">${m.active ? '推流中 16kHz' : secureMicOk ? '安全上下文就绪' : '需 HTTPS / --tls'}</span>
        </div>
        <div class="eng-toolbar" style="margin-top:8px">
          <select id="browserMicRoomSel" class="mi-select" style="height:30px;font-size:12px" ${m.active ? 'disabled' : ''}>
            ${rooms.map(r => `<option value="${esc(r.id)}" ${r.id === m.roomId ? 'selected' : ''}>${esc(r.name)}</option>`).join('')}
          </select>
          <button type="button" id="browserMicToggleBtn" class="eng-mini-btn ${m.active ? 'active' : ''}" ${!secureMicOk ? 'disabled' : ''}>
            ${m.active ? '停止浏览器麦' : '开启浏览器环境麦'}
          </button>
        </div>
        ${!secureMicOk ? `<div class="mic-hint-box">局域网浏览器麦需启用 --tls，或通过 --mic-device 使用宿主本机麦</div>` : `
          <div class="mic-meter-wrap">
            <div class="mic-meter-bar"><div id="browserMicMeterFill" class="mic-meter-fill" style="width:${meterPct}%"></div></div>
            <div id="browserMicMeterText" class="eng-meta">${m.active ? `${m.dbfs.toFixed(1)} dBFS · ${m.speaking ? '检出人声/响动' : '静默监听'}` : '点击开启后将实时采集 16kHz 单声道音频送入声学门控'}</div>
          </div>
        `}
        ${m.error ? `<div class="mic-hint-box" style="color:var(--danger)">${esc(m.error)}</div>` : ''}
      </div>
      ${audioEvs.length ? audioEvs.slice(0, 30).map(e => `
        <div class="eng-feed-row">
          <span class="eng-feed-ts">${fmtTime(e.eventTimeMs)}</span>
          <span>${esc(e.summary)}</span>
        </div>
      `).join('') : `<div class="eng-card"><div class="eng-meta">暂无听觉事件记录。</div></div>`}
    `;
    body.querySelector('#browserMicRoomSel')?.addEventListener('change', (ev) => {
      state.browserMic.roomId = ev.target.value;
    });
    body.querySelector('#browserMicToggleBtn')?.addEventListener('click', async () => {
      if (state.browserMic.active) {
        stopBrowserAmbientMic();
        showToast('已关闭浏览器环境麦');
      } else {
        await startBrowserAmbientMic(state.browserMic.roomId);
        if (state.browserMic.active) showToast('已开启浏览器环境麦（16kHz PCM 推流）');
      }
      renderEngineeringBody();
    });
    return;
  }

  // TAB 5: 设备增量 (Ambient Sensors + Kitchen Appliance State Machine separated!)
  if (state.engTab === 'nerves') {
    const iotEvs = state.events.filter(e => e.modality === 'IOT_STATE' || e.modality === 'IOT_TELEMETRY' || e.modality === 'HUMAN_OVERRIDE');
    const apps = state.world?.appliances || [];
    const lastPoll = state.miotStatus?.lastSyncAtMs ? fmtTime(state.miotStatus.lastSyncAtMs) : '--:--';
    body.innerHTML = `
      <div class="eng-card">
        <div class="eng-card-head"><span>实时设备状态增量流</span><span class="eng-meta">最近轮询 ${lastPoll}</span></div>
        <div class="eng-meta">页面打开期间每 4 秒自适应增量拉取全屋设备属性；厨电腔体温度（appliance_temp）与环境室温已完全隔离，不再误报厨房高温。</div>
      </div>
      ${apps.length ? `
        <div class="eng-card">
          <div class="eng-card-head"><span>厨电 / 家电状态机</span><span class="eng-meta">${apps.length} 台</span></div>
          ${apps.map(a => `
            <div class="eng-feed-row" style="margin-top:6px">
              <span class="eng-badge ${a.phase === 'RUNNING' ? 'warm' : a.phase === 'JUST_FINISHED' ? 'accent' : ''}">${esc(a.phase)}</span>
              <strong>${esc(a.deviceName || a.deviceId)}</strong>
              ${a.temperatureC != null ? ` · 腔温 ${Math.round(a.temperatureC)}°C` : ''}${a.targetTempC != null ? ` / 目标 ${Math.round(a.targetTempC)}°C` : ''}
            </div>
          `).join('')}
        </div>
      ` : ''}
      ${iotEvs.length ? iotEvs.slice(0, 40).map(e => `
        <div class="eng-feed-row">
          <span class="eng-feed-ts">${fmtTime(e.eventTimeMs)}</span>
          <span>${esc(e.summary)}</span>
        </div>
      `).join('') : `<div class="eng-card"><div class="eng-meta">暂无设备属性变化记录，试着开关一盏过道灯观察实时捕获。</div></div>`}
    `;
  }
}

// ---------------- TAB 1: 米家 (1:1 Mi Home Devices) ----------------
function getRoomDisplayName(roomId) {
  const r = state.world?.topology?.rooms?.find(x => x.id === roomId) || state.world?.rooms?.find(x => x.roomId === roomId);
  return r?.name || r?.roomName || roomId;
}

function renderDevicesView() {
  const world = state.world;
  if (!world) return;

  document.getElementById('homeTitleText').textContent = getActiveHomeDisplayName();
  document.getElementById('houseModeChipBtn').textContent = HOUSE_MODE_LABELS[world.houseMode] || '在家';

  // Single-line compact environment strip (fits cleanly in 390px!) — strictly CLIMATE_SENSOR only so kitchen ovens never skew indoor temp!
  const allDevices = world.rooms.flatMap(r => r.devices || []);
  const temps = [];
  const hums = [];
  for (const d of allDevices) {
    if (d.category !== 'CLIMATE_SENSOR') continue;
    if (typeof d.properties?.temperature === 'number') temps.push(d.properties.temperature);
    if (typeof d.properties?.humidity === 'number') hums.push(d.properties.humidity);
  }
  const avgTemp = temps.length ? (temps.reduce((a, b) => a + b, 0) / temps.length).toFixed(1) : null;
  const avgHum = hums.length ? Math.round(hums.reduce((a, b) => a + b, 0) / hums.length) : null;
  document.getElementById('envIndoorText').textContent = avgTemp
    ? `室内 ${avgTemp}°C${avgHum != null ? ` · ${avgHum}%` : ''}`
    : `在线 ${allDevices.filter(d => d.online).length}/${allDevices.length}`;

  if (state.weather) {
    const cityShort = (state.weather.locationLabel || '').split('·')[0];
    document.getElementById('envOutdoorText').textContent = `${cityShort} ${Math.round(state.weather.currentTempC)}°C ${state.weather.currentConditionLabel}`;
  } else {
    document.getElementById('envOutdoorText').textContent = '室外天气同步中';
  }

  // Horizontal plain-text Room Tabs (1:1 Mi Home)
  const roomsWithDevs = world.rooms.filter(r => (r.devices || []).length > 0);
  const tabsEl = document.getElementById('roomTabsBar');
  const tabDefs = [{ id: 'ALL', name: '全屋' }, ...roomsWithDevs.map(r => ({ id: r.roomId, name: r.roomName }))];
  if (!tabDefs.some(t => t.id === state.selectedRoom)) state.selectedRoom = 'ALL';
  tabsEl.innerHTML = tabDefs.map(t => `
    <button type="button" class="room-tab ${state.selectedRoom === t.id ? 'active' : ''}" data-room-id="${esc(t.id)}">${esc(t.name)}</button>
  `).join('');
  tabsEl.querySelectorAll('.room-tab').forEach(btn => {
    btn.addEventListener('click', () => {
      state.selectedRoom = btn.dataset.roomId;
      renderDevicesView();
    });
  });

  // Device Cards (Sort: online ON first -> online OFF -> offline, keeping Mi Home natural order)
  let list = state.selectedRoom === 'ALL'
    ? allDevices
    : (world.rooms.find(r => r.roomId === state.selectedRoom)?.devices || []);

  list = [...list].sort((a, b) => {
    const score = d => !d.online ? 3 : isDeviceVisuallyOn(d) ? 0 : 1;
    return score(a) - score(b);
  });

  const grid = document.getElementById('deviceGrid');
  if (!list.length) {
    grid.innerHTML = `<div style="grid-column:1/-1;text-align:center;padding:48px 16px;color:var(--text-3)">该房间暂无设备</div>`;
    return;
  }

  const camStatusByDid = new Map((state.camerasLive || []).map(c => [c.did, c]));
  grid.innerHTML = list.map(dev => renderDeviceCardHtml(dev, camStatusByDid)).join('');

  grid.querySelectorAll('.power-btn').forEach(btn => {
    btn.addEventListener('click', async (ev) => {
      ev.stopPropagation();
      const did = btn.dataset.did;
      const dev = allDevices.find(d => d.id === did);
      if (dev) await toggleDevicePowerOptimistic(dev);
    });
  });

  grid.querySelectorAll('.device-card').forEach(card => {
    card.addEventListener('click', () => {
      const dev = allDevices.find(d => d.id === card.dataset.did);
      if (dev) openDeviceDetailSheet(dev);
    });
  });
}

function isDeviceControllablePower(dev) {
  const w = dev.writableProperties || [];
  return w.includes('on') || w.some(p => p.startsWith('switch_'));
}

function isDeviceVisuallyOn(dev) {
  if (!dev.online) return false;
  if (dev.category === 'CAMERA') {
    const cam = (state.camerasLive || []).find(c => c.did === dev.id);
    return !!(cam?.enabled);
  }
  if (dev.category === 'CLIMATE_SENSOR' || dev.category === 'PRESENCE_RADAR' || dev.category === 'CONTACT_SENSOR') {
    return true; // Active live sensor stays crisp white!
  }
  const props = dev.properties || {};
  if (props.on === true) return true;
  const swKeys = Object.keys(props).filter(k => k.startsWith('switch_'));
  if (swKeys.length && swKeys.some(k => props[k] === true)) return true;
  return false;
}

function deviceIconSvg(cat) {
  return ICONS[cat] || ICONS.SENSOR;
}

function deviceToneClass(cat) {
  if (cat === 'LIGHT') return 'tone-light';
  if (cat === 'AIR_CONDITIONER' || cat === 'CLIMATE_SENSOR') return 'tone-cool';
  return 'tone-teal';
}

function renderDeviceCardHtml(dev, camStatusByDid) {
  const on = isDeviceVisuallyOn(dev);
  const stateCls = !dev.online ? 'state-offline' : (on ? 'state-on' : 'state-off');
  const tone = deviceToneClass(dev.category);
  const busy = state.pendingDeviceBusy.has(dev.id);
  const props = dev.properties || {};
  const roomName = getRoomDisplayName(dev.roomId);

  let topRightHtml = '';
  let subText = roomName;

  if (!dev.online) {
    topRightHtml = `<span class="offline-badge">离线</span>`;
    subText = `${roomName} · 设备离线`;
  } else if (dev.category === 'CLIMATE_SENSOR') {
    const t = typeof props.temperature === 'number' ? `${props.temperature.toFixed(1)}°` : '--';
    topRightHtml = `<div class="sensor-reading">${t}</div>`;
    subText = typeof props.humidity === 'number' ? `${roomName} · 湿度 ${Math.round(props.humidity)}%` : roomName;
  } else if (dev.category === 'PRESENCE_RADAR') {
    topRightHtml = `<div class="sensor-reading" style="font-size:14px;color:${props.presence ? 'var(--accent)' : 'var(--text-2)'}">${props.presence ? '有人' : '无人'}</div>`;
    subText = `${roomName} · 人在传感`;
  } else if (dev.category === 'CAMERA') {
    const cam = camStatusByDid.get(dev.id);
    topRightHtml = cam?.enabled
      ? `<span class="cam-live-dot" title="${cam.connected ? '实时流已连' : '连接中'}"></span>`
      : `<span class="offline-badge">未接入</span>`;
    subText = cam?.enabled
      ? `${roomName} · ${cam.connected ? '已接入画面' : '连接中'}${cam.audioListening ? '+拾音' : ''}`
      : `${roomName} · 点击接入`;
  } else if (dev.category === 'SPEAKER') {
    topRightHtml = `<span class="offline-badge" style="color:var(--accent)">可播报</span>`;
    subText = `${roomName} · 点击播报`;
  } else if (dev.category === 'KITCHEN_APPLIANCE') {
    const appTemp = typeof props.appliance_temp === 'number' ? props.appliance_temp : (typeof props.temperature === 'number' ? props.temperature : null);
    const tgt = typeof props.target_temp === 'number' ? props.target_temp : null;
    if (appTemp != null && appTemp >= 48) {
      topRightHtml = `<div class="sensor-reading" style="color:var(--light-on)">${Math.round(appTemp)}°</div>`;
      subText = tgt != null ? `${roomName} · 加热中 (目标 ${Math.round(tgt)}°)` : `${roomName} · 加热中`;
    } else {
      topRightHtml = `<span class="offline-badge">厨电</span>`;
      subText = `${roomName} · 待机在线`;
    }
  } else if (isDeviceControllablePower(dev)) {
    topRightHtml = `
      <button type="button" class="power-btn ${on ? `is-on ${tone}` : ''} ${busy ? 'is-busy' : ''}" data-did="${esc(dev.id)}" ${busy ? 'disabled' : ''} aria-label="开关 ${esc(dev.name)}">
        ${busy ? ICONS.spinner : ICONS.power}
      </button>
    `;
    const gangs = Object.keys(props).filter(k => k.startsWith('switch_')).sort();
    if (gangs.length >= 2) {
      const onCount = gangs.filter(k => props[k] === true).length;
      subText = `${roomName} · ${onCount > 0 ? `${onCount}/${gangs.length} 键已开` : '全关'}`;
    } else if (dev.category === 'AIR_CONDITIONER' && on && props.target_temp != null) {
      subText = `${roomName} · ${props.target_temp}°C`;
    } else if (dev.category === 'LIGHT' && on && props.brightness != null) {
      subText = `${roomName} · 亮度 ${props.brightness}%`;
    } else {
      subText = `${roomName} · ${on ? '已开启' : '已关闭'}`;
    }
  } else {
    subText = `${roomName} · 在线`;
  }

  return `
    <div class="device-card ${stateCls}" data-did="${esc(dev.id)}">
      <div class="device-card-top">
        <div class="device-cat-icon ${tone}">${deviceIconSvg(dev.category)}</div>
        ${topRightHtml}
      </div>
      <div class="device-card-bottom">
        <div class="device-name">${esc(dev.name)}</div>
        <div class="device-sub">${esc(subText)}</div>
      </div>
    </div>
  `;
}

async function toggleDevicePowerOptimistic(dev) {
  const prevOn = isDeviceVisuallyOn(dev);
  const targetOn = !prevOn;
  state.pendingDeviceBusy.add(dev.id);
  applyLiveDevicePropUpdate(dev.id, 'on', targetOn);
  renderDevicesView();
  try {
    await apiJson(`/api/devices/${encodeURIComponent(dev.id)}/command`, {
      method: 'POST',
      body: JSON.stringify({ property: 'on', value: targetOn, reason: 'Web UI 手动切换' }),
    });
  } catch (e) {
    applyLiveDevicePropUpdate(dev.id, 'on', prevOn);
    showToast(`操作失败：${e.message}`);
  } finally {
    state.pendingDeviceBusy.delete(dev.id);
    renderDevicesView();
  }
}

// ---------------- Bottom Sheets (Weather 48h/14d, Multi-Gang, Camera, Speaker, Home Switch) ----------------
function openSheet(title, html, onMount) {
  document.getElementById('sheetTitle').textContent = title;
  const content = document.getElementById('sheetContent');
  content.innerHTML = html;
  document.getElementById('sheetBackdrop').hidden = false;
  if (onMount) onMount(content);
}

function closeSheet() {
  stopMjpegStreamsIn(document.getElementById('sheetContent'));
  document.getElementById('sheetBackdrop').hidden = true;
}

function openWeatherAndEnvSheet() {
  const w = state.weather;
  const sensors = (state.world?.rooms || []).flatMap(r =>
    (r.devices || []).filter(d => d.category === 'CLIMATE_SENSOR').map(d => ({
      room: r.roomName,
      name: d.name,
      temp: d.properties?.temperature,
      hum: d.properties?.humidity,
    }))
  );

  let html = '';
  if (w) {
    const aqiBadge = w.currentUsAqi != null ? `AQI ${w.currentUsAqi} · PM2.5 ${Math.round(w.currentPm25 || 0)}` : '';
    html += `
      <div class="weather-hero">
        <div>
          <div style="font-size:13px;opacity:0.9">${esc(w.locationLabel)} · ${esc(w.currentConditionLabel)}</div>
          <div class="weather-hero-temp" style="margin-top:4px">${w.currentTempC.toFixed(1)}°</div>
          <div style="font-size:12px;opacity:0.88;margin-top:6px">体感 ${w.apparentTempC?.toFixed(1) ?? '--'}° · 湿度 ${w.currentHumidityPct ?? '--'}% · 风速 ${w.currentWindKmh?.toFixed(1) ?? '--'}km/h</div>
        </div>
        <div style="text-align:right;font-size:12px;flex-shrink:0;margin-left:10px">
          <div style="background:rgba(255,255,255,0.2);padding:4px 10px;border-radius:999px;white-space:nowrap">${esc(aqiBadge || '实时气象')}</div>
          <button type="button" id="sheetRefreshWeatherBtn" style="margin-top:10px;color:#fff;font-size:12px;text-decoration:underline;white-space:nowrap">刷新天气</button>
        </div>
      </div>

      <div class="section-label">未来 48 小时逐时预报</div>
      <div class="weather-hourly-strip">
        ${(w.hourlyForecasts || []).slice(0, 48).map(h => `
          <div class="hourly-item">
            <div style="color:var(--text-2)">${esc((h.time || '').slice(11, 16))}</div>
            <div class="h-temp">${Math.round(h.tempC)}°</div>
            <div style="font-size:11px;color:var(--text-2)">${esc(h.conditionLabel)}</div>
            <div class="h-rain">${h.precipProbPct ? `雨${h.precipProbPct}%` : '&nbsp;'}</div>
          </div>
        `).join('')}
      </div>

      <div class="section-label">未来 ${(w.dailyForecasts || []).length} 天逐日预报</div>
      <div class="group-card" style="padding:2px 14px">
        ${(w.dailyForecasts || []).map(d => `
          <div class="daily-row">
            <span style="font-weight:500">${esc(fmtShortDate(d.date))}</span>
            <span style="color:var(--text-2)">${esc(d.conditionLabel)}</span>
            <span style="color:var(--cool-on);text-align:right">${d.precipProbPct != null ? `${d.precipProbPct}%` : ''}</span>
            <span style="text-align:right;font-weight:500">${Math.round(d.tempMinC)}° ~ ${Math.round(d.tempMaxC)}°</span>
          </div>
        `).join('')}
      </div>
    `;
  } else {
    html += `<div class="eng-card">暂无室外天气数据，点下方按钮立即同步。</div>`;
  }

  if (sensors.length) {
    html += `<div class="section-label">室内各房间环境</div><div class="group-card">
      ${sensors.map(s => `
        <div class="group-row">
          <div class="group-row-main"><div class="group-row-title">${esc(s.room)} · ${esc(s.name)}</div></div>
          <div style="font-weight:600;font-variant-numeric:tabular-nums">${typeof s.temp === 'number' ? `${s.temp.toFixed(1)}°C` : '--'} / ${typeof s.hum === 'number' ? `${Math.round(s.hum)}%` : '--'}</div>
        </div>
      `).join('')}
    </div>`;
  }

  openSheet('全屋环境与多精度天气', html, (el) => {
    el.querySelector('#sheetRefreshWeatherBtn')?.addEventListener('click', async () => {
      showToast('正在刷新最新天气…');
      await refreshWeather(true);
      renderDevicesView();
      renderChatGreeting();
      openWeatherAndEnvSheet();
    });
  });
}

function openDeviceDetailSheet(dev) {
  const props = dev.properties || {};
  const writable = dev.writableProperties || [];
  const gangs = writable.filter(k => k.startsWith('switch_')).sort();

  // 1. Multi-gang wall switch sheet (1:1 Mi Home)
  if (gangs.length >= 2) {
    const html = `
      <div class="group-card">
        ${gangs.map(k => {
          const isOn = props[k] === true;
          const label = dev.propertyLabels?.[k] || k;
          return `
            <div class="group-row">
              <div class="group-row-main">
                <div class="group-row-title">${esc(label)}</div>
                <div class="group-row-sub">${isOn ? '已开启' : '已关闭'}</div>
              </div>
              <button type="button" class="mi-switch ${isOn ? 'on' : ''}" data-gang-key="${esc(k)}"></button>
            </div>
          `;
        }).join('')}
      </div>
    `;
    openSheet(dev.name, html, (el) => {
      el.querySelectorAll('[data-gang-key]').forEach(sw => {
        sw.addEventListener('click', async () => {
          const k = sw.dataset.gangKey;
          const next = !sw.classList.contains('on');
          sw.classList.toggle('on', next);
          try {
            await apiJson(`/api/devices/${encodeURIComponent(dev.id)}/command`, {
              method: 'POST',
              body: JSON.stringify({ property: k, value: next, reason: 'Web 多键分控' }),
            });
            applyLiveDevicePropUpdate(dev.id, k, next);
            renderDevicesView();
          } catch (e) {
            sw.classList.toggle('on', !next);
            showToast(e.message);
          }
        });
      });
    });
    return;
  }

  // 2. Camera live MJPEG preview + quick enable/mic + privacy mask sheet
  if (dev.category === 'CAMERA') {
    const cam = (state.camerasLive || []).find(c => c.did === dev.id);
    if (!cam) return;
    const streamUrl = `/api/cameras/${encodeURIComponent(cam.cameraId)}/stream.mjpg?s=${Date.now()}`;
    const snapUrl = `/api/cameras/${encodeURIComponent(cam.cameraId)}/snapshot.jpg?t=${Date.now()}`;
    const html = `
      ${cam.enabled ? `
        <div class="mjpeg-stage" style="margin-top:0;margin-bottom:14px" id="camPreviewWrap">
          <span class="mjpeg-live-pill"><i></i>MJPEG 实时流</span>
          <img class="mjpeg-live-img" src="${esc(streamUrl)}" alt="${esc(cam.name)}" style="max-height:260px" />
          <div class="mjpeg-placeholder" hidden><span>正在拉取实时关键帧…</span></div>
          <div class="eng-evidence-bar"><span>${esc(cam.connected ? `${cam.protocol} · ${cam.codec}` : (cam.error || '正在拉取关键帧…'))}</span><span>点击放大抓拍</span></div>
        </div>
      ` : `<div class="eng-card" style="margin-bottom:12px">勾选下方「接入视觉画面」后，管家即可通过局域网 MISS+CS2 协议直拉实时画面。</div>`}
      <div class="group-card">
        <div class="group-row">
          <div class="group-row-main"><div class="group-row-title">接入视觉画面（眼）</div><div class="group-row-sub">允许管家按需抓拍并看懂当前画面</div></div>
          <button type="button" id="shCamVidSw" class="mi-switch ${cam.enabled ? 'on' : ''}"></button>
        </div>
        <div class="group-row" style="${cam.enabled ? '' : 'opacity:0.5'}">
          <div class="group-row-main"><div class="group-row-title">开启听觉拾音（耳）</div><div class="group-row-sub">${cam.enabled ? '本地离线 VAD + SenseVoice 实时转写与「管家」唤醒' : '需先开启上方「接入视觉画面」后方可启用拾音'}</div></div>
          <button type="button" id="shCamAudSw" class="mi-switch ${cam.enabled && cam.audioListening ? 'on' : ''}" ${cam.enabled ? '' : 'disabled'}></button>
        </div>
        <button type="button" class="group-row group-row-btn" id="shCamMaskBtn">
          <div class="group-row-main"><div class="group-row-title">配置前置隐私遮罩</div><div class="group-row-sub">在送入大模型前本地永久涂黑床铺/屏幕/保险柜区域</div></div>
          <span class="group-row-chevron">›</span>
        </button>
      </div>
    `;
    openSheet(cam.name, html, (el) => {
      const img = el.querySelector('img.mjpeg-live-img');
      img?.addEventListener('error', () => {
        img.hidden = true;
        const ph = el.querySelector('.mjpeg-placeholder');
        if (ph) ph.hidden = false;
      });
      img?.addEventListener('click', () => openLightbox(`${snapUrl.split('?')[0]}?t=${Date.now()}`, `${cam.name} 实时抓拍`));
      el.querySelector('#shCamMaskBtn')?.addEventListener('click', () => openPrivacyAndMaskSheet(cam.cameraId));
      const applyAccess = async (en, aud) => {
        try {
          await apiJson(`/api/cameras/${encodeURIComponent(cam.cameraId)}/access`, {
            method: 'POST',
            body: JSON.stringify({ enabled: en, audioListening: en && aud }),
          });
          await refreshCamerasLive();
          renderDevicesView();
          renderChatGreeting();
          openDeviceDetailSheet(dev);
        } catch (e) { showToast(e.message); }
      };
      el.querySelector('#shCamVidSw').addEventListener('click', () => applyAccess(!cam.enabled, cam.audioListening));
      el.querySelector('#shCamAudSw').addEventListener('click', () => {
        if (!cam.enabled) return;
        applyAccess(true, !cam.audioListening);
      });
    });
    return;
  }

  // 3. XiaoAi Speaker quick TTS sheet
  if (dev.category === 'SPEAKER') {
    const html = `
      <div style="display:flex;flex-direction:column;gap:12px">
        <div class="group-row-sub">通过本台小爱音箱（${esc(getRoomDisplayName(dev.roomId))}）播报一句语音：</div>
        <input id="spkSayInput" class="sheet-input" placeholder="例如：书房一切正常，温度舒适" maxlength="60" />
        <button type="button" id="spkSayBtn" class="primary-btn">立即播报</button>
      </div>
    `;
    openSheet(dev.name, html, (el) => {
      el.querySelector('#spkSayBtn').addEventListener('click', async () => {
        const txt = el.querySelector('#spkSayInput').value.trim();
        if (!txt) return showToast('请输入要播报的文字');
        try {
          const r = await apiJson('/api/speakers/test', {
            method: 'POST',
            body: JSON.stringify({ deviceId: dev.id, roomId: dev.roomId, text: txt }),
          });
          showToast(r.spoken ? `已在 ${r.speakerName || dev.name} 播报` : '音箱暂不可用');
          closeSheet();
        } catch (e) { showToast(e.message); }
      });
    });
    return;
  }

  // 4. Generic device info / brightness / temperature control
  let ctrlHtml = `<div class="group-card">
    <div class="group-row"><div class="group-row-main"><div class="group-row-title">所属房间</div></div><div class="eng-meta">${esc(getRoomDisplayName(dev.roomId))}</div></div>
    <div class="group-row"><div class="group-row-main"><div class="group-row-title">型号</div></div><div class="eng-meta">${esc(dev.model || dev.category)}</div></div>`;
  if (writable.includes('brightness')) {
    const br = props.brightness ?? 50;
    ctrlHtml += `<div class="group-row"><div class="group-row-main"><div class="group-row-title">亮度 (<span id="brVal">${br}</span>%)</div></div><input id="brRange" type="range" min="1" max="100" value="${br}" style="width:150px" /></div>`;
  }
  if (writable.includes('target_temp')) {
    const tt = props.target_temp ?? 25;
    ctrlHtml += `<div class="group-row"><div class="group-row-main"><div class="group-row-title">目标温度 (<span id="ttVal">${tt}</span>°C)</div></div><input id="ttRange" type="range" min="16" max="30" value="${tt}" style="width:150px" /></div>`;
  }
  ctrlHtml += `</div>`;
  openSheet(dev.name, ctrlHtml, (el) => {
    const bindSlider = (id, valId, prop) => {
      const sl = el.querySelector(id);
      if (!sl) return;
      sl.addEventListener('input', () => { el.querySelector(valId).textContent = sl.value; });
      sl.addEventListener('change', async () => {
        try {
          await apiJson(`/api/devices/${encodeURIComponent(dev.id)}/command`, {
            method: 'POST',
            body: JSON.stringify({ property: prop, value: Number(sl.value), reason: 'Web 滑块调节' }),
          });
          applyLiveDevicePropUpdate(dev.id, prop, Number(sl.value));
          renderDevicesView();
        } catch (e) { showToast(e.message); }
      });
    };
    bindSlider('#brRange', '#brVal', 'brightness');
    bindSlider('#ttRange', '#ttVal', 'target_temp');
  });
}

function openHomeSwitcherSheet() {
  const homes = state.miotStatus?.availableXiaomiHomes || [];
  const sel = state.miotStatus?.selectedXiaomiHomeId;
  const html = homes.length
    ? `<div class="group-card">${homes.map(h => `
        <button type="button" class="group-row" style="width:100%;text-align:left" data-home-pick="${esc(h.homeId)}">
          <div class="group-row-main">
            <div class="group-row-title">${esc(h.homeName)} ${h.homeId === sel ? '✓' : ''}</div>
            <div class="group-row-sub">${h.deviceCount} 台设备${h.latitude ? ' · 已含米家定位' : ''}</div>
          </div>
        </button>
      `).join('')}</div>`
    : `<div class="eng-card">当前仅发现 1 个家庭。</div>`;

  openSheet('切换米家住宅', html, (el) => {
    el.querySelectorAll('[data-home-pick]').forEach(b => {
      b.addEventListener('click', async () => {
        closeSheet();
        showToast('正在切换住宅并同步设备与天气…');
        try {
          await apiJson('/api/miot/home/select', { method: 'POST', body: JSON.stringify({ homeId: b.dataset.homePick }) });
          state.selectedRoom = 'ALL';
          await Promise.allSettled([refreshWorldAndOverview(), refreshWeather(true), refreshCamerasLive(), refreshSmartData()]);
          renderAll();
        } catch (e) { showToast(e.message); }
      });
    });
  });
}

function openHouseModeSheet() {
  const cur = state.world?.houseMode || 'HOME';
  const html = `<div class="group-card">${Object.entries(HOUSE_MODE_LABELS).map(([k, label]) => `
    <button type="button" class="group-row" style="width:100%;text-align:left" data-mode-pick="${k}">
      <div class="group-row-main"><div class="group-row-title">${label} ${k === cur ? '✓' : ''}</div></div>
    </button>
  `).join('')}</div>`;
  openSheet('切换家居模式', html, (el) => {
    el.querySelectorAll('[data-mode-pick]').forEach(b => {
      b.addEventListener('click', async () => {
        try {
          await apiJson('/api/house-mode', { method: 'POST', body: JSON.stringify({ mode: b.dataset.modePick }) });
          await refreshWorldAndOverview();
          renderDevicesView();
          closeSheet();
        } catch (e) { showToast(e.message); }
      });
    });
  });
}

// ---------------- TAB 3: 智能 (Scenes, Editable Schedules, Semantic Watches & Habit Proposals) ----------------
function renderSmartView() {
  const el = document.getElementById('smartContainer');
  const scenesHtml = state.scenes.length
    ? `<div class="scene-grid">${state.scenes.map(sc => `
        <button type="button" class="scene-card" data-scene-run="${esc(sc.sceneId)}">
          <span style="font-weight:500;font-size:14px">${esc(sc.name)}</span>
          <span class="scene-run-pill">执行</span>
        </button>
      `).join('')}</div>`
    : `<div class="group-card"><div class="group-row"><div class="group-row-sub">暂无米家手动场景</div></div></div>`;

  const fmtSchedDesc = (r) => {
    if (r.scheduleKind === 'DAILY_TIME') {
      return `每天 ${String(r.hour ?? 8).padStart(2, '0')}:${String(r.minute ?? 0).padStart(2, '0')} · ${r.instruction}`;
    }
    if (r.scheduleKind === 'INTERVAL_MINUTES') {
      return `每 ${r.intervalMinutes || 60} 分钟 · ${r.instruction}`;
    }
    return r.instruction;
  };

  const remHtml = state.schedules.length
    ? `<div class="group-card">${state.schedules.map(r => `
        <div class="group-row">
          <div class="group-row-main">
            <div class="group-row-title">${esc(r.title)} ${r.roomId ? `<span class="eng-badge">${esc(getRoomDisplayName(r.roomId))}</span>` : ''}</div>
            <div class="group-row-sub">${esc(fmtSchedDesc(r))}</div>
          </div>
          <div style="display:flex;align-items:center;gap:8px;flex-shrink:0">
            <button type="button" class="mi-switch ${r.enabled ? 'on' : ''}" data-toggle-rem="${esc(r.reminderId)}" aria-label="开关提醒"></button>
            <button type="button" class="secondary-btn" data-del-rem="${esc(r.reminderId)}">删除</button>
          </div>
        </div>
      `).join('')}</div>`
    : `<div class="group-card"><div class="group-row"><div class="group-row-sub">暂无周期定时提醒，可点右上角「+ 新建」或直接对管家说“每天22点提醒我睡前吃维生素”（无人在家自动暂缓不空屋喊话）</div></div></div>`;

  const watchHtml = state.semanticWatches.length
    ? `<div class="group-card">${state.semanticWatches.map(w => `
        <div class="group-row">
          <div class="group-row-main">
            <div class="group-row-title">${esc(w.title)}</div>
            <div class="group-row-sub">${esc(w.conditionText)} · 滑窗 ${w.durationSecs || 30}s</div>
          </div>
          <div style="display:flex;align-items:center;gap:8px;flex-shrink:0">
            <button type="button" class="mi-switch ${w.enabled ? 'on' : ''}" data-toggle-sw="${esc(w.watchId)}" aria-label="开关看护"></button>
            <button type="button" class="secondary-btn" data-del-sw="${esc(w.watchId)}">删除</button>
          </div>
        </div>
      `).join('')}</div>`
    : `<div class="group-card"><div class="group-row"><div class="group-row-sub">暂无视觉/语义持续看护规则，可点右上角「+ 新建」添加</div></div></div>`;

  const pendingProps = (state.proposals || []).filter(p => p.status === 'PENDING_OWNER_REVIEW');
  const propHtml = pendingProps.length
    ? `<div class="group-card">${pendingProps.map(p => `
        <div class="group-row">
          <div class="group-row-main">
            <div class="group-row-title">${esc(p.title)}</div>
            <div class="group-row-sub">条件：${esc(p.triggerCondition)} → 动作：${esc(p.targetAction)}</div>
          </div>
          <div style="display:flex;gap:6px;flex-shrink:0">
            <button type="button" class="eng-mini-btn active" data-prop-act="ACCEPTED_FOR_MIHOME" data-prop-id="${esc(p.proposalId)}">采纳</button>
            <button type="button" class="eng-mini-btn" data-prop-act="DISMISSED" data-prop-id="${esc(p.proposalId)}">忽略</button>
          </div>
        </div>
      `).join('')}</div>`
    : `<div class="group-card"><div class="group-row"><div class="group-row-sub">暂无待确认的夜间习惯洞察提案</div></div></div>`;

  el.innerHTML = `
    <div class="section-label">米家一键场景</div>
    ${scenesHtml}
    <div class="section-head-row">
      <div class="section-label">管家定时提醒（在场感知）</div>
      <button type="button" id="smartAddScheduleBtn" class="eng-mini-btn active">+ 新建提醒</button>
    </div>
    ${remHtml}
    <div class="section-head-row">
      <div class="section-label">持续语义看护</div>
      <button type="button" id="smartAddWatchBtn" class="eng-mini-btn active">+ 新建看护</button>
    </div>
    ${watchHtml}
    <div class="section-label">夜间习惯洞察提案 (Dreaming)</div>
    ${propHtml}
  `;

  el.querySelector('#smartAddScheduleBtn')?.addEventListener('click', openCreateScheduleSheet);
  el.querySelector('#smartAddWatchBtn')?.addEventListener('click', openCreateSemanticWatchSheet);

  el.querySelectorAll('[data-scene-run]').forEach(btn => {
    btn.addEventListener('click', async () => {
      try {
        await apiJson(`/api/scenes/${encodeURIComponent(btn.dataset.sceneRun)}/trigger`, { method: 'POST' });
        showToast('场景已执行');
      } catch (e) { showToast(e.message); }
    });
  });
  el.querySelectorAll('[data-toggle-rem]').forEach(sw => {
    sw.addEventListener('click', async () => {
      const rem = state.schedules.find(x => x.reminderId === sw.dataset.toggleRem);
      if (!rem) return;
      try {
        const nextEnabled = !rem.enabled;
        const preserveNextMs = rem.scheduleKind === 'ONE_SHOT' && rem.nextTriggerAtMs > Date.now()
          ? rem.nextTriggerAtMs
          : 0;
        await apiJson('/api/schedules', {
          method: 'POST',
          body: JSON.stringify({
            ...rem,
            hour: Number.isFinite(rem.hour) ? rem.hour : 22,
            minute: Number.isFinite(rem.minute) ? rem.minute : 0,
            intervalMinutes: Number.isFinite(rem.intervalMinutes) ? rem.intervalMinutes : 60,
            enabled: nextEnabled,
            nextTriggerAtMs: nextEnabled ? preserveNextMs : rem.nextTriggerAtMs,
          }),
        });
        await refreshSmartData();
        renderSmartView();
      } catch (e) { showToast(e.message); }
    });
  });
  el.querySelectorAll('[data-del-rem]').forEach(btn => {
    btn.addEventListener('click', async () => {
      await apiJson(`/api/schedules/${encodeURIComponent(btn.dataset.delRem)}`, { method: 'DELETE' });
      await refreshSmartData();
      renderSmartView();
    });
  });
  el.querySelectorAll('[data-toggle-sw]').forEach(sw => {
    sw.addEventListener('click', async () => {
      const w = state.semanticWatches.find(x => x.watchId === sw.dataset.toggleSw);
      if (!w) return;
      try {
        await apiJson('/api/semantic-watches', {
          method: 'POST',
          body: JSON.stringify({ ...w, enabled: !w.enabled, updatedAtMs: Date.now() }),
        });
        await refreshSmartData();
        renderSmartView();
      } catch (e) { showToast(e.message); }
    });
  });
  el.querySelectorAll('[data-del-sw]').forEach(btn => {
    btn.addEventListener('click', async () => {
      await apiJson(`/api/semantic-watches/${encodeURIComponent(btn.dataset.delSw)}`, { method: 'DELETE' });
      await refreshSmartData();
      renderSmartView();
    });
  });
  el.querySelectorAll('[data-prop-act]').forEach(btn => {
    btn.addEventListener('click', async () => {
      try {
        await apiJson(`/api/proposals/${encodeURIComponent(btn.dataset.propId)}/status`, {
          method: 'POST',
          body: JSON.stringify({ status: btn.dataset.propAct }),
        });
        showToast(btn.dataset.propAct === 'ACCEPTED_FOR_MIHOME' ? '已采纳习惯提案' : '已忽略提案');
        await refreshSmartData();
        renderSmartView();
      } catch (e) { showToast(e.message); }
    });
  });
}

function openCreateScheduleSheet() {
  const rooms = state.world?.topology?.rooms || [];
  const html = `
    <div class="sheet-form">
      <div>
        <label class="sheet-field-label">提醒标题</label>
        <input id="schTitle" class="sheet-input" placeholder="例如：睡前吃维生素 / 准备吃晚饭" maxlength="40" />
      </div>
      <div>
        <label class="sheet-field-label">具体播报或检查交代</label>
        <textarea id="schInstr" class="sheet-textarea" placeholder="例如：提醒主人该吃维生素早点休息啦（无人在家自动延后）"></textarea>
      </div>
      <div class="sheet-row-2">
        <div>
          <label class="sheet-field-label">重复类型</label>
          <select id="schKind" class="mi-select" style="width:100%">
            <option value="DAILY_TIME">每天定时</option>
            <option value="INTERVAL_MINUTES">固定间隔(分钟)</option>
            <option value="ONE_SHOT">单次延后(分钟)</option>
          </select>
        </div>
        <div>
          <label class="sheet-field-label">优先房间（可选）</label>
          <select id="schRoom" class="mi-select" style="width:100%">
            <option value="">自动找人在房间</option>
            ${rooms.map(r => `<option value="${esc(r.id)}">${esc(r.name)}</option>`).join('')}
          </select>
        </div>
      </div>
      <div id="schDailyRow" class="sheet-row-2">
        <div><label class="sheet-field-label">小时 (0-23)</label><input id="schHour" type="number" min="0" max="23" value="22" class="sheet-input" /></div>
        <div><label class="sheet-field-label">分钟 (0-59)</label><input id="schMin" type="number" min="0" max="59" value="0" class="sheet-input" /></div>
      </div>
      <div id="schIntervalRow" hidden>
        <label class="sheet-field-label">间隔/延后分钟数</label>
        <input id="schInterval" type="number" min="5" max="1440" value="60" class="sheet-input" />
      </div>
      <button type="button" id="schSaveBtn" class="primary-btn">保存定时提醒</button>
    </div>
  `;
  openSheet('新建定时提醒', html, (el) => {
    const kindSel = el.querySelector('#schKind');
    const syncRows = () => {
      const daily = kindSel.value === 'DAILY_TIME';
      el.querySelector('#schDailyRow').hidden = !daily;
      el.querySelector('#schIntervalRow').hidden = daily;
    };
    kindSel.addEventListener('change', syncRows);
    syncRows();
    el.querySelector('#schSaveBtn').addEventListener('click', async () => {
      const title = el.querySelector('#schTitle').value.trim();
      const instruction = el.querySelector('#schInstr').value.trim();
      if (!title || !instruction) return showToast('请填写标题和提醒内容');
      const kind = kindSel.value;
      const now = Date.now();
      const payload = {
        reminderId: `rem_${Math.random().toString(36).slice(2, 10)}`,
        title,
        instruction,
        scheduleKind: kind,
        hour: Math.max(0, Math.min(23, Number(el.querySelector('#schHour').value || 22))),
        minute: Math.max(0, Math.min(59, Number(el.querySelector('#schMin').value || 0))),
        intervalMinutes: Math.max(5, Math.min(1440, Number(el.querySelector('#schInterval').value || 60))),
        roomId: el.querySelector('#schRoom').value || null,
        nextTriggerAtMs: kind === 'ONE_SHOT' ? now + Math.max(1, Number(el.querySelector('#schInterval').value || 30)) * 60_000 : 0,
        enabled: true,
        createdAtMs: now,
        updatedAtMs: now,
      };
      try {
        await apiJson('/api/schedules', { method: 'POST', body: JSON.stringify(payload) });
        showToast('定时提醒已保存');
        closeSheet();
        await refreshSmartData();
        renderSmartView();
      } catch (e) { showToast(e.message); }
    });
  });
}

function openCreateSemanticWatchSheet() {
  const rooms = state.world?.topology?.rooms || [];
  const cams = state.camerasLive || [];
  const html = `
    <div class="sheet-form">
      <div>
        <label class="sheet-field-label">看护名称</label>
        <input id="swTitle" class="sheet-input" placeholder="例如：厨房水壶烧开 / 门口有快递" maxlength="40" />
      </div>
      <div>
        <label class="sheet-field-label">自然语言触发条件</label>
        <textarea id="swCond" class="sheet-textarea" placeholder="例如：如果看到门口放了快递包裹或者有人在门外停留超过30秒就提醒我"></textarea>
      </div>
      <div>
        <label class="sheet-field-label">匹配关键词（逗号分隔，提升滑窗命中精度）</label>
        <input id="swKeywords" class="sheet-input" placeholder="快递,包裹,门外" />
      </div>
      <div class="sheet-row-2">
        <div>
          <label class="sheet-field-label">房间（可选）</label>
          <select id="swRoom" class="mi-select" style="width:100%">
            <option value="">全屋</option>
            ${rooms.map(r => `<option value="${esc(r.id)}">${esc(r.name)}</option>`).join('')}
          </select>
        </div>
        <div>
          <label class="sheet-field-label">滑窗持续秒数</label>
          <input id="swDur" type="number" min="10" max="600" value="30" class="sheet-input" />
        </div>
      </div>
      <div>
        <label class="sheet-field-label">限定摄像头（可选）</label>
        <select id="swCam" class="mi-select" style="width:100%">
          <option value="">不限机位</option>
          ${cams.map(c => `<option value="${esc(c.cameraId)}">${esc(c.name)}</option>`).join('')}
        </select>
      </div>
      <button type="button" id="swSaveBtn" class="primary-btn">保存语义看护</button>
    </div>
  `;
  openSheet('新建持续语义看护', html, (el) => {
    el.querySelector('#swSaveBtn').addEventListener('click', async () => {
      const title = el.querySelector('#swTitle').value.trim();
      const conditionText = el.querySelector('#swCond').value.trim();
      if (!title || !conditionText) return showToast('请填写看护名称和条件');
      const kws = el.querySelector('#swKeywords').value.split(/[,，、]/).map(s => s.trim()).filter(Boolean);
      const now = Date.now();
      const payload = {
        watchId: `sw_${Math.random().toString(36).slice(2, 10)}`,
        title,
        conditionText,
        keywords: kws,
        roomId: el.querySelector('#swRoom').value || null,
        cameraId: el.querySelector('#swCam').value || null,
        durationSecs: Number(el.querySelector('#swDur').value || 30),
        durationRatio: 0.6,
        exitDebounceSecs: 45,
        enabled: true,
        createdAtMs: now,
        updatedAtMs: now,
      };
      try {
        await apiJson('/api/semantic-watches', { method: 'POST', body: JSON.stringify(payload) });
        showToast('语义看护已创建');
        closeSheet();
        await refreshSmartData();
        renderSmartView();
      } catch (e) { showToast(e.message); }
    });
  });
}

// ---------------- TAB 4: 我的 (1:1 Mi Home Grouped Settings + Simple Camera Checkboxes) ----------------
function renderMineView() {
  const el = document.getElementById('mineContainer');
  const miot = state.miotStatus;
  const ai = state.aiSettings || { primaryModel: 'mimo-v2.6-pro', reasoningEffort: 'auto', disturbanceSensitivity: 'BALANCED', zeroEgress: false, availableModels: ['mimo-v2.6-pro', 'mimo-v2.6-flash', 'gpt-6.1-terra', 'glm-5.4', 'deepseek-v4.1-flash'] };
  const cams = state.camerasLive || [];
  const allSpeakers = (state.world?.rooms || []).flatMap(r => (r.devices || []).filter(d => d.category === 'SPEAKER' && d.online));
  const locText = state.weather?.locationLabel
    ? `${state.weather.locationLabel} (${state.profile?.locationSource === 'manual' ? '手动设置' : '米家自动同步'})`
    : '等待同步家庭位置';

  const camsHtml = cams.length
    ? cams.map(c => {
        const thumbUrl = `/api/cameras/${encodeURIComponent(c.cameraId)}/snapshot.jpg?t=${Math.floor(Date.now() / 5000)}`;
        return `
          <div class="cam-row-controls">
            <div class="cam-row-top">
              ${c.enabled ? `<img class="cam-thumb-mini" src="${esc(thumbUrl)}" alt="" width="54" height="36" onerror="this.style.visibility='hidden'" />` : `<div class="device-cat-icon tone-teal" style="width:42px;height:36px">${ICONS.CAMERA}</div>`}
              <div class="group-row-main">
                <div class="group-row-title">${esc(c.name)}</div>
                <div class="group-row-sub">${c.enabled ? (c.connected ? `已连通 ${esc(c.protocol)} · ${esc(c.codec)}` : esc(c.error || '正在连接局域网摄像头…')) : '未勾选接入'}</div>
              </div>
              <button type="button" class="mi-switch ${c.enabled ? 'on' : ''}" data-cam-vid="${esc(c.cameraId)}" data-cam-aud-cur="${c.audioListening ? '1' : '0'}" aria-label="接入 ${esc(c.name)} 视觉"></button>
            </div>
            ${c.enabled ? `
              <div class="cam-sub-toggle">
                <span>同时开启听觉拾音（本地离线转写与唤醒）</span>
                <button type="button" class="mi-switch ${c.audioListening ? 'on' : ''}" data-cam-aud="${esc(c.cameraId)}" aria-label="开启 ${esc(c.name)} 拾音"></button>
              </div>
            ` : ''}
          </div>
        `;
      }).join('')
    : `<div class="group-row"><div class="group-row-sub">未在当前米家住宅发现摄像头</div></div>`;

  const efforts = [['auto', '自动'], ['none', '无'], ['low', '低'], ['medium', '中'], ['high', '高']];
  const sensList = [['QUIET', '安静'], ['BALANCED', '均衡'], ['PROACTIVE', '热心主动']];
  const memberCount = (state.profile?.members || []).length;
  const pausedPerception = state.overview?.perceptionPaused === true;
  const availableModels = Array.from(new Set([...(ai.availableModels || ['gpt-6.1-terra']), ai.primaryModel].filter(Boolean)));

  el.innerHTML = `
    <div class="account-hero">
      <div class="account-avatar">米</div>
      <div class="group-row-main">
        <div class="group-row-title" style="font-size:16px;font-weight:600">${miot?.xiaomiUserId ? `小米账号 ${esc(miot.xiaomiUserId)}` : '未登录小米账号'}</div>
        <div class="group-row-sub">${esc(getActiveHomeDisplayName())} · ${miot?.discoveredDeviceCount || 0} 台设备 · ${miot?.authHealth?.state === 'AUTH_EXPIRED' ? '登录已过期' : '在线'}</div>
      </div>
      <button type="button" id="mineQrBtn" class="secondary-btn">扫码登录</button>
    </div>

    <div class="section-label">管家大脑与隐私控制</div>
    <div class="group-card">
      <button type="button" class="group-row group-row-btn" id="mineOpenProfileBtn">
        <div class="group-row-main">
          <div class="group-row-title">家庭档案与常客认识</div>
          <div class="group-row-sub">${memberCount ? `已建档 ${memberCount} 位成员/常客（支持参考人像识人、作息与禁断电规则）` : '添加家人/常客昵称与参考照，让管家认清屋里是谁'}</div>
        </div>
        <span class="group-row-chevron">›</span>
      </button>
      <button type="button" class="group-row group-row-btn" id="mineOpenMemoryBtn">
        <div class="group-row-main">
          <div class="group-row-title">管家记忆中心</div>
          <div class="group-row-sub">管理常驻家规、人工接管红线与待确认的习惯观察笔记</div>
        </div>
        <span class="group-row-chevron">›</span>
      </button>
      <button type="button" class="group-row group-row-btn" id="mineOpenPrivacyBtn">
        <div class="group-row-main">
          <div class="group-row-title">隐私遮罩与感知休眠</div>
          <div class="group-row-sub">${pausedPerception ? '当前已开启全屋感知休眠（停止主动视觉与巡检）' : '配置各机位前置涂黑隐私遮罩，或一键暂停主动感知'}</div>
        </div>
        <span class="group-row-chevron">›</span>
      </button>
    </div>

    <div class="section-label">摄像头接入（眼与耳）</div>
    <div class="group-card">${camsHtml}</div>

    <div class="section-label">AI 管家引擎</div>
    <div class="group-card">
      <div class="group-row">
        <div class="group-row-main"><div class="group-row-title">主对话与视觉模型</div><div class="group-row-sub">支持原生多模态看图与工具调用</div></div>
        <select id="aiModelSelect" class="mi-select">
          ${availableModels.map(m => `<option value="${esc(m)}" ${m === ai.primaryModel ? 'selected' : ''}>${esc(m)}</option>`).join('')}
        </select>
      </div>
      <div class="group-row">
        <div class="group-row-main"><div class="group-row-title">思考深度</div></div>
        <div class="seg-group">
          ${efforts.map(([k, lbl]) => `<button type="button" class="seg-btn ${ai.reasoningEffort === k ? 'active' : ''}" data-effort="${k}">${lbl}</button>`).join('')}
        </div>
      </div>
      <div class="group-row">
        <div class="group-row-main"><div class="group-row-title">打扰灵敏度</div></div>
        <div class="seg-group">
          ${sensList.map(([k, lbl]) => `<button type="button" class="seg-btn ${ai.disturbanceSensitivity === k ? 'active' : ''}" data-sens="${k}">${lbl}</button>`).join('')}
        </div>
      </div>
      <button type="button" class="group-row group-row-btn" id="mineOpenGatewayBtn">
        <div class="group-row-main">
          <div class="group-row-title">自定义网关 / 本地模型 (Ollama·vLLM)</div>
          <div class="group-row-sub">${ai.customGatewayConfigured ? `自定义：${esc(ai.gatewayBaseUrl)}` : (ai.gatewayBaseUrl ? `默认网关：${esc(ai.gatewayBaseUrl)}` : '支持接入任意 OpenAI 兼容接口或本地视觉模型')}</div>
        </div>
        <span class="group-row-chevron">›</span>
      </button>
      <div class="group-row">
        <div class="group-row-main"><div class="group-row-title">纯本地零出网总闸</div><div class="group-row-sub">开启后阻断所有云端 LLM、参考照外发与室外天气请求</div></div>
        <button type="button" id="zeroEgressSw" class="mi-switch ${ai.zeroEgress ? 'on' : ''}"></button>
      </div>
    </div>

    <div class="section-label">家庭位置与天气</div>
    <div class="group-card">
      <div class="group-row">
        <div class="group-row-main">
          <div class="group-row-title">${esc(locText)}</div>
          <div class="group-row-sub">实况 + 48 小时逐时 + 14 天逐日常驻管家上下文</div>
        </div>
        <button type="button" id="mineRefreshWeatherBtn" class="secondary-btn">刷新</button>
      </div>
    </div>

    <div class="section-label">在线小爱音箱与主机状态</div>
    <div class="group-card">
      ${allSpeakers.map(sp => `
        <div class="group-row">
          <div class="group-row-main">
            <div class="group-row-title">${esc(sp.name)}</div>
            <div class="group-row-sub">${esc(getRoomDisplayName(sp.roomId))} · 在线</div>
          </div>
          <button type="button" class="secondary-btn" data-spk-test="${esc(sp.id)}" data-spk-room="${esc(sp.roomId)}">轻声测试</button>
        </div>
      `).join('') || `<div class="group-row"><div class="group-row-sub">暂无在线小爱音箱</div></div>`}
      <div class="group-row">
        <div class="group-row-main"><div class="group-row-title">听觉转写引擎</div></div>
        <div class="eng-meta">${esc(ai.asrEngine || 'local-sensevoice')}</div>
      </div>
      <div class="group-row">
        <div class="group-row-main"><div class="group-row-title">近 7 天推理与缓存</div></div>
        <div class="eng-meta">${state.billing ? `${state.billing.last7dTurns} 轮 · 缓存命中 ${Math.round((state.billing.last7dCacheHitRate || 0) * 100)}%` : '--'}</div>
      </div>
    </div>
  `;

  // Bind camera checkboxes
  el.querySelectorAll('[data-cam-vid]').forEach(sw => {
    sw.addEventListener('click', async () => {
      const camId = sw.dataset.camVid;
      const nextEn = !sw.classList.contains('on');
      const curAud = sw.dataset.camAudCur === '1';
      try {
        await apiJson(`/api/cameras/${encodeURIComponent(camId)}/access`, {
          method: 'POST',
          body: JSON.stringify({ enabled: nextEn, audioListening: nextEn && curAud }),
        });
        showToast(nextEn ? '已接入摄像头实时画面' : '已停止摄像头连接');
        await refreshCamerasLive();
        renderMineView();
        renderChatGreeting();
      } catch (e) { showToast(e.message); }
    });
  });

  el.querySelectorAll('[data-cam-aud]').forEach(sw => {
    sw.addEventListener('click', async () => {
      const camId = sw.dataset.camAud;
      const nextAud = !sw.classList.contains('on');
      try {
        await apiJson(`/api/cameras/${encodeURIComponent(camId)}/access`, {
          method: 'POST',
          body: JSON.stringify({ enabled: true, audioListening: nextAud }),
        });
        showToast(nextAud ? '已开启摄像头本地离线拾音' : '已关闭摄像头拾音');
        await refreshCamerasLive();
        renderMineView();
      } catch (e) { showToast(e.message); }
    });
  });

  // Bind AI settings
  const patchAi = async (patch) => {
    try {
      state.aiSettings = await apiJson('/api/settings/ai', { method: 'POST', body: JSON.stringify(patch) });
      showToast('管家设置已生效');
      renderMineView();
      renderChatGreeting();
      updateHealthDot();
    } catch (e) { showToast(e.message); }
  };
  el.querySelector('#aiModelSelect')?.addEventListener('change', (ev) => patchAi({ primaryModel: ev.target.value }));
  el.querySelectorAll('[data-effort]').forEach(b => b.addEventListener('click', () => patchAi({ reasoningEffort: b.dataset.effort })));
  el.querySelectorAll('[data-sens]').forEach(b => b.addEventListener('click', () => patchAi({ disturbanceSensitivity: b.dataset.sens })));
  el.querySelector('#zeroEgressSw')?.addEventListener('click', () => patchAi({ zeroEgress: !ai.zeroEgress }));
  el.querySelector('#mineRefreshWeatherBtn')?.addEventListener('click', async () => {
    showToast('正在刷新天气…');
    await refreshWeather(true);
    renderMineView();
    renderDevicesView();
  });

  el.querySelectorAll('[data-spk-test]').forEach(b => {
    b.addEventListener('click', async () => {
      try {
        const r = await apiJson('/api/speakers/test', {
          method: 'POST',
          body: JSON.stringify({ deviceId: b.dataset.spkTest, roomId: b.dataset.spkRoom, text: '你好，家庭管家语音通道测试正常' }),
        });
        showToast(r.spoken ? `已在 ${r.speakerName || '音箱'} 播报` : '音箱暂不可用');
      } catch (e) { showToast(e.message); }
    });
  });

  el.querySelector('#mineQrBtn')?.addEventListener('click', openXiaomiQrSheet);
  el.querySelector('#mineOpenProfileBtn')?.addEventListener('click', openHouseholdProfileSheet);
  el.querySelector('#mineOpenMemoryBtn')?.addEventListener('click', openMemoryCenterSheet);
  el.querySelector('#mineOpenPrivacyBtn')?.addEventListener('click', () => openPrivacyAndMaskSheet());
  el.querySelector('#mineOpenGatewayBtn')?.addEventListener('click', openCustomGatewaySheet);
}

// ---------------- v5 Management Drawers: Family Profile + Portraits, Memories, Privacy Masks, Custom Gateway ----------------
async function openHouseholdProfileSheet() {
  try { state.profile = await apiJson('/api/profile'); } catch (_) {}
  const p = state.profile || { members: [] };
  const members = [...(p.members || [])];

  const renderSheet = () => {
    const html = `
      <div class="sheet-form">
        <div class="consent-note">上传参考照即授权在已开启视觉的机位看图时用于识人（自动压缩至 ≤384px 存本地），开启「纯本地零出网总闸」或删除参考照后立即停用。</div>
        <div class="section-head-row" style="margin:4px 0 2px">
          <div class="section-label">家庭成员与常客 (${members.length})</div>
          <button type="button" id="profAddMemberBtn" class="eng-mini-btn active">+ 添加人物</button>
        </div>
        <div id="profMembersList" style="display:flex;flex-direction:column;gap:8px">
          ${members.length ? members.map((m, idx) => `
            <div class="member-card" data-mem-idx="${idx}">
              <div class="member-card-head">
                <div class="member-avatar">
                  ${m.referencePhotoId
                    ? `<img src="/api/profile/members/${encodeURIComponent(m.id)}/photo?t=${encodeURIComponent(m.referencePhotoId)}" alt="${esc(m.name)}" />`
                    : esc((m.name || '?').slice(0, 1))}
                </div>
                <div style="flex:1;min-width:0">
                  <div style="font-weight:600;font-size:14px">${esc(m.name)} ${m.nickname ? `<span class="eng-meta">(${esc(m.nickname)})</span>` : ''}</div>
                  <div class="eng-meta">${esc(m.relationTag || m.role || 'MEMBER')}${m.appearanceNotes ? ` · ${esc(m.appearanceNotes)}` : ''}</div>
                </div>
                <button type="button" class="eng-mini-btn" data-mem-del="${idx}">移除</button>
              </div>
              <div class="sheet-row-2">
                <input class="sheet-input" data-m-field="name" data-idx="${idx}" value="${esc(m.name)}" placeholder="姓名" />
                <input class="sheet-input" data-m-field="nickname" data-idx="${idx}" value="${esc(m.nickname || '')}" placeholder="称呼/昵称（如主人/朋友）" />
              </div>
              <div class="sheet-row-2">
                <input class="sheet-input" data-m-field="relationTag" data-idx="${idx}" value="${esc(m.relationTag || '')}" placeholder="身份标签（主人/朋友/常客）" />
                <select class="mi-select" data-m-field="role" data-idx="${idx}" style="width:100%">
                  ${['ADMIN', 'MEMBER', 'CHILD', 'GUEST'].map(r => `<option value="${r}" ${m.role === r ? 'selected' : ''}>${r}</option>`).join('')}
                </select>
              </div>
              <input class="sheet-input" data-m-field="appearanceNotes" data-idx="${idx}" value="${esc(m.appearanceNotes || '')}" placeholder="外貌特征备注（如戴黑框眼镜/常穿深色卫衣，辅助识人）" />
              <input class="sheet-input" data-m-field="bio" data-idx="${idx}" value="${esc(m.bio || '')}" placeholder="作息/饮食/冷暖偏好备注" />
              <div style="display:flex;gap:8px;align-items:center;flex-wrap:wrap">
                <label class="eng-mini-btn" style="cursor:pointer">
                  ${m.referencePhotoId ? '更换参考照' : '上传参考照'}
                  <input type="file" accept="image/*" hidden data-mem-photo-upload="${esc(m.id)}" data-idx="${idx}" />
                </label>
                ${m.referencePhotoId ? `<button type="button" class="eng-mini-btn" data-mem-photo-del="${esc(m.id)}" data-idx="${idx}">删除参考照</button>` : ''}
                <span class="eng-meta">${m.referencePhotoId ? '已启用本地参考照' : '未上传参考照'}</span>
              </div>
            </div>
          `).join('') : `<div class="eng-card"><div class="eng-meta">暂未登记家庭成员或常客，点击「+ 添加人物」即可建立人物档案。</div></div>`}
        </div>

        <div class="section-label">家庭作息、户型与禁断电红线</div>
        <div>
          <label class="sheet-field-label">户型与房间连通说明</label>
          <input id="profLayout" class="sheet-input" value="${esc(p.homeLayoutSummary || '')}" placeholder="例如：三室两厅，书房和客厅通过走廊相连" />
        </div>
        <div>
          <label class="sheet-field-label">日常作息（饭点 / 吃药 / 睡眠时间）</label>
          <textarea id="profRoutines" class="sheet-textarea" placeholder="例如：午饭12点、晚饭19点、23点后勿大声播报">${esc(p.dailyRoutines || '')}</textarea>
        </div>
        <div>
          <label class="sheet-field-label">绝不能断电的设备/插座清单</label>
          <input id="profProtect" class="sheet-input" value="${esc(p.deviceProtectionRules || '')}" placeholder="例如：书房服务器插座、冰箱、鱼缸过滤严禁断电" />
        </div>
        <div>
          <label class="sheet-field-label">宠物 / 老人看护与紧急联系人</label>
          <input id="profCare" class="sheet-input" value="${esc(p.petsAndCareNotes || '')}" placeholder="可选看护说明" />
        </div>
        <button type="button" id="profSaveBtn" class="primary-btn">保存家庭档案</button>
      </div>
    `;

    openSheet('家庭档案与常客认识', html, (el) => {
      const syncFields = () => {
        el.querySelectorAll('[data-m-field]').forEach(inp => {
          const i = Number(inp.dataset.idx);
          if (members[i]) members[i][inp.dataset.mField] = inp.value;
        });
        p.homeLayoutSummary = el.querySelector('#profLayout').value.trim();
        p.dailyRoutines = el.querySelector('#profRoutines').value.trim();
        p.deviceProtectionRules = el.querySelector('#profProtect').value.trim();
        p.petsAndCareNotes = el.querySelector('#profCare').value.trim();
      };

      el.querySelector('#profAddMemberBtn')?.addEventListener('click', () => {
        syncFields();
        members.push({
          id: `m_${Math.random().toString(36).slice(2, 10)}`,
          name: '',
          nickname: '',
          role: 'MEMBER',
          relationTag: '家人',
          appearanceNotes: '',
          bio: '',
          linkedDeviceTag: '',
          referencePhotoId: null,
        });
        renderSheet();
      });

      el.querySelectorAll('[data-mem-del]').forEach(btn => {
        btn.addEventListener('click', () => {
          syncFields();
          members.splice(Number(btn.dataset.memDel), 1);
          renderSheet();
        });
      });

      el.querySelectorAll('[data-mem-photo-upload]').forEach(inp => {
        inp.addEventListener('change', async () => {
          const file = inp.files?.[0];
          if (!file) return;
          syncFields();
          const idx = Number(inp.dataset.idx);
          const m = members[idx];
          if (!m.name.trim()) return showToast('请先填写该人物姓名后再上传参考照');
          try {
            // Ensure member exists in persisted profile before uploading photo
            state.profile = await apiJson('/api/profile', { method: 'POST', body: JSON.stringify({ ...p, members }) });
            const res = await fetch(`/api/profile/members/${encodeURIComponent(m.id)}/photo`, {
              method: 'POST',
              credentials: 'same-origin',
              headers: { 'Content-Type': file.type || 'application/octet-stream' },
              body: await file.arrayBuffer(),
            });
            const data = await res.json();
            if (!res.ok) throw new Error(data?.error || `HTTP ${res.status}`);
            m.referencePhotoId = data.referencePhotoId;
            state.profile = await apiJson('/api/profile');
            showToast('参考照已压缩保存（≤384px）');
            renderSheet();
            renderMineView();
          } catch (e) { showToast(`上传失败：${e.message}`); }
        });
      });

      el.querySelectorAll('[data-mem-photo-del]').forEach(btn => {
        btn.addEventListener('click', async () => {
          syncFields();
          const idx = Number(btn.dataset.idx);
          const mid = btn.dataset.memPhotoDel;
          try {
            await apiJson(`/api/profile/members/${encodeURIComponent(mid)}/photo`, { method: 'DELETE' });
            if (members[idx]) members[idx].referencePhotoId = null;
            state.profile = await apiJson('/api/profile');
            showToast('参考照已删除并立即停用');
            renderSheet();
            renderMineView();
          } catch (e) { showToast(e.message); }
        });
      });

      el.querySelector('#profSaveBtn')?.addEventListener('click', async () => {
        syncFields();
        const validMembers = members.filter(m => (m.name || '').trim().length > 0);
        try {
          state.profile = await apiJson('/api/profile', {
            method: 'POST',
            body: JSON.stringify({ ...p, members: validMembers }),
          });
          showToast('家庭档案已保存并同步到管家记忆');
          closeSheet();
          renderOnboardingBanner();
          renderMineView();
        } catch (e) { showToast(e.message); }
      });
    });
  };
  renderSheet();
}

async function openMemoryCenterSheet() {
  await refreshMemories();
  const list = state.memories || [];
  const tierLabel = (m) => {
    if (m.tier === 'OVERRIDE_CONSTRAINT') return `<span class="mem-pill override">红线禁令</span>`;
    if (m.tier === 'CANDIDATE') return `<span class="mem-pill cand">候选观察</span>`;
    if (m.sourceKind === 'USER_TOLD') return `<span class="mem-pill l1">常驻家规</span>`;
    return `<span class="mem-pill l1">${esc(m.tier)}</span>`;
  };
  const html = `
    <div class="sheet-form">
      <div style="display:flex;gap:8px">
        <input id="memNewNoteInput" class="sheet-input" style="flex:1" placeholder="新增一条常驻家规（如：周末上午别叫我起床）" maxlength="160" />
        <button type="button" id="memAddNoteBtn" class="primary-btn" style="padding:0 14px;white-space:nowrap">记住</button>
      </div>
      <div class="group-card">
        ${list.length ? list.map(m => `
          <div class="group-row">
            <div class="group-row-main">
              <div class="group-row-title" style="font-size:13.5px">${tierLabel(m)}${esc(m.content)}</div>
              <div class="group-row-sub">${m.roomId ? `${esc(getRoomDisplayName(m.roomId))} · ` : ''}更新于 ${fmtTime(m.updatedAtMs)}</div>
            </div>
            <div style="display:flex;gap:6px;flex-shrink:0">
              ${m.tier === 'CANDIDATE' ? `<button type="button" class="eng-mini-btn active" data-mem-confirm="${esc(m.memoryId)}">确认</button>` : ''}
              <button type="button" class="eng-mini-btn" data-mem-remove="${esc(m.memoryId)}">删除</button>
            </div>
          </div>
        `).join('') : `<div class="group-row"><div class="group-row-sub">暂无记忆条目，可在上方直接输入一条家规。</div></div>`}
      </div>
    </div>
  `;
  openSheet('管家记忆中心', html, (el) => {
    el.querySelector('#memAddNoteBtn')?.addEventListener('click', async () => {
      const note = el.querySelector('#memNewNoteInput').value.trim();
      if (!note) return showToast('请输入家规内容');
      try {
        await apiJson('/api/memories/note', { method: 'POST', body: JSON.stringify({ note }) });
        showToast('已写入 L1 常驻家规');
        openMemoryCenterSheet();
      } catch (e) { showToast(e.message); }
    });
    el.querySelectorAll('[data-mem-confirm]').forEach(btn => {
      btn.addEventListener('click', async () => {
        try {
          await apiJson(`/api/memories/${encodeURIComponent(btn.dataset.memConfirm)}/confirm`, {
            method: 'POST',
            body: JSON.stringify({ promoteToConfirmed: true }),
          });
          showToast('已确认晋升为常驻记忆');
          openMemoryCenterSheet();
        } catch (e) { showToast(e.message); }
      });
    });
    el.querySelectorAll('[data-mem-remove]').forEach(btn => {
      btn.addEventListener('click', async () => {
        try {
          await apiJson(`/api/memories/${encodeURIComponent(btn.dataset.memRemove)}`, { method: 'DELETE' });
          showToast('已删除记忆');
          openMemoryCenterSheet();
        } catch (e) { showToast(e.message); }
      });
    });
  });
}

async function openPrivacyAndMaskSheet(focusCamId = null) {
  await Promise.allSettled([refreshWorldAndOverview(), refreshCamerasLive()]);
  const paused = state.overview?.perceptionPaused === true;
  const cams = state.world?.topology?.cameras || [];
  let selectedCamId = focusCamId || cams[0]?.id || '';

  const renderMaskSheet = () => {
    const cam = cams.find(c => c.id === selectedCamId) || cams[0] || null;
    const masks = cam?.privacyMasks || [];
    const snapUrl = cam ? `/api/cameras/${encodeURIComponent(cam.id)}/snapshot.jpg?t=${Date.now()}` : '';
    const html = `
      <div class="sheet-form">
        <div class="group-card">
          <div class="group-row">
            <div class="group-row-main">
              <div class="group-row-title">全屋感知休眠（一键暂停巡检）</div>
              <div class="group-row-sub">开启后暂停后台被动视觉看图与自动巡检，仅响应你的主动对话</div>
            </div>
            <button type="button" id="privPauseSw" class="mi-switch ${paused ? 'on' : ''}"></button>
          </div>
        </div>

        ${cams.length ? `
          <div class="section-label">机位前置隐私涂黑遮罩（修改后立即清空旧图缓存）</div>
          <select id="maskCamSel" class="mi-select" style="width:100%">
            ${cams.map(c => `<option value="${esc(c.id)}" ${c.id === cam?.id ? 'selected' : ''}>${esc(c.name)} (${(c.privacyMasks || []).length} 个遮罩)</option>`).join('')}
          </select>
          ${cam?.enabled ? `
            <div class="eng-evidence-wrap" style="margin-top:4px">
              <img class="eng-evidence-img" src="${esc(snapUrl)}" alt="${esc(cam.name)}" style="max-height:190px" />
              <div class="eng-evidence-bar"><span>当前涂黑后实拍预览</span><span>坐标 0.0~1.0</span></div>
            </div>
          ` : `<div class="eng-meta">该机位未开启视觉接入，配置好的遮罩会在接入后自动生效。</div>`}

          <div class="group-card">
            ${masks.length ? masks.map((mk, idx) => {
              const r = Array.isArray(mk.rect) && mk.rect.length >= 4 ? mk.rect : [0, 0, 0, 0];
              return `
              <div class="group-row">
                <div class="group-row-main">
                  <div class="group-row-title">${esc(mk.label || `遮罩 #${idx + 1}`)}</div>
                  <div class="group-row-sub">x=${Number(r[0]).toFixed(2)}, y=${Number(r[1]).toFixed(2)}, w=${Number(r[2]).toFixed(2)}, h=${Number(r[3]).toFixed(2)}</div>
                </div>
                <button type="button" class="eng-mini-btn" data-mask-del="${idx}">删除</button>
              </div>
            `;
            }).join('') : `<div class="group-row"><div class="group-row-sub">当前机位暂无隐私涂黑遮罩。</div></div>`}
          </div>

          <div class="sheet-row-2">
            <input id="mkLabel" class="sheet-input" placeholder="区域名称（如床铺/电脑屏）" />
            <div style="display:flex;gap:6px">
              <button type="button" id="mkPresetBottomRight" class="eng-mini-btn" style="flex:1">右下角快捷遮罩</button>
            </div>
          </div>
          <div class="sheet-row-2">
            <input id="mkX" type="number" step="0.05" min="0" max="0.95" value="0.0" class="sheet-input" placeholder="x (0~1)" />
            <input id="mkY" type="number" step="0.05" min="0" max="0.95" value="0.6" class="sheet-input" placeholder="y (0~1)" />
          </div>
          <div class="sheet-row-2">
            <input id="mkW" type="number" step="0.05" min="0.05" max="1" value="0.4" class="sheet-input" placeholder="宽 width" />
            <input id="mkH" type="number" step="0.05" min="0.05" max="1" value="0.4" class="sheet-input" placeholder="高 height" />
          </div>
          <button type="button" id="mkAddBtn" class="primary-btn">添加并立即生效</button>
        ` : `<div class="eng-card"><div class="eng-meta">当前住宅暂无摄像头机位。</div></div>`}
      </div>
    `;
    openSheet('隐私遮罩与感知休眠', html, (el) => {
      el.querySelector('#privPauseSw')?.addEventListener('click', async () => {
        try {
          await apiJson('/api/perception/paused', { method: 'POST', body: JSON.stringify({ paused: !paused }) });
          showToast(!paused ? '已开启全屋感知休眠' : '已恢复全屋实时感知');
          await refreshWorldAndOverview();
          renderMineView();
          openPrivacyAndMaskSheet(selectedCamId);
        } catch (e) { showToast(e.message); }
      });
      el.querySelector('#maskCamSel')?.addEventListener('change', (ev) => {
        selectedCamId = ev.target.value;
        renderMaskSheet();
      });
      const saveMasks = async (nextMasks) => {
        if (!cam) return;
        try {
          await apiJson(`/api/privacy-masks/${encodeURIComponent(cam.id)}`, {
            method: 'POST',
            body: JSON.stringify({ masks: nextMasks }),
          });
          showToast('隐私遮罩已保存并已清空该机位历史帧缓存');
          await refreshWorldAndOverview();
          openPrivacyAndMaskSheet(cam.id);
        } catch (e) { showToast(e.message); }
      };
      el.querySelectorAll('[data-mask-del]').forEach(btn => {
        btn.addEventListener('click', () => {
          const next = masks.filter((_, i) => i !== Number(btn.dataset.maskDel));
          saveMasks(next);
        });
      });
      el.querySelector('#mkPresetBottomRight')?.addEventListener('click', () => {
        saveMasks([...masks, { label: '右下角隐私区', rect: [0.55, 0.55, 0.45, 0.45] }]);
      });
      el.querySelector('#mkAddBtn')?.addEventListener('click', () => {
        const x = Math.max(0, Math.min(0.95, Number(el.querySelector('#mkX').value || 0)));
        const y = Math.max(0, Math.min(0.95, Number(el.querySelector('#mkY').value || 0)));
        const width = Math.max(0.05, Math.min(1, Number(el.querySelector('#mkW').value || 0.3)));
        const height = Math.max(0.05, Math.min(1, Number(el.querySelector('#mkH').value || 0.3)));
        const label = el.querySelector('#mkLabel').value.trim() || `隐私区 ${masks.length + 1}`;
        saveMasks([...masks, { label, rect: [x, y, width, height] }]);
      });
    });
  };
  renderMaskSheet();
}

function openCustomGatewaySheet() {
  const ai = state.aiSettings || {};
  const html = `
    <div class="sheet-form">
      <div class="eng-meta">支持任何 OpenAI 兼容协议端点，包括本机或局域网的 Ollama (<code>http://127.0.0.1:11434/v1</code>)、vLLM、LM Studio 或自定义中转网关。API Key 仅保存在本机 SQLite 配置中，界面不回显明文，且切换地址时不会把默认网关密钥转发到新地址。</div>
      <div>
        <label class="sheet-field-label">OpenAI 兼容 Base URL</label>
        <input id="gwUrlInput" class="sheet-input" value="${esc(ai.gatewayBaseUrl || '')}" placeholder="http://127.0.0.1:11434/v1" />
      </div>
      <div>
        <label class="sheet-field-label">自定义主模型名称（支持视觉模型如 qwen2.5vl:7b / gpt-6.1-terra）</label>
        <input id="gwModelInput" class="sheet-input" value="${esc(ai.primaryModel || '')}" placeholder="gpt-6.1-terra 或 qwen2.5vl:7b" />
      </div>
      <div>
        <label class="sheet-field-label">API Key（可选，留空保持当前密钥不变；本机 Ollama 可填 ollama）</label>
        <input id="gwKeyInput" type="password" class="sheet-input" placeholder="留空表示不修改现有 API Key" autocomplete="off" />
      </div>
      <div style="display:flex;gap:8px">
        <button type="button" id="gwSaveBtn" class="primary-btn" style="flex:1">保存并热切换</button>
        <button type="button" id="gwResetBtn" class="secondary-btn">恢复默认网关</button>
      </div>
    </div>
  `;
  openSheet('自定义网关 / 本地模型', html, (el) => {
    el.querySelector('#gwSaveBtn')?.addEventListener('click', async () => {
      const gatewayBaseUrl = el.querySelector('#gwUrlInput').value.trim();
      const primaryModel = el.querySelector('#gwModelInput').value.trim();
      const gatewayApiKey = el.querySelector('#gwKeyInput').value.trim();
      if (!gatewayBaseUrl) return showToast('请输入有效的 http:// 或 https:// 网关地址');
      try {
        const patch = { gatewayBaseUrl };
        if (primaryModel) patch.primaryModel = primaryModel;
        if (gatewayApiKey) patch.gatewayApiKey = gatewayApiKey;
        state.aiSettings = await apiJson('/api/settings/ai', { method: 'POST', body: JSON.stringify(patch) });
        showToast('模型网关已热切换生效');
        closeSheet();
        renderMineView();
        renderChatGreeting();
        updateHealthDot();
      } catch (e) { showToast(e.message); }
    });
    el.querySelector('#gwResetBtn')?.addEventListener('click', async () => {
      try {
        state.aiSettings = await apiJson('/api/settings/ai', {
          method: 'POST',
          body: JSON.stringify({ resetGatewayToDefault: true, primaryModel: 'gpt-6.1-terra' }),
        });
        showToast('已恢复默认主机网关配置');
        closeSheet();
        renderMineView();
        renderChatGreeting();
        updateHealthDot();
      } catch (e) { showToast(e.message); }
    });
  });
}

async function openXiaomiQrSheet() {
  openSheet('小米账号扫码授权', `<div class="eng-card">正在向小米账号服务器申请二维码…</div>`);
  try {
    const start = await apiJson('/api/miot/qr/start', { method: 'POST', body: JSON.stringify({ region: 'cn' }) });
    openSheet('小米账号扫码授权', `
      <div style="text-align:center;display:flex;flex-direction:column;gap:12px;align-items:center">
        <div class="group-row-sub">请使用手机浏览器或米家 App 打开以下授权链接完成登录确认：</div>
        <a href="${esc(start.qrContentUrl)}" target="_blank" rel="noopener" class="primary-btn" style="text-decoration:none">打开小米登录确认页</a>
        <div id="qrPollStatus" class="eng-meta">等待扫码确认中…</div>
      </div>
    `);
    const poll = async () => {
      if (document.getElementById('sheetBackdrop').hidden) return;
      const r = await apiJson('/api/miot/qr/poll', { method: 'POST', body: JSON.stringify({ challengeId: start.challengeId }) });
      const st = document.getElementById('qrPollStatus');
      if (st) st.textContent = r.message;
      if (r.state === 'AUTHENTICATED') {
        showToast(r.message);
        closeSheet();
        await bootstrapAll();
      } else if (r.state === 'WAITING') {
        setTimeout(poll, 1800);
      }
    };
    setTimeout(poll, 1800);
  } catch (e) {
    showToast(e.message);
    closeSheet();
  }
}

// ---------------- Lightbox ----------------
function openLightbox(src, caption) {
  document.getElementById('lightboxImg').src = src;
  document.getElementById('lightboxCaption').textContent = caption || '';
  document.getElementById('lightbox').hidden = false;
}

// ---------------- Optional Secure-Context Mic Input ----------------
function initMicButtonIfSupported() {
  const micBtn = document.getElementById('micBtn');
  if (!window.isSecureContext || !navigator.mediaDevices?.getUserMedia || typeof MediaRecorder === 'undefined') {
    micBtn.hidden = true;
    return;
  }
  micBtn.hidden = false;
  micBtn.innerHTML = ICONS.mic;
  micBtn.addEventListener('click', async () => {
    if (state.recording) {
      state.mediaRecorder?.stop();
      return;
    }
    try {
      const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
      const chunks = [];
      const mr = new MediaRecorder(stream);
      state.mediaRecorder = mr;
      state.recording = true;
      micBtn.classList.add('recording');
      mr.ondataavailable = (e) => { if (e.data.size) chunks.push(e.data); };
      mr.onstop = async () => {
        state.recording = false;
        micBtn.classList.remove('recording');
        stream.getTracks().forEach(t => t.stop());
        const blob = new Blob(chunks, { type: mr.mimeType || 'audio/webm' });
        showToast('正在离线转写语音…');
        try {
          const res = await fetch('/api/audio/transcribe', {
            method: 'POST',
            credentials: 'same-origin',
            headers: { 'Content-Type': blob.type || 'application/octet-stream' },
            body: blob,
          });
          const data = await res.json();
          if (data.text) {
            await sendChatMessage(data.text, 'WEB_VOICE');
          } else {
            showToast('未识别到清晰语音');
          }
        } catch (e) { showToast(`语音转写失败：${e.message}`); }
      };
      mr.start();
      showToast('录音中，再次点击结束并发送');
    } catch (e) {
      showToast(`无法打开麦克风：${e.message}`);
    }
  });
}

// ---------------- Init Bindings ----------------
function initStaticIconsAndBindings() {
  document.querySelectorAll('.nav-icon').forEach(el => {
    el.innerHTML = ICONS[el.dataset.icon] || '';
  });
  document.getElementById('refreshDevicesBtn').innerHTML = ICONS.refresh;
  document.getElementById('refreshSmartBtn').innerHTML = ICONS.refresh;
  applyTheme(state.theme);

  document.querySelectorAll('.nav-item').forEach(btn => {
    btn.addEventListener('click', () => switchTab(btn.dataset.tab));
  });

  document.getElementById('themeToggleBtn').addEventListener('click', () => applyTheme(state.theme === 'dark' ? 'light' : 'dark'));
  document.getElementById('mineThemeBtn').addEventListener('click', () => applyTheme(state.theme === 'dark' ? 'light' : 'dark'));
  document.getElementById('homeSwitcherBtn').addEventListener('click', openHomeSwitcherSheet);
  document.getElementById('houseModeChipBtn').addEventListener('click', openHouseModeSheet);
  document.getElementById('envSummaryBar').addEventListener('click', openWeatherAndEnvSheet);

  document.getElementById('refreshDevicesBtn').addEventListener('click', async () => {
    const btn = document.getElementById('refreshDevicesBtn');
    btn.classList.add('spinning');
    try {
      await apiJson('/api/miot/refresh', { method: 'POST' });
      await Promise.allSettled([refreshWorldAndOverview(), refreshCamerasLive()]);
      renderDevicesView();
      showToast('设备状态已同步');
    } catch (e) { showToast(e.message); }
    finally { btn.classList.remove('spinning'); }
  });

  document.getElementById('refreshSmartBtn').addEventListener('click', async () => {
    await refreshSmartData();
    renderSmartView();
    showToast('已刷新');
  });

  // Chat composer + Slash Command Autocomplete
  const input = document.getElementById('chatInput');
  const sendBtn = document.getElementById('sendBtn');
  input.addEventListener('input', () => {
    input.style.height = 'auto';
    input.style.height = Math.min(120, input.scrollHeight) + 'px';
    sendBtn.disabled = input.value.trim().length === 0;
    updateSlashMenuFromInput(input.value);
  });
  input.addEventListener('keydown', (e) => {
    const slashOpen = state.slashVisibleItems.length > 0 && !document.getElementById('slashMenu').hidden;
    if (slashOpen) {
      if (e.key === 'ArrowDown') {
        e.preventDefault();
        state.slashActiveIdx = (state.slashActiveIdx + 1) % state.slashVisibleItems.length;
        updateSlashMenuFromInput(input.value);
        return;
      }
      if (e.key === 'ArrowUp') {
        e.preventDefault();
        state.slashActiveIdx = (state.slashActiveIdx - 1 + state.slashVisibleItems.length) % state.slashVisibleItems.length;
        updateSlashMenuFromInput(input.value);
        return;
      }
      if (e.key === 'Escape') {
        e.preventDefault();
        closeSlashMenu();
        return;
      }
      if (e.key === 'Tab' || (e.key === 'Enter' && !e.shiftKey)) {
        e.preventDefault();
        const picked = state.slashVisibleItems[state.slashActiveIdx];
        if (picked) executePickedSlashCommand(picked);
        return;
      }
    }
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      if (!sendBtn.disabled) sendChatMessage(input.value);
    }
  });
  // Hide bottom tab bar when virtual keyboard opens on narrow mobile viewports
  input.addEventListener('focus', () => {
    if (window.innerWidth < 1024 && window.innerHeight < 700) document.body.classList.add('keyboard-open');
    updateSlashMenuFromInput(input.value);
  });
  input.addEventListener('blur', () => {
    document.body.classList.remove('keyboard-open');
    setTimeout(closeSlashMenu, 140);
  });

  sendBtn.addEventListener('click', () => sendChatMessage(input.value));
  document.querySelectorAll('.starter-pill').forEach(p => {
    p.addEventListener('click', () => sendChatMessage(p.dataset.prompt));
  });

  // Engineering mode toggles
  document.getElementById('engToggleBtn').addEventListener('click', () => setEngineeringOpen(!state.engOpen));
  document.getElementById('engCloseBtn').addEventListener('click', () => setEngineeringOpen(false));
  document.querySelectorAll('.eng-tab').forEach(btn => {
    btn.addEventListener('click', () => {
      state.engTab = btn.dataset.engTab;
      if (state.engTab === 'mind') refreshSituation().then(() => { if (state.engTab === 'mind') renderEngineeringBody(); });
      if (state.engTab === 'eyes') refreshCamerasLive().then(() => { if (state.engTab === 'eyes') renderEngineeringBody(false); });
      renderEngineeringBody(true);
    });
  });

  // Sheet & lightbox close
  document.getElementById('sheetCloseBtn').addEventListener('click', closeSheet);
  document.getElementById('sheetBackdrop').addEventListener('click', (e) => {
    if (e.target.id === 'sheetBackdrop') closeSheet();
  });
  document.getElementById('lightboxClose').addEventListener('click', () => { document.getElementById('lightbox').hidden = true; });
  document.getElementById('lightbox').addEventListener('click', (e) => {
    if (e.target.id === 'lightbox') document.getElementById('lightbox').hidden = true;
  });

  // Optional passcode auth login
  document.getElementById('authLoginBtn').addEventListener('click', async () => {
    const passcode = document.getElementById('authPasscodeInput').value;
    try {
      await apiJson('/api/auth/login', { method: 'POST', body: JSON.stringify({ passcode }) });
      document.getElementById('authError').textContent = '';
      document.getElementById('authGate').hidden = true;
      await bootstrapAll();
    } catch (e) {
      document.getElementById('authError').textContent = e.message;
    }
  });

  initMicButtonIfSupported();
}

initStaticIconsAndBindings();
bootstrapAll();
