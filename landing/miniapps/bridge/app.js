/**
 * Hydra Bridges miniapp (Telegram) — UI logic.
 * Works in two modes:
 *  - backend mode: calls Bridge API when available
 *  - demo mode: local in-browser simulation (no server), so UI is usable standalone
 *
 * No secrets are persisted here except demo UI state in localStorage.
 */
(() => {
  'use strict';

  // --- DOM refs ---
  const statusBadge = document.getElementById('statusBadge');
  const statusBadgeText = document.getElementById('statusBadgeText');
  const statusText = document.getElementById('statusText');
  const statusDesc = document.getElementById('statusDesc');
  const metaMode = document.getElementById('metaMode');
  const metaAccount = document.getElementById('metaAccount');
  const feedbackEl = document.getElementById('feedback');

  const phoneInput = document.getElementById('phoneInput');
  const codeInput = document.getElementById('codeInput');
  const passwordInput = document.getElementById('passwordInput');
  const togglePasswordBtn = document.getElementById('togglePasswordBtn');

  const connectBtn = document.getElementById('connectBtn');
  const sendCodeBtn = document.getElementById('sendCodeBtn');
  const confirmCodeBtn = document.getElementById('confirmCodeBtn');
  const disconnectBtn = document.getElementById('disconnectBtn');
  const syncBtn = document.getElementById('syncBtn');

  const chatListEl = document.getElementById('chatList');
  const chatSearchEl = document.getElementById('chatSearch');
  const selectAllBtn = document.getElementById('selectAllBtn');
  const clearAllBtn = document.getElementById('clearAllBtn');
  const selectedCounterEl = document.getElementById('selectedCounter');
  const chatFiltersEl = document.getElementById('chatFilters');
  const syncStatusEl = document.getElementById('syncStatus');
  const syncSubEl = document.getElementById('syncSub');
  const joinTargetInput = document.getElementById('joinTargetInput');
  const joinChatBtn = document.getElementById('joinChatBtn');
  const newChatTitleInput = document.getElementById('newChatTitleInput');
  const newChatKind = document.getElementById('newChatKind');
  const createChatBtn = document.getElementById('createChatBtn');
  const manageFeedback = document.getElementById('manageFeedback');
  const bridgeTabsEl = document.getElementById('bridgeTabs');
  const accountPanelEl = document.getElementById('accountPanel');
  const chatsPanelEl = document.getElementById('chatsPanel');
  const tabChatsCountEl = document.getElementById('tabChatsCount');
  const loginFormEl = document.getElementById('loginForm');
  const tabButtons = bridgeTabsEl ? Array.from(bridgeTabsEl.querySelectorAll('.bridge-tab')) : [];


  // --- Config / storage ---
  const STORAGE_KEY = 'hydra_bridge_demo_v1';
  const params = new URLSearchParams(window.location.search);
  // API base can be injected by host (?api=...) or global; default is same-origin.
  const API_BASE = (params.get('api') || window.HYDRA_BRIDGE_API || '/api/me/bridge').replace(/\/$/, '');

  // Подписанный initData приходит из Hydra WebView асинхронно: сначала
  // доступен неподписанный фолбэк, а позже window.__HYDRA_INIT_DATA с hash=.
  function hydraInitData() {
    try {
      const pushed = window.__HYDRA_INIT_DATA || '';
      if (pushed && pushed.indexOf('hash=') >= 0) return pushed;
      const H = window.Hydra;
      if (H && typeof H.initData === 'function') return H.initData() || '';
      return pushed;
    } catch (_) {
      return '';
    }
  }
  function hasSignedInitData() {
    return hydraInitData().indexOf('hash=') >= 0;
  }
  async function waitSignedInitData() {
    if (hasSignedInitData() || !window.Hydra) return hydraInitData();
    for (let i = 0; i < 32; i++) {
      await sleep(250);
      if (hasSignedInitData()) break;
    }
    return hydraInitData();
  }

  // Demo chat catalog (shown in demo mode or as a safe fallback).
  const DEMO_CHATS = [
    { id: 'tg-c-1001', title: 'Команда Hydra', kind: 'group', meta: 'группа · 12 участников', avatar: 'КH' },
    { id: 'tg-ch-2001', title: 'Новости проекта', kind: 'channel', meta: 'канал · 1 204 подписчика', avatar: 'НП' },
    { id: 'tg-u-3001', title: 'Алексей', kind: 'private', meta: 'личный чат', avatar: 'А' },
    { id: 'tg-c-1002', title: 'Поддержка', kind: 'group', meta: 'группа · 3 участника', avatar: 'П' },
    { id: 'tg-ch-2002', title: 'Релизы Hydra', kind: 'channel', meta: 'канал · 860 подписчиков', avatar: 'РH' },
    { id: 'tg-u-3002', title: 'Мария', kind: 'private', meta: 'личный чат', avatar: 'М' }
  ];

  // --- App state ---
  const state = {
    mode: 'checking', // checking | demo | backend
    status: 'disconnected', // disconnected | connecting | code_sent | password_needed | connected | error
    account: null, // { phone, name }
    chats: [],
    selectedIds: new Set(),
    syncedIds: new Set(),
    lastSyncAt: null,
    busy: false,
    filter: '',
    kindFilter: 'all',
    activeTab: ''
  };

  // --- Helpers ---
  function nowIso() {
    return new Date().toISOString();
  }

  function formatTime(iso) {
    try {
      const d = new Date(iso);
      return d.toLocaleString('ru-RU', { hour: '2-digit', minute: '2-digit', day: '2-digit', month: '2-digit' });
    } catch (_) {
      return 'только что';
    }
  }

  function maskPhone(phone) {
    const digits = String(phone || '').replace(/\D/g, '');
    if (digits.length < 4) return phone || '—';
    return '+' + digits.slice(0, 2) + ' ••• •• •• ' + digits.slice(-2);
  }

  function setFeedback(message, tone) {
    feedbackEl.textContent = message || '';
    if (tone) {
      feedbackEl.dataset.tone = tone;
    } else {
      delete feedbackEl.dataset.tone;
    }
  }

  function saveDemoState() {
    // Persist only safe demo UI state (no passwords/codes).
    const payload = {
      status: state.status,
      account: state.account,
      selectedIds: Array.from(state.selectedIds),
      syncedIds: Array.from(state.syncedIds),
      lastSyncAt: state.lastSyncAt,
      chats: state.chats
    };
    try {
      localStorage.setItem(STORAGE_KEY, JSON.stringify(payload));
    } catch (_) {
      // localStorage may be unavailable (private mode/restrictions) — ignore.
    }
  }

  function loadDemoState() {
    try {
      const raw = localStorage.getItem(STORAGE_KEY);
      if (!raw) return false;
      const data = JSON.parse(raw);
      if (!data || typeof data !== 'object') return false;
      if (data.account) state.account = data.account;
      if (Array.isArray(data.chats) && data.chats.length) state.chats = data.chats;
      if (Array.isArray(data.selectedIds)) state.selectedIds = new Set(data.selectedIds);
      if (Array.isArray(data.syncedIds)) state.syncedIds = new Set(data.syncedIds);
      if (data.lastSyncAt) state.lastSyncAt = data.lastSyncAt;
      if (typeof data.status === 'string') state.status = data.status;
      return true;
    } catch (_) {
      return false;
    }
  }

  function clearDemoState() {
    try {
      localStorage.removeItem(STORAGE_KEY);
    } catch (_) {
      // ignore
    }
  }

  // --- Rendering ---
  const STATUS_UI = {
    disconnected: {
      badge: 'Не подключено',
      tone: 'neutral',
      text: 'Не подключено',
      desc: 'Нажмите «Подключить Telegram», чтобы начать. В демо-режиме можно проверить интерфейс без сервера.'
    },
    connecting: {
      badge: 'Подключение…',
      tone: 'progress',
      text: 'Подключение',
      desc: 'Отправляем запрос на сервер моста. Это может занять несколько секунд.'
    },
    code_sent: {
      badge: 'Ожидает код',
      tone: 'warn',
      text: 'Ожидается код из Telegram',
      desc: 'Введите код подтверждения, который пришёл в Telegram или по SMS. Если включена 2FA, понадобится пароль.'
    },
    password_needed: {
      badge: 'Нужен пароль 2FA',
      tone: 'warn',
      text: 'Нужна двухфакторная защита',
      desc: 'Аккаунт защищён паролем 2FA. Введите пароль, чтобы завершить подключение.'
    },
    connected: {
      badge: 'Подключено',
      tone: 'ok',
      text: 'Telegram подключён',
      desc: 'Аккаунт подключён. Выберите чаты и запустите синхронизацию, чтобы они появились в Hydra.'
    },
    error: {
      badge: 'Ошибка',
      tone: 'danger',
      text: 'Ошибка подключения',
      desc: 'Не удалось выполнить действие. Проверьте данные и попробуйте снова.'
    }
  };

  function getStatusUi() {
    return STATUS_UI[state.status] || STATUS_UI.disconnected;
  }

  function renderStatus() {
    const ui = getStatusUi();
    statusBadge.dataset.tone = ui.tone;
    statusBadgeText.textContent = ui.badge;
    statusText.textContent = ui.text;
    statusDesc.textContent = ui.desc;

    // Mode label is explicit so demo mode is never confusing.
    if (state.mode === 'checking') {
      metaMode.textContent = 'Режим: проверка сервера…';
    } else if (state.mode === 'demo') {
      metaMode.textContent = 'Режим: демо (без backend)';
    } else {
      metaMode.textContent = 'Режим: сервер Hydra';
    }

    if (state.account && (state.account.phone || state.account.name)) {
      const phoneLabel = state.account.phone ? maskPhone(state.account.phone) : '';
      const label = state.account.name ? (state.account.name + (phoneLabel ? ' · ' : '')) : '';
      metaAccount.textContent = 'Аккаунт: ' + label + phoneLabel;
    } else {
      metaAccount.textContent = 'Аккаунт: не подключён';
    }

    renderActions();
  }

  function renderActions() {
    const connected = state.status === 'connected';
    const waitingCode = state.status === 'code_sent' || state.status === 'password_needed';
    const busy = state.busy;

    connectBtn.disabled = busy || connected || waitingCode;
    sendCodeBtn.disabled = busy || connected;
    confirmCodeBtn.disabled = busy || connected || (!waitingCode && state.status !== 'connecting');
    disconnectBtn.disabled = busy || (!connected && !waitingCode && state.status !== 'error' && !state.account);
    syncBtn.disabled = busy || !connected;

    // Make the primary action obvious for the current step.
    connectBtn.style.display = connected ? 'none' : 'inline-flex';
    confirmCodeBtn.style.display = connected ? 'none' : 'inline-flex';
    if (loginFormEl) loginFormEl.style.display = connected ? 'none' : '';
  }

  function getFilteredChats() {
    const q = state.filter.trim().toLowerCase();
    return state.chats.filter((chat) => {
      if (state.kindFilter !== 'all' && (chat.kind || 'group') !== state.kindFilter) return false;
      if (!q) return true;
      const hay = (chat.title + ' ' + (chat.meta || '')).toLowerCase();
      return hay.indexOf(q) !== -1;
    });
  }

  function renderChatFilters() {
    if (!chatFiltersEl) return;
    const counts = { all: state.chats.length, private: 0, group: 0, channel: 0 };
    state.chats.forEach((chat) => {
      const kind = chat.kind || 'group';
      if (counts[kind] !== undefined) counts[kind] += 1;
      else counts.group += 1;
    });
    chatFiltersEl.querySelectorAll('.filter-chip').forEach((chip) => {
      const kind = chip.dataset.kind || 'all';
      chip.classList.toggle('is-active', kind === state.kindFilter);
      const cnt = chip.querySelector('.filter-count');
      if (cnt) cnt.textContent = String(counts[kind] || 0);
    });
  }

  function renderChats() {
    renderChatFilters();
    const chats = getFilteredChats();
    chatListEl.innerHTML = '';

    if (!chats.length) {
      const empty = document.createElement('div');
      empty.className = 'empty-state';
      empty.textContent = state.chats.length
        ? 'По запросу ничего не найдено. Измените строку поиска.'
        : 'Список чатов пока пуст. Подключите Telegram и нажмите «Синхронизировать».';
      chatListEl.appendChild(empty);
      renderCounter();
      return;
    }

    chats.forEach((chat) => {
      const item = document.createElement('label');
      item.className = 'chat-item';
      item.setAttribute('data-chat-id', chat.id);

      const check = document.createElement('input');
      check.type = 'checkbox';
      check.className = 'chat-check';
      check.checked = state.selectedIds.has(chat.id);
      check.dataset.id = chat.id;
      check.addEventListener('change', onChatToggle);

      const avatar = document.createElement('div');
      avatar.className = 'chat-avatar type-' + (chat.kind || 'group');
      const fallback = document.createElement('span');
      fallback.className = 'chat-avatar-fallback';
      fallback.textContent = chat.avatar || (chat.title || '?').slice(0, 1).toUpperCase();
      avatar.appendChild(fallback);
      if (chat.hasPhoto && state.mode === 'backend') {
        const img = document.createElement('img');
        img.className = 'chat-avatar-img';
        img.alt = '';
        img.loading = 'lazy';
        img.src = API_BASE + '/telegram/avatar?chat_id=' + encodeURIComponent(chat.id)
          + '&initData=' + encodeURIComponent(hydraInitData());
        img.addEventListener('load', () => avatar.classList.add('has-img'));
        img.addEventListener('error', () => { img.remove(); });
        avatar.appendChild(img);
      }

      const body = document.createElement('div');
      body.className = 'chat-body';

      const top = document.createElement('div');
      top.className = 'chat-top';

      const name = document.createElement('p');
      name.className = 'chat-name';
      name.textContent = chat.title || 'Без названия';

      const st = document.createElement('span');
      const synced = state.syncedIds.has(chat.id);
      const selected = state.selectedIds.has(chat.id);
      st.className = 'chat-state' + (synced && selected ? ' is-on' : '');
      st.textContent = synced && selected ? 'синхр.' : (selected ? 'выбран' : 'выкл.');

      top.appendChild(name);
      top.appendChild(st);

      const metaRow = document.createElement('div');
      metaRow.className = 'chat-meta-row';

      const meta = document.createElement('p');
      meta.className = 'chat-meta';
      meta.textContent = chat.meta || describeKind(chat.kind);

      metaRow.appendChild(meta);
      if (state.status === 'connected') {
        const leaveBtn = document.createElement('button');
        leaveBtn.type = 'button';
        leaveBtn.className = 'btn btn-ghost btn-small chat-leave';
        leaveBtn.dataset.action = 'leave';
        leaveBtn.dataset.id = chat.id;
        leaveBtn.textContent = 'Выйти';
        metaRow.appendChild(leaveBtn);
      }

      body.appendChild(top);
      body.appendChild(metaRow);

      item.appendChild(check);
      item.appendChild(avatar);
      item.appendChild(body);
      chatListEl.appendChild(item);
    });

    renderCounter();
  }

  function describeKind(kind) {
    if (kind === 'channel') return 'канал';
    if (kind === 'private') return 'личный чат';
    return 'группа';
  }

  function renderCounter() {
    const total = state.chats.length;
    const selected = state.selectedIds.size;
    selectedCounterEl.textContent = selected + ' из ' + total;
    if (tabChatsCountEl) tabChatsCountEl.textContent = selected ? String(selected) : '';
  }

  function renderSyncInfo() {
    if (state.lastSyncAt) {
      const count = Array.from(state.selectedIds).filter((id) => state.syncedIds.has(id)).length;
      syncStatusEl.textContent = 'Последняя синхронизация: ' + formatTime(state.lastSyncAt);
      syncSubEl.textContent = 'Синхронизировано чатов: ' + count + '. Можно изменить выбор и запустить синхронизацию снова.';
    } else {
      syncStatusEl.textContent = 'Синхронизация ещё не запускалась';
      syncSubEl.textContent = 'После подключения выберите чаты и нажмите «Синхронизировать».';
    }
  }

  function renderTabs() {
    if (!bridgeTabsEl) return;
    if (state.activeTab !== 'chats' && state.activeTab !== 'account') {
      state.activeTab = state.status === 'connected' ? 'chats' : 'account';
    }
    const active = state.activeTab;
    tabButtons.forEach((btn) => {
      const on = btn.dataset.tab === active;
      btn.classList.toggle('is-active', on);
      btn.setAttribute('aria-selected', String(on));
    });
    if (accountPanelEl) accountPanelEl.hidden = active !== 'account';
    if (chatsPanelEl) chatsPanelEl.hidden = active !== 'chats';
    if (tabChatsCountEl) {
      const selected = state.selectedIds ? state.selectedIds.size : 0;
      tabChatsCountEl.textContent = selected ? String(selected) : '';
    }
  }

  function setActiveTab(tab) {
    state.activeTab = tab === 'chats' ? 'chats' : 'account';
    renderTabs();
  }

  // Готовит данные для виджета «Мосты» на главном экране: статус подключения
  // и число синхронизированных/выбранных чатов. Вызывается после любого renderAll().
  let lastWidgetJson = '';
  function syncWidget() {
    if (state.mode !== 'backend') return;
    const H = window.Hydra;
    if (!H || typeof H.setWidgetData !== 'function') return;
    try {
      const payload = {
        status: state.status || 'disconnected',
        chats: state.chats.length,
        selected: state.selectedIds.size,
        synced: state.syncedIds.size,
        updated_at: Date.now()
      };
      const json = JSON.stringify(payload);
      if (json === lastWidgetJson) return;
      lastWidgetJson = json;
      H.setWidgetData(json);
    } catch (_) {}
  }

  function renderAll() {
    renderTabs();
    renderStatus();
    renderChats();
    renderSyncInfo();
    syncWidget();
  }

  // --- Backend API (hydra server-admin /api/me/bridge/*) ---
  const API_ERRORS = {
    bad_signature: 'Не удалось проверить вход. Откройте приложение из Hydra.',
    bad_user: 'Пользователь не распознан. Откройте приложение из Hydra.',
    rate_limited: 'Слишком много запросов. Подождите немного.',
    bridge_unavailable: 'Сервер моста недоступен. Попробуйте позже.',
    bridge_timeout: 'Сервер моста не ответил вовремя. Попробуйте ещё раз.',
    bridge_request_failed: 'Не удалось выполнить запрос к мосту. Попробуйте ещё раз.',
    phone_required: 'Укажите номер телефона.',
    code_required: 'Введите код из Telegram.',
    password_required: 'Введите пароль 2FA.',
    login_not_started: 'Подключение устарело. Начните заново.',
    invalid_code: 'Неверный код. Проверьте и попробуйте снова.',
    invalid_password: 'Неверный пароль 2FA.'
  };

  async function apiRequest(path, payload, method) {
    method = (method || 'POST').toUpperCase();
    const controller = new AbortController();
    // Telegram login/dialog refresh may take longer than local API calls.
    const timer = setTimeout(() => controller.abort(), 65000);
    try {
      let url = API_BASE + path;
      const opts = {
        method,
        headers: { 'Accept': 'application/json' },
        credentials: 'include',
        signal: controller.signal
      };
      if (method === 'GET') {
        const sep = url.indexOf('?') >= 0 ? '&' : '?';
        url += sep + 'initData=' + encodeURIComponent(hydraInitData());
      } else {
        const body = Object.assign({}, payload || {});
        body.initData = hydraInitData();
        opts.headers['Content-Type'] = 'application/json';
        opts.body = JSON.stringify(body);
      }
      const res = await fetch(url, opts);
      const text = await res.text();
      let data = null;
      try { data = text ? JSON.parse(text) : null; } catch (_) { data = { raw: text }; }
      if (!res.ok) {
        const code = data && (data.error || data.code);
        const msg = (code && API_ERRORS[code]) || (data && (data.message || data.error)) || ('Ошибка сервера (' + res.status + ')');
        const err = new Error(msg);
        err.status = res.status;
        err.code = code;
        err.data = data;
        throw err;
      }
      return data || {};
    } catch (err) {
      if (err && err.name === 'AbortError') {
        const e = new Error(API_ERRORS.bridge_timeout);
        e.code = 'bridge_timeout';
        throw e;
      }
      throw err;
    } finally {
      clearTimeout(timer);
    }
  }

  async function detectMode() {
    await waitSignedInitData();
    try {
      const data = await apiRequest('/accounts', null, 'GET');
      state.mode = 'backend';
      applyBackendStatus(data);
      return 'backend';
    } catch (err) {
      const inHydra = !!window.Hydra;
      if (!inHydra && (!err.status || err.status === 401 || err.status === 403 || err.status === 404)) {
        state.mode = 'demo';
        return 'demo';
      }
      if (err.status && err.status !== 404) {
        // Маршрут/сервер есть, просто запрос не прошёл — не маскируем это демо-режимом.
        state.mode = 'backend';
        state.status = 'disconnected';
        setFeedback(err.message || 'Ошибка сервера моста.', 'danger');
        return 'backend';
      }
      state.mode = 'demo';
      return 'demo';
    }
  }

  function applyBackendStatus(data) {
    if (!data || typeof data !== 'object') return;
    const s = String(data.status || '').toLowerCase();
    if (s === 'connected' || s === 'authorized' || s === 'ready') state.status = 'connected';
    else if (s === 'code_sent' || s === 'awaiting_code' || s === 'code' || s === 'otp') state.status = 'code_sent';
    else if (s === 'password_needed' || s === 'awaiting_password' || s === '2fa') state.status = 'password_needed';
    else if (s === 'connecting' || s === 'pending') state.status = 'connecting';
    else state.status = 'disconnected';

    if (data.account) {
      state.account = {
        phone: data.account.phone || data.account.phone_number || (state.account && state.account.phone) || '',
        name: data.account.name || data.account.external_name || data.account.username || ''
      };
    }
    if (Array.isArray(data.chats)) {
      state.chats = data.chats.map(normalizeChat).filter(Boolean);
      state.selectedIds = new Set(state.chats.filter((c) => c.selected || c.synced).map((c) => c.id));
      state.syncedIds = new Set(state.chats.filter((c) => c.synced).map((c) => c.id));
    }
    if (Array.isArray(data.synced_chat_ids)) {
      state.syncedIds = new Set(data.synced_chat_ids.map(String));
    }
  }

  function normalizeChat(raw) {
    if (!raw || typeof raw !== 'object') return null;
    const id = String(raw.id || raw.chat_id || raw.external_chat_id || '');
    if (!id) return null;
    return {
      id: id,
      title: String(raw.title || raw.name || 'Без названия'),
      kind: raw.kind || raw.type || 'group',
      meta: String(raw.meta || raw.subtitle || ''),
      avatar: String(raw.avatar || '').slice(0, 2).toUpperCase(),
      hasPhoto: Boolean(raw.has_photo),
      selected: Boolean(raw.selected),
      synced: Boolean(raw.synced)
    };
  }

  async function loadChats(opts) {
    opts = opts || {};
    try {
      const q = '/telegram/dialogs?refresh=' + (opts.refresh ? '1' : '0') + '&limit=200';
      const data = await apiRequest(q, null, 'GET');
      if (Array.isArray(data.chats)) {
        state.chats = data.chats.map(normalizeChat).filter(Boolean);
        state.selectedIds = new Set(state.chats.filter((c) => c.selected || c.synced).map((c) => c.id));
        if (opts.selectAllIfNone && !state.selectedIds.size && state.chats.length) {
          state.selectedIds = new Set(state.chats.map((c) => c.id));
        }
        state.syncedIds = new Set(state.chats.filter((c) => c.synced).map((c) => c.id));
        if (Array.isArray(data.synced_chat_ids)) {
          state.syncedIds = new Set(data.synced_chat_ids.map(String));
        }
      }
      return data;
    } catch (_) {
      return null;
    } finally {
      renderAll();
    }
  }

  // --- Actions ---
  function ensureDemoChats() {
    if (!state.chats.length) {
      state.chats = DEMO_CHATS.map((c) => ({ ...c }));
      // Preselect a sensible default set in demo.
      state.selectedIds = new Set(['tg-c-1001', 'tg-ch-2001', 'tg-c-1002']);
    }
  }

  function setBusy(busy) {
    state.busy = busy;
    renderActions();
  }

  async function handleConnect() {
    const phone = phoneInput.value.trim();
    if (!phone) {
      setFeedback('Укажите номер телефона в международном формате.', 'warn');
      phoneInput.focus();
      return;
    }

    setBusy(true);
    setFeedback('', null);

    if (state.mode === 'backend') {
      state.status = 'connecting';
      renderStatus();
      try {
        const data = await apiRequest('/telegram/start', { phone });
        state.account = { phone, name: (data && data.account && (data.account.name || data.account.username)) || '' };
        const s = String((data && data.status) || 'code_sent').toLowerCase();
        if (s === 'password_needed' || s === '2fa') state.status = 'password_needed';
        else if (s === 'connected') state.status = 'connected';
        else state.status = 'code_sent';
        if (state.status === 'connected') {
          state.activeTab = 'chats';
          await loadChats({ refresh: true, selectAllIfNone: true });
        }
        setFeedback('Код отправлен. Проверьте Telegram и введите код подтверждения.', 'info');
      } catch (err) {
        state.status = 'error';
        setFeedback(err.message || 'Не удалось начать подключение.', 'danger');
      } finally {
        setBusy(false);
        renderAll();
      }
      return;
    }

    // Demo mode: simulate sending code.
    state.status = 'connecting';
    renderStatus();
    await sleep(700);
    state.account = { phone, name: '' };
    state.status = 'code_sent';
    ensureDemoChats();
    setBusy(false);
    setFeedback('Демо-режим: код «отправлен». Введите любой 5-значный код (например 12345).', 'info');
    renderAll();
    codeInput.focus();
  }

  async function handleSendCode() {
    // Alias to connect/start for clarity; backend may treat as resend.
    if (state.status === 'code_sent' || state.status === 'password_needed') {
      // Resend in demo/backend.
      const phone = phoneInput.value.trim() || (state.account && state.account.phone) || '';
      if (!phone) {
        setFeedback('Сначала укажите номер телефона.', 'warn');
        phoneInput.focus();
        return;
      }
      setBusy(true);
      setFeedback('', null);
      if (state.mode === 'backend') {
        try {
          await apiRequest('/telegram/start', { phone, resend: true });
          setFeedback('Код отправлен повторно.', 'info');
        } catch (err) {
          setFeedback(err.message || 'Не удалось отправить код повторно.', 'danger');
        } finally {
          setBusy(false);
          renderAll();
        }
      } else {
        await sleep(400);
        setBusy(false);
        setFeedback('Демо-режим: код отправлен повторно. Используйте любой 5-значный код.', 'info');
      }
      return;
    }
    return handleConnect();
  }

  async function handleConfirmCode() {
    const phone = phoneInput.value.trim() || (state.account && state.account.phone) || '';
    const code = codeInput.value.trim();
    const password = passwordInput.value;

    if (state.mode !== 'backend' && !phone) {
      setFeedback('Укажите номер телефона.', 'warn');
      phoneInput.focus();
      return;
    }
    if (!code && state.status !== 'password_needed') {
      setFeedback('Введите код из Telegram.', 'warn');
      codeInput.focus();
      return;
    }
    if (state.status === 'password_needed' && !password) {
      setFeedback('Введите пароль двухфакторной защиты (2FA).', 'warn');
      passwordInput.focus();
      return;
    }

    setBusy(true);
    setFeedback('', null);

    if (state.mode === 'backend') {
      try {
        const data = await apiRequest('/telegram/code', { code, password: password || undefined });
        const s = String((data && data.status) || '').toLowerCase();
        if (s === 'password_needed' || s === '2fa') {
          state.status = 'password_needed';
          state.account = { phone, name: (data && data.account && (data.account.name || data.account.username)) || (state.account && state.account.name) || '' };
          setFeedback('Требуется пароль 2FA. Введите пароль и нажмите «Подтвердить код».', 'warn');
        } else if (s === 'connected' || s === 'authorized') {
          state.status = 'connected';
          state.account = {
            phone,
            name: (data && data.account && (data.account.name || data.account.username)) || 'Telegram'
          };
          codeInput.value = '';
          passwordInput.value = '';
          state.activeTab = 'chats';
          await loadChats({ refresh: true, selectAllIfNone: true });
          setFeedback('Telegram подключён. Теперь выберите чаты для синхронизации.', 'ok');
        } else {
          state.status = 'code_sent';
          setFeedback((data && data.message) || 'Код отправлен. Проверьте Telegram.', 'info');
        }
      } catch (err) {
        // Keep user on code/password step when possible.
        if (state.status !== 'password_needed') state.status = 'code_sent';
        setFeedback(err.message || 'Не удалось подтвердить код.', 'danger');
      } finally {
        setBusy(false);
        renderAll();
      }
      return;
    }

    // Demo mode validation: accept any 5+ digit code.
    await sleep(700);
    const codeOk = /^\d{4,6}$/.test(code);
    if (!codeOk) {
      setBusy(false);
      state.status = 'code_sent';
      setFeedback('Демо-режим: введите код из 4–6 цифр (например 12345).', 'warn');
      renderAll();
      return;
    }

    // Simulate 2FA step: if user typed "2fa" in password field on first try? No, keep simple.
    // If password field is empty we still connect; if provided we "accept" it too.
    state.status = 'connected';
    state.account = { phone, name: 'Telegram (демо)' };
    state.activeTab = 'chats';
    ensureDemoChats();
    // Do not keep code/password in UI after successful connect.
    codeInput.value = '';
    passwordInput.value = '';
    setBusy(false);
    setFeedback('Демо-режим: Telegram «подключён». Выберите чаты и нажмите «Синхронизировать».', 'ok');
    saveDemoState();
    renderAll();
  }

  async function handleDisconnect() {
    const ok = window.confirm('Отключить Telegram-мост? Синхронизация остановится, а сессия на сервере будет удалена.');
    if (!ok) return;

    setBusy(true);
    setFeedback('', null);

    if (state.mode === 'backend') {
      try {
        await apiRequest('/telegram/disconnect', {});
      } catch (err) {
        // Even if backend call fails, we still reset local UI so user is not stuck.
        setFeedback('Сервер недоступен, но локальный статус сброшен. Проверьте состояние моста на сервере.', 'warn');
      }
    }

    // Reset local state.
    state.status = 'disconnected';
    state.activeTab = 'account';
    state.account = null;
    state.selectedIds = new Set();
    state.syncedIds = new Set();
    state.lastSyncAt = null;
    state.chats = state.mode === 'demo' ? DEMO_CHATS.map((c) => ({ ...c })) : [];
    // In demo keep default selection but not connected.
    if (state.mode === 'demo') {
      state.selectedIds = new Set(['tg-c-1001', 'tg-ch-2001', 'tg-c-1002']);
    }
    codeInput.value = '';
    passwordInput.value = '';
    setBusy(false);
    if (!feedbackEl.textContent) {
      setFeedback('Аккаунт отключён. Сессия должна быть удалена на сервере.', 'info');
    }
    clearDemoState();
    renderAll();
  }

  function setManageFeedback(text, kind) {
  if (!manageFeedback) return;
  manageFeedback.textContent = text || '';
  manageFeedback.dataset.kind = kind || '';
}

async function handleJoinChat() {
  const target = (joinTargetInput && joinTargetInput.value ? joinTargetInput.value : '').trim();
  if (!target) { setManageFeedback('Укажите @username, ссылку t.me/... или инвайт.', 'error'); return; }
  if (state.mode === 'demo') { setManageFeedback('Демо-режим: вступление недоступно.', 'info'); return; }
  setBusy(true);
  setManageFeedback('Вступаю в чат Telegram…', 'info');
  try {
    await apiRequest('/telegram/join', { target });
    if (joinTargetInput) joinTargetInput.value = '';
    setManageFeedback('Чат найден и добавлен в пространство.', 'ok');
    await loadChats({ refresh: true });
    renderAll();
  } catch (err) {
    setManageFeedback(err && err.message ? err.message : 'Не удалось вступить в чат.', 'error');
  } finally {
    setBusy(false);
  }
}

async function handleCreateChat() {
  const title = (newChatTitleInput && newChatTitleInput.value ? newChatTitleInput.value : '').trim();
  const kind = newChatKind && newChatKind.value ? newChatKind.value : 'group';
  if (!title) { setManageFeedback('Укажите название чата или канала.', 'error'); return; }
  if (state.mode === 'demo') { setManageFeedback('Демо-режим: создание недоступно.', 'info'); return; }
  setBusy(true);
  setManageFeedback('Создаю чат в Telegram…', 'info');
  try {
    await apiRequest('/telegram/create', { title, kind });
    if (newChatTitleInput) newChatTitleInput.value = '';
    setManageFeedback(kind === 'channel' ? 'Канал создан и добавлен в пространство.' : 'Группа создана и добавлена в пространство.', 'ok');
    await loadChats({ refresh: true });
    renderAll();
  } catch (err) {
    setManageFeedback(err && err.message ? err.message : 'Не удалось создать чат.', 'error');
  } finally {
    setBusy(false);
  }
}

async function handleLeaveChat(chatId) {
  if (!chatId) return;
  const chat = Array.isArray(state.chats) ? state.chats.find((c) => c.id === chatId) : null;
  const title = chat && chat.title ? chat.title : chatId;
  if (state.mode === 'demo') { setManageFeedback('Демо-режим: выход недоступен.', 'info'); return; }
  if (typeof window.confirm === 'function' && !window.confirm('Выйти из чата «' + title + '»?')) return;
  setBusy(true);
  setManageFeedback('Выхожу из чата Telegram…', 'info');
  try {
    await apiRequest('/telegram/leave', { chat_id: chatId });
    setManageFeedback('Вы вышли из чата «' + title + '».', 'ok');
    await loadChats({ refresh: true });
    renderAll();
  } catch (err) {
    setManageFeedback(err && err.message ? err.message : 'Не удалось выйти из чата.', 'error');
  } finally {
    setBusy(false);
  }
}

async function handleSync() {
    if (state.status !== 'connected') {
      setFeedback('Сначала подключите Telegram.', 'warn');
      return;
    }
    const ids = Array.from(state.selectedIds);
    if (!ids.length) {
      setFeedback('Выберите хотя бы один чат для синхронизации.', 'warn');
      return;
    }

    setBusy(true);
    setFeedback('', null);
    syncStatusEl.textContent = 'Синхронизация выполняется…';
    syncSubEl.textContent = 'Обновляем список комнат моста и настраиваем доставку сообщений.';

    if (state.mode === 'backend') {
      try {
        const data = await apiRequest('/telegram/sync', { chat_ids: ids });
        // Backend may return the actual synced list.
        if (data && Array.isArray(data.synced_chat_ids)) {
          state.syncedIds = new Set(data.synced_chat_ids.map(String));
        } else {
          state.syncedIds = new Set(ids);
        }
        state.chats.forEach((c) => { c.synced = state.syncedIds.has(c.id); });
        state.lastSyncAt = nowIso();
        setFeedback('Синхронизация завершена. Выбранные чаты будут появляться в Hydra.', 'ok');
      } catch (err) {
        setFeedback(err.message || 'Не удалось выполнить синхронизацию.', 'danger');
      } finally {
        setBusy(false);
        renderAll();
      }
      return;
    }

    // Demo mode: simulate sync.
    await sleep(900);
    state.syncedIds = new Set(ids);
    state.lastSyncAt = nowIso();
    setBusy(false);
    setFeedback('Демо-режим: синхронизация завершена для ' + ids.length + ' чат(а/ов).', 'ok');
    saveDemoState();
    renderAll();
  }

  function onChatToggle(event) {
    const id = event.target && event.target.dataset ? event.target.dataset.id : null;
    if (!id) return;
    if (event.target.checked) {
      state.selectedIds.add(id);
    } else {
      state.selectedIds.delete(id);
    }
    // Update only the row state/counter (cheap) and persist.
    renderCounter();
    // Update row status label.
    const row = event.target.closest('.chat-item');
    if (row) {
      const st = row.querySelector('.chat-state');
      if (st) {
        const synced = state.syncedIds.has(id);
        const selected = state.selectedIds.has(id);
        st.className = 'chat-state' + (synced && selected ? ' is-on' : '');
        st.textContent = synced && selected ? 'синхр.' : (selected ? 'выбран' : 'выкл.');
      }
    }
    saveDemoState();
  }

  function handleSelectAll() {
    const visible = getFilteredChats();
    visible.forEach((c) => state.selectedIds.add(c.id));
    renderChats();
    saveDemoState();
  }

  function handleClearAll() {
    const visible = getFilteredChats();
    visible.forEach((c) => state.selectedIds.delete(c.id));
    renderChats();
    saveDemoState();
  }

  function handleSearch() {
    state.filter = chatSearchEl.value || '';
    renderChats();
  }

  function handleTogglePassword() {
    const isHidden = passwordInput.type === 'password';
    passwordInput.type = isHidden ? 'text' : 'password';
    togglePasswordBtn.textContent = isHidden ? 'Скрыть' : 'Показать';
    togglePasswordBtn.setAttribute('aria-pressed', String(isHidden));
    togglePasswordBtn.setAttribute('aria-label', isHidden ? 'Скрыть пароль' : 'Показать пароль');
  }

  function sleep(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
  }

  function bindEvents() {
  if (bridgeTabsEl) bridgeTabsEl.addEventListener('click', (e) => {
    const btn = e.target && e.target.closest ? e.target.closest('.bridge-tab') : null;
    if (!btn) return;
    setActiveTab(btn.dataset.tab);
  });
  if (joinChatBtn) joinChatBtn.addEventListener('click', handleJoinChat);
  if (createChatBtn) createChatBtn.addEventListener('click', handleCreateChat);
  if (joinTargetInput) joinTargetInput.addEventListener('keydown', (e) => { if (e.key === 'Enter') { e.preventDefault(); handleJoinChat(); } });
  if (newChatTitleInput) newChatTitleInput.addEventListener('keydown', (e) => { if (e.key === 'Enter') { e.preventDefault(); handleCreateChat(); } });
  if (chatListEl) chatListEl.addEventListener('click', (e) => {
    const btn = e.target && e.target.closest ? e.target.closest('button[data-action="leave"]') : null;
    if (!btn) return;
    e.preventDefault();
    e.stopPropagation();
    handleLeaveChat(btn.dataset.id);
  });

    connectBtn.addEventListener('click', handleConnect);
    sendCodeBtn.addEventListener('click', handleSendCode);
    confirmCodeBtn.addEventListener('click', handleConfirmCode);
    disconnectBtn.addEventListener('click', handleDisconnect);
    syncBtn.addEventListener('click', handleSync);
    selectAllBtn.addEventListener('click', handleSelectAll);
    clearAllBtn.addEventListener('click', handleClearAll);
    chatSearchEl.addEventListener('input', handleSearch);
    if (chatFiltersEl) {
      chatFiltersEl.addEventListener('click', (e) => {
        const chip = e.target && e.target.closest ? e.target.closest('.filter-chip') : null;
        if (!chip) return;
        state.kindFilter = chip.dataset.kind || 'all';
        renderChats();
      });
    }
    togglePasswordBtn.addEventListener('click', handleTogglePassword);

    // Allow Enter to submit phone/code naturally.
    phoneInput.addEventListener('keydown', (e) => {
      if (e.key === 'Enter') {
        e.preventDefault();
        handleConnect();
      }
    });
    codeInput.addEventListener('keydown', (e) => {
      if (e.key === 'Enter') {
        e.preventDefault();
        handleConfirmCode();
      }
    });
    passwordInput.addEventListener('keydown', (e) => {
      if (e.key === 'Enter') {
        e.preventDefault();
        handleConfirmCode();
      }
    });
  }

  async function init() {
    bindEvents();

    // Detect backend availability first; fall back to demo gracefully.
    const mode = await detectMode();

    if (mode === 'demo') {
      // Restore local demo state only in demo mode (never mix with real backend state).
      loadDemoState();
      ensureDemoChats();
      const valid = ['disconnected', 'connecting', 'code_sent', 'password_needed', 'connected', 'error'];
      if (!valid.includes(state.status)) state.status = 'disconnected';
      // Never keep "connecting" stuck across reload.
      if (state.status === 'connecting') state.status = 'disconnected';
      if (state.status === 'connected' && !state.account) {
        state.account = { phone: '+7 900 000-00-00', name: 'Telegram (демо)' };
      }
      setFeedback('Демо-режим: сервер моста не найден, поэтому действия выполняются локально.', 'info');
    } else {
      // Backend mode: show real chats only; keep UI clean when backend has no chats yet.
      if (!state.chats.length) {
        // Leave empty until backend provides chats; status panel explains next steps.
      }
      setFeedback('Подключён режим сервера. Управление мостом выполняется через Hydra.', 'info');
    }

    renderAll();
  }

  // Start when DOM is ready.
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();
