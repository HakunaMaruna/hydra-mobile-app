(() => {
  'use strict';

  // ---------- helpers ----------
  function $(id) { return document.getElementById(id); }
  function sleep(ms) { return new Promise(r => setTimeout(r, ms)); }

  const STORAGE_KEYS = {
    telegram: 'hydra_bridge_demo_tg_v1',
    matrix: 'hydra_bridge_demo_mx_v1',
  };

  const params = new URLSearchParams(window.location.search);
  const API_BASE = (params.get('api') || window.HYDRA_BRIDGE_API || '/api/me/bridge').replace(/\/$/, '');

  function hydraInitData() {
    try {
      const pushed = window.__HYDRA_INIT_DATA || '';
      if (pushed && pushed.indexOf('hash=') >= 0) return pushed;
      const H = window.Hydra;
      if (H && typeof H.initData === 'function') return H.initData() || '';
      return pushed;
    } catch (_) { return ''; }
  }
  function hasSignedInitData() { return hydraInitData().indexOf('hash=') >= 0; }
  async function waitSignedInitData() {
    if (hasSignedInitData() || !window.Hydra) return hydraInitData();
    for (let i = 0; i < 32; i++) {
      await sleep(250);
      if (hasSignedInitData()) break;
    }
    return hydraInitData();
  }

  const DEMO_CHATS = {
    telegram: [
      { id: 'tg-c-1001', title: 'Команда Hydra', kind: 'group', meta: 'группа · 12 участников', avatar: 'КH' },
      { id: 'tg-ch-2001', title: 'Новости проекта', kind: 'channel', meta: 'канал · 1 204 подписчика', avatar: 'НП' },
      { id: 'tg-u-3001', title: 'Алексей', kind: 'private', meta: 'личный чат', avatar: 'А' },
      { id: 'tg-c-1002', title: 'Поддержка', kind: 'group', meta: 'группа · 3 участника', avatar: 'П' },
    ],
    matrix: [
      { id: '!room1:matrix.org', title: 'Hydra Bridge Test', kind: 'group', meta: 'комната · 5 участников', avatar: 'HB' },
      { id: '!dm2:matrix.org', title: 'Alice (DM)', kind: 'private', meta: 'личная комната', avatar: 'A' },
      { id: '!chan4:matrix.org', title: 'Announcements', kind: 'channel', meta: 'канал · 42 участника', avatar: 'AN' },
    ],
  };

  const providerMeta = {
    telegram: { name: 'Telegram', kicker: 'Telegram' },
    matrix: { name: 'Matrix', kicker: 'Matrix' },
  };

  // per-provider state
  const states = {
    telegram: makeState('telegram'),
    matrix: makeState('matrix'),
  };
  let activeProvider = 'telegram';

  function makeState(provider) {
    return {
      provider,
      mode: 'checking', // checking | demo | backend
      status: 'disconnected',
      account: null,
      chats: [],
      selectedIds: new Set(),
      syncedIds: new Set(),
      lastSyncAt: null,
      busy: false,
      filter: '',
      kindFilter: 'all',
      activeTab: 'account',
      loginState: null,
    };
  }

  // DOM refs per provider
  function el(provider, suffix) {
    const prefix = provider === 'telegram' ? 'tg' : 'mx';
    return $(prefix + suffix);
  }

  // ---------- helpers ----------
  function nowIso() { return new Date().toISOString(); }
  function formatTime(iso) {
    try { const d = new Date(iso); return d.toLocaleString('ru-RU', { hour:'2-digit', minute:'2-digit', day:'2-digit', month:'2-digit' }); }
    catch (_) { return 'только что'; }
  }
  function maskPhone(phone) {
    const digits = String(phone || '').replace(/\D/g, '');
    if (digits.length < 4) return phone || '—';
    return '+' + digits.slice(0, 2) + ' ••• •• •• ' + digits.slice(-2);
  }
  function setFeedback(provider, message, tone) {
    const e = provider === 'telegram' ? $('tgFeedback') : $('mxFeedback');
    if (!e) return;
    e.textContent = message || '';
    if (tone) e.dataset.tone = tone; else delete e.dataset.tone;
  }
  function setManageFeedback(provider, message, kind) {
    // only telegram has manage block; matrix no-op
  }
  function saveDemoState(provider) {
    const st = states[provider];
    const payload = {
      status: st.status, account: st.account,
      selectedIds: Array.from(st.selectedIds),
      syncedIds: Array.from(st.syncedIds),
      lastSyncAt: st.lastSyncAt, chats: st.chats,
    };
    try { localStorage.setItem(STORAGE_KEYS[provider], JSON.stringify(payload)); } catch (_) {}
  }
  function loadDemoState(provider) {
    const st = states[provider];
    try {
      const raw = localStorage.getItem(STORAGE_KEYS[provider]);
      if (!raw) return false;
      const data = JSON.parse(raw);
      if (!data || typeof data !== 'object') return false;
      if (data.account) st.account = data.account;
      if (Array.isArray(data.chats) && data.chats.length) st.chats = data.chats;
      if (Array.isArray(data.selectedIds)) st.selectedIds = new Set(data.selectedIds);
      if (Array.isArray(data.syncedIds)) st.syncedIds = new Set(data.syncedIds);
      if (data.lastSyncAt) st.lastSyncAt = data.lastSyncAt;
      if (typeof data.status === 'string') st.status = data.status;
      return true;
    } catch (_) { return false; }
  }
  function clearDemoState(provider) {
    try { localStorage.removeItem(STORAGE_KEYS[provider]); } catch (_) {}
  }

  async function apiRequest(path, payload, method) {
    method = (method || 'POST').toUpperCase();
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 65000);
    try {
      let url = API_BASE + path;
      const opts = { method, headers: { 'Accept': 'application/json' }, credentials: 'include', signal: controller.signal };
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
        const msgs = {
          bridge_timeout: 'Таймаут моста.',
          bridge_unavailable: 'Мост недоступен.',
        };
        const msg = (code && msgs[code]) || (data && (data.message || data.error)) || ('Ошибка сервера (' + res.status + ')');
        const err = new Error(msg);
        err.status = res.status; err.code = code; err.data = data;
        throw err;
      }
      return data || {};
    } catch (err) {
      if (err && err.name === 'AbortError') {
        const e = new Error('Таймаут моста.'); e.code = 'bridge_timeout'; throw e;
      }
      throw err;
    } finally { clearTimeout(timer); }
  }

  function normalizeChat(raw) {
    if (!raw || typeof raw !== 'object') return null;
    const id = String(raw.id || raw.chat_id || raw.external_chat_id || '');
    if (!id) return null;
    return {
      id,
      title: String(raw.title || raw.name || 'Без названия'),
      kind: raw.kind || raw.type || 'group',
      meta: String(raw.meta || raw.subtitle || ''),
      avatar: String(raw.avatar || '').slice(0, 2).toUpperCase(),
      hasPhoto: Boolean(raw.has_photo),
      selected: Boolean(raw.selected),
      synced: Boolean(raw.synced),
    };
  }

  function applyStatus(provider, data) {
    const st = states[provider];
    if (!data || typeof data !== 'object') return;
    const s = String(data.status || '').toLowerCase();
    if (s === 'connected' || s === 'authorized' || s === 'ready' || s === 'active') st.status = 'connected';
    else if (s === 'code_sent' || s === 'awaiting_code' || s === 'otp') st.status = 'code_sent';
    else if (s === 'password_needed' || s === 'awaiting_password' || s === '2fa') st.status = 'password_needed';
    else if (s === 'connecting' || s === 'pending') st.status = 'connecting';
    else st.status = 'disconnected';
    if (data.account) {
      st.account = {
        phone: data.account.phone || data.account.phone_number || (st.account && st.account.phone) || '',
        name: data.account.name || data.account.external_name || data.account.username || '',
        homeserver: data.account.homeserver || (st.account && st.account.homeserver) || '',
        username: data.account.username || (st.account && st.account.username) || '',
      };
    }
    if (Array.isArray(data.chats)) {
      st.chats = data.chats.map(normalizeChat).filter(Boolean);
      st.selectedIds = new Set(st.chats.filter(c => c.selected || c.synced).map(c => c.id));
      st.syncedIds = new Set(st.chats.filter(c => c.synced).map(c => c.id));
    }
    if (Array.isArray(data.synced_chat_ids)) {
      st.syncedIds = new Set(data.synced_chat_ids.map(String));
    }
    st.loginState = data.login_state || null;
  }

  async function detectMode(provider) {
    const st = states[provider];
    await waitSignedInitData();
    try {
      const data = await apiRequest('/accounts?provider=' + provider, null, 'GET');
      st.mode = 'backend';
      applyStatus(provider, data);
      return 'backend';
    } catch (err) {
      const inHydra = !!window.Hydra;
      if (!inHydra && (!err.status || err.status === 401 || err.status === 403 || err.status === 404)) {
        st.mode = 'demo';
        return 'demo';
      }
      if (err.status && err.status !== 404) {
        st.mode = 'backend';
        st.status = 'disconnected';
        setFeedback(provider, err.message || 'Ошибка сервера моста.', 'danger');
        return 'backend';
      }
      st.mode = 'demo';
      return 'demo';
    }
  }

  // ---------- rendering ----------
  function renderStatus(provider) {
    const st = states[provider];
    const prefix = provider === 'telegram' ? 'tg' : 'mx';
    const statusText = $(prefix + 'StatusText');
    const statusDesc = $(prefix + 'StatusDesc');
    const metaMode = $(prefix + 'MetaMode');
    const metaAccount = $(prefix + 'MetaAccount');
    const badge = $('statusBadge'); // global? we update per active provider only
    const badgeText = $('statusBadgeText');
    const labels = {
      disconnected: 'Не подключено',
      connecting: 'Подключение…',
      code_sent: 'Ожидает код',
      password_needed: 'Нужен пароль',
      connected: 'Подключено',
    };
    const desc = {
      disconnected: provider === 'telegram' ? 'Нажмите «Подключить Telegram», чтобы начать.' : 'Укажите homeserver и войдите.',
      connecting: 'Отправляем запрос на сервер моста.',
      code_sent: 'Введите код подтверждения.',
      password_needed: 'Введите пароль.',
      connected: 'Аккаунт подключён. Выберите чаты для синхронизации.',
    };
    if (statusText) statusText.textContent = labels[st.status] || st.status;
    if (statusDesc) statusDesc.textContent = desc[st.status] || '';
    if (metaMode) metaMode.textContent = 'Режим: ' + (st.mode === 'demo' ? 'демо' : 'сервер');
    if (metaAccount) {
      if (st.account) {
        metaAccount.textContent = 'Аккаунт: ' + (st.account.name || st.account.username || st.account.phone || 'подключён');
      } else {
        metaAccount.textContent = 'Аккаунт: не подключён';
      }
    }
    if (activeProvider === provider) {
      if (badge) badge.dataset.tone = st.status === 'connected' ? 'ok' : (st.status === 'disconnected' ? 'neutral' : 'progress');
      if (badgeText) badgeText.textContent = labels[st.status] || st.status;
    }
  }

  function renderChats(provider) {
    const st = states[provider];
    const prefix = provider === 'telegram' ? 'tg' : 'mx';
    const listEl = $(prefix + 'ChatList');
    const counterEl = $(prefix + 'SelectedCounter');
    const syncStatus = $(prefix + 'SyncStatus');
    const syncSub = $(prefix + 'SyncSub');
    const tabCount = $(prefix === 'tg' ? 'tgTabCount' : 'mxTabCount');
    if (!listEl) return;
    const q = st.filter.trim().toLowerCase();
    const filtered = st.chats.filter(c => {
      if (st.kindFilter !== 'all' && c.kind !== st.kindFilter) return false;
      if (q && !c.title.toLowerCase().includes(q)) return false;
      return true;
    });
    listEl.innerHTML = '';
    if (!filtered.length) {
      const empty = document.createElement('div');
      empty.className = 'empty-state';
      empty.textContent = st.chats.length ? 'Ничего не найдено. Измените запрос или фильтр.' : 'Список пуст. Подключите аккаунт, чтобы загрузить чаты.';
      listEl.appendChild(empty);
    } else {
      filtered.forEach(c => {
        const synced = st.syncedIds.has(c.id);
        const row = document.createElement('label');
        row.className = 'chat-item' + (synced ? ' is-synced' : '');
        const cb = document.createElement('input');
        cb.type = 'checkbox';
        cb.className = 'chat-check';
        cb.checked = st.selectedIds.has(c.id);
        cb.dataset.id = c.id;
        cb.addEventListener('change', (e) => onChatToggle(provider, e));
        const avatar = document.createElement('span');
        avatar.className = 'chat-avatar type-' + (c.kind || 'group');
        avatar.setAttribute('aria-hidden', 'true');
        const fallback = document.createElement('span');
        fallback.className = 'chat-avatar-fallback';
        fallback.textContent = c.avatar || c.title.slice(0, 2).toUpperCase();
        avatar.appendChild(fallback);
        const body = document.createElement('div');
        body.className = 'chat-body';
        const top = document.createElement('div');
        top.className = 'chat-top';
        const title = document.createElement('p');
        title.className = 'chat-name';
        title.textContent = c.title;
        const state = document.createElement('span');
        state.className = 'chat-state' + (synced ? ' is-on' : '');
        state.textContent = synced ? 'В Hydra' : '';
        top.appendChild(title);
        top.appendChild(state);
        const metaRow = document.createElement('div');
        metaRow.className = 'chat-meta-row';
        const meta = document.createElement('p');
        meta.className = 'chat-meta';
        meta.textContent = c.meta || '';
        metaRow.appendChild(meta);
        body.appendChild(top);
        body.appendChild(metaRow);
        row.appendChild(cb);
        row.appendChild(avatar);
        row.appendChild(body);
        listEl.appendChild(row);
      });
    }
    if (counterEl) counterEl.textContent = st.selectedIds.size + ' из ' + st.chats.length;
    if (tabCount) tabCount.textContent = st.chats.length ? String(st.chats.length) : '';
    // filter counts
    const filtersEl = $(prefix + 'ChatFilters');
    if (filtersEl) {
      filtersEl.querySelectorAll('.filter-chip').forEach(btn => {
        const kind = btn.dataset.kind;
        const cnt = kind === 'all' ? st.chats.length : st.chats.filter(c => c.kind === kind).length;
        const span = btn.querySelector('.filter-count');
        if (span) span.textContent = cnt;
      });
    }
    if (syncStatus) {
      if (st.lastSyncAt) {
        syncStatus.textContent = 'Синхронизировано: ' + formatTime(st.lastSyncAt);
      } else {
        syncStatus.textContent = 'Синхронизация ещё не запускалась';
      }
    }
    if (syncSub) {
      syncSub.textContent = st.selectedIds.size
        ? ('Выбрано чатов: ' + st.selectedIds.size + '. Нажмите «Синхронизировать».')
        : 'Выберите чаты для синхронизации.';
    }
  }

  function renderActions(provider) {
    const st = states[provider];
    const prefix = provider === 'telegram' ? 'tg' : 'mx';
    const busy = st.busy;
    // buttons
    const connectBtn = $(prefix + (provider === 'telegram' ? 'ConnectBtn' : 'ConnectBtn'));
    // ids use ConnectBtn for both (tgConnectBtn, mxConnectBtn)
    [prefix + 'ConnectBtn', prefix + 'ConfirmCodeBtn', prefix + 'SendCodeBtn', prefix + 'DisconnectBtn', prefix + 'SyncBtn'].forEach(id => {
      const b = $(id); if (b) b.disabled = busy;
    });
  }

  function renderAll(provider) {
    const p = provider || activeProvider;
    renderStatus(p);
    renderChats(p);
    renderActions(p);
    // tabs within provider
    const st = states[p];
    const panels = document.querySelectorAll('[data-provider="' + p + '"] [data-tab-panel]');
    panels.forEach(sec => {
      const tab = sec.getAttribute('data-tab-panel');
      sec.hidden = (tab !== st.activeTab);
    });
    const tabs = document.querySelectorAll('[data-provider="' + p + '"] .bridge-tab');
    tabs.forEach(btn => {
      const isActive = btn.dataset.tab === st.activeTab;
      btn.classList.toggle('is-active', isActive);
      btn.setAttribute('aria-selected', isActive ? 'true' : 'false');
    });
  }

  function onChatToggle(provider, e) {
    const st = states[provider];
    const id = e.target.dataset.id;
    if (e.target.checked) st.selectedIds.add(id); else st.selectedIds.delete(id);
    const counter = $( (provider==='telegram'?'tg':'mx') + 'SelectedCounter');
    if (counter) counter.textContent = st.selectedIds.size + ' из ' + st.chats.length;
    saveDemoState(provider);
  }

  // ---------- provider switching ----------
  function switchProvider(p) {
    activeProvider = p;
    document.querySelectorAll('.provider-tab').forEach(btn => {
      const isActive = btn.dataset.provider === p;
      btn.classList.toggle('is-active', isActive);
      btn.setAttribute('aria-selected', isActive ? 'true' : 'false');
    });
    document.querySelectorAll('.provider-panel').forEach(panel => {
      panel.hidden = panel.dataset.provider !== p;
    });
    renderAll(p);
  }

  // ---------- telegram handlers (reuse original logic) ----------
  async function tgConnect() {
    const st = states.telegram;
    const phone = $('tgPhone').value.trim();
    if (!phone) { setFeedback('telegram', 'Укажите номер телефона в международном формате.', 'warn'); $('tgPhone').focus(); return; }
    st.busy = true; renderActions('telegram');
    setFeedback('telegram', '', null);
    if (st.mode === 'backend') {
      st.status = 'connecting'; renderStatus('telegram');
      try {
        const data = await apiRequest('/telegram/start', { phone });
        st.account = { phone, name: (data.account && (data.account.name || data.account.username)) || '' };
        const s = String(data.status || 'code_sent').toLowerCase();
        if (s === 'password_needed' || s === '2fa') st.status = 'password_needed';
        else if (s === 'connected') st.status = 'connected';
        else st.status = 'code_sent';
        if (st.status === 'connected') { st.activeTab = 'chats'; await tgLoadChats({ refresh: true, selectAllIfNone: true }); }
        setFeedback('telegram', 'Код отправлен. Проверьте Telegram.', 'info');
      } catch (err) { st.status = 'error'; setFeedback('telegram', err.message || 'Не удалось начать подключение.', 'danger'); }
      finally { st.busy = false; renderAll('telegram'); }
      return;
    }
    st.status = 'connecting'; renderStatus('telegram');
    await sleep(700);
    st.account = { phone, name: '' };
    st.status = 'code_sent';
    if (!st.chats.length) st.chats = DEMO_CHATS.telegram.map(c => ({...c}));
    st.busy = false;
    setFeedback('telegram', 'Демо-режим: код «отправлен». Введите любой 4–6-значный код.', 'info');
    renderAll('telegram'); $('tgCode').focus();
  }

  async function tgSendCode() {
    const st = states.telegram;
    if (st.status === 'code_sent' || st.status === 'password_needed') {
      const phone = $('tgPhone').value.trim() || (st.account && st.account.phone) || '';
      if (!phone) { setFeedback('telegram', 'Сначала укажите номер телефона.', 'warn'); return; }
      st.busy = true; renderActions('telegram');
      if (st.mode === 'backend') {
        try { await apiRequest('/telegram/start', { phone, resend: true }); setFeedback('telegram', 'Код отправлен повторно.', 'info'); }
        catch (err) { setFeedback('telegram', err.message || 'Не удалось отправить код.', 'danger'); }
        finally { st.busy = false; renderAll('telegram'); }
      } else {
        await sleep(400); st.busy = false; setFeedback('telegram', 'Демо-режим: код отправлен повторно.', 'info'); renderAll('telegram');
      }
      return;
    }
    return tgConnect();
  }

  async function tgConfirmCode() {
    const st = states.telegram;
    const phone = $('tgPhone').value.trim() || (st.account && st.account.phone) || '';
    const code = $('tgCode').value.trim();
    const password = $('tgPassword').value;
    if (st.mode === 'backend' && !phone) { setFeedback('telegram','Укажите номер телефона.','warn'); return; }
    if (!code && st.status !== 'password_needed') { setFeedback('telegram','Введите код из Telegram.','warn'); $('tgCode').focus(); return; }
    if (st.status === 'password_needed' && !password) { setFeedback('telegram','Введите пароль 2FA.','warn'); $('tgPassword').focus(); return; }
    st.busy = true; renderActions('telegram'); setFeedback('telegram','',null);
    if (st.mode === 'backend') {
      try {
        const data = await apiRequest('/telegram/code', { code, password: password || undefined });
        const s = String(data.status || '').toLowerCase();
        if (s === 'password_needed' || s === '2fa') {
          st.status = 'password_needed';
          st.account = { phone, name: (data.account && (data.account.name || data.account.username)) || (st.account && st.account.name) || '' };
          setFeedback('telegram', 'Требуется пароль 2FA.', 'warn');
        } else if (s === 'connected' || s === 'authorized') {
          st.status = 'connected';
          st.account = { phone, name: (data.account && (data.account.name || data.account.username)) || 'Telegram' };
          $('tgCode').value = ''; $('tgPassword').value = '';
          st.activeTab = 'chats';
          await tgLoadChats({ refresh: true, selectAllIfNone: true });
          setFeedback('telegram', 'Telegram подключён. Выберите чаты для синхронизации.', 'ok');
        } else {
          st.status = 'code_sent';
          setFeedback('telegram', (data.message) || 'Код отправлен.', 'info');
        }
      } catch (err) {
        if (st.status !== 'password_needed') st.status = 'code_sent';
        setFeedback('telegram', err.message || 'Не удалось подтвердить код.', 'danger');
      } finally { st.busy = false; renderAll('telegram'); }
      return;
    }
    await sleep(700);
    if (!/^\d{4,6}$/.test(code)) { st.busy=false; st.status='code_sent'; setFeedback('telegram','Демо: код 4–6 цифр.','warn'); renderAll('telegram'); return; }
    st.status='connected';
    st.account = { phone, name: 'Telegram (демо)' };
    st.activeTab='chats';
    if (!st.chats.length) st.chats = DEMO_CHATS.telegram.map(c=>({...c}));
    st.selectedIds = new Set(['tg-c-1001','tg-ch-2001','tg-c-1002']);
    $('tgCode').value=''; $('tgPassword').value='';
    st.busy=false; setFeedback('telegram','Демо: Telegram «подключён».','ok'); saveDemoState('telegram'); renderAll('telegram');
  }

  async function tgDisconnect() {
    const st = states.telegram;
    if (!window.confirm('Отключить Telegram-мост?')) return;
    st.busy = true; renderActions('telegram'); setFeedback('telegram','',null);
    if (st.mode === 'backend') {
      try { await apiRequest('/telegram/disconnect', {}); }
      catch (err) { setFeedback('telegram', 'Сервер недоступен, но локальный статус сброшен.', 'warn'); }
    }
    st.status='disconnected'; st.activeTab='account'; st.account=null;
    st.selectedIds=new Set(); st.syncedIds=new Set(); st.lastSyncAt=null;
    st.chats = st.mode==='demo' ? DEMO_CHATS.telegram.map(c=>({...c})) : [];
    if (st.mode==='demo') st.selectedIds = new Set(['tg-c-1001','tg-ch-2001','tg-c-1002']);
    $('tgCode').value=''; $('tgPassword').value='';
    st.busy=false; clearDemoState('telegram'); setFeedback('telegram','Аккаунт отключён.','info'); renderAll('telegram');
  }

  async function tgLoadChats(opts) {
    opts = opts || {};
    const st = states.telegram;
    if (st.mode === 'backend') {
      try {
        const q = '/telegram/dialogs?refresh=' + (opts.refresh?'1':'0') + '&limit=200';
        const data = await apiRequest(q, null, 'GET');
        if (Array.isArray(data.chats)) {
          st.chats = data.chats.map(normalizeChat).filter(Boolean);
          st.selectedIds = new Set(st.chats.filter(c=>c.selected||c.synced).map(c=>c.id));
          if (opts.selectAllIfNone && !st.selectedIds.size && st.chats.length) st.selectedIds = new Set(st.chats.map(c=>c.id));
          st.syncedIds = new Set(st.chats.filter(c=>c.synced).map(c=>c.id));
          if (Array.isArray(data.synced_chat_ids)) st.syncedIds = new Set(data.synced_chat_ids.map(String));
        }
      } catch (_) {}
      finally { renderAll('telegram'); }
      return;
    }
    if (!st.chats.length) st.chats = DEMO_CHATS.telegram.map(c=>({...c}));
    if (opts.selectAllIfNone && !st.selectedIds.size && st.chats.length) st.selectedIds = new Set(st.chats.map(c=>c.id));
    renderAll('telegram');
  }

  async function tgSync() {
    const st = states.telegram;
    if (st.status !== 'connected') { setFeedback('telegram','Сначала подключите Telegram.','warn'); return; }
    const ids = Array.from(st.selectedIds);
    if (!ids.length) { setFeedback('telegram','Выберите хотя бы один чат.','warn'); return; }
    st.busy = true; renderActions('telegram');
    const syncStatus = $('tgSyncStatus'), syncSub = $('tgSyncSub');
    if (syncStatus) syncStatus.textContent = 'Синхронизация выполняется…';
    if (st.mode === 'backend') {
      try {
        const data = await apiRequest('/telegram/sync', { chat_ids: ids });
        if (data && Array.isArray(data.synced_chat_ids)) st.syncedIds = new Set(data.synced_chat_ids.map(String));
        else st.syncedIds = new Set(ids);
        st.chats.forEach(c => { c.synced = st.syncedIds.has(c.id); });
        st.lastSyncAt = nowIso();
        setFeedback('telegram','Синхронизация завершена.','ok');
      } catch (err) { setFeedback('telegram', err.message || 'Не удалось синхронизировать.', 'danger'); }
      finally { st.busy = false; renderAll('telegram'); }
      return;
    }
    await sleep(900);
    st.syncedIds = new Set(ids);
    st.chats.forEach(c => { c.synced = st.syncedIds.has(c.id); });
    st.lastSyncAt = nowIso();
    st.busy = false; setFeedback('telegram','Демо: синхронизация завершена.','ok'); saveDemoState('telegram'); renderAll('telegram');
  }

  // ---------- matrix handlers ----------
  async function mxConnect() {
    const st = states.matrix;
    const homeserver = $('mxHomeserver').value.trim();
    const username = $('mxUsername').value.trim();
    const password = $('mxPassword').value;
    if (!homeserver || !username) { setFeedback('matrix','Укажите homeserver и имя пользователя.','warn'); return; }
    st.busy = true; renderActions('matrix'); setFeedback('matrix','',null);
    if (st.mode === 'backend') {
      st.status = 'connecting'; renderStatus('matrix');
      try {
        const data = await apiRequest('/matrix/start', { homeserver, username, password: password || undefined });
        const s = String(data.status || '').toLowerCase();
        if (s === 'password_needed' || s === 'awaiting_password') st.status = 'password_needed';
        else if (s === 'connected' || s === 'authorized') st.status = 'connected';
        else st.status = 'code_sent';
        if (data.account) {
          st.account = { homeserver, username, name: (data.account.name || data.account.username || username) };
        } else {
          st.account = { homeserver, username, name: username };
        }
        if (st.status === 'connected') {
          st.activeTab = 'chats';
          await mxLoadChats({ refresh: true, selectAllIfNone: true });
        } else {
          setFeedback('matrix', data.message || 'Введите пароль Matrix.', 'info');
        }
      } catch (err) { st.status='error'; setFeedback('matrix', err.message || 'Не удалось подключить Matrix.', 'danger'); }
      finally { st.busy=false; renderAll('matrix'); }
      return;
    }
    // demo
    st.status = 'connecting'; renderStatus('matrix');
    await sleep(700);
    st.account = { homeserver, username, name: username || 'Matrix (демо)' };
    st.status = 'connected';
    st.activeTab = 'chats';
    if (!st.chats.length) st.chats = DEMO_CHATS.matrix.map(c => ({...c}));
    st.selectedIds = new Set(['!room1:matrix.org','!chan4:matrix.org']);
    $('mxPassword').value = '';
    st.busy = false; setFeedback('matrix','Демо: Matrix «подключён». Выберите комнаты.','ok'); saveDemoState('matrix'); renderAll('matrix');
  }

  async function mxPassword() {
    const st = states.matrix;
    const password = $('mxPassword').value;
    if (!password) { setFeedback('matrix','Введите пароль.','warn'); return; }
    // homeserver/username may be in account or form
    const homeserver = $('mxHomeserver').value.trim() || (st.account && st.account.homeserver) || '';
    const username = $('mxUsername').value.trim() || (st.account && st.account.username) || '';
    st.busy = true; renderActions('matrix'); setFeedback('matrix','',null);
    if (st.mode === 'backend') {
      st.status = 'connecting'; renderStatus('matrix');
      try {
        const data = await apiRequest('/matrix/password', { password, homeserver, username });
        const s = String(data.status || '').toLowerCase();
        if (s === 'connected' || s === 'authorized') {
          st.status = 'connected';
          st.account = { homeserver, username, name: (data.account && (data.account.name || data.account.username)) || username };
          $('mxPassword').value = '';
          st.activeTab = 'chats';
          await mxLoadChats({ refresh: true, selectAllIfNone: true });
          setFeedback('matrix','Matrix подключён. Выберите комнаты для синхронизации.','ok');
        } else {
          st.status = 'password_needed';
          setFeedback('matrix', data.message || 'Требуется пароль.', 'warn');
        }
      } catch (err) {
        st.status = 'password_needed';
        setFeedback('matrix', err.message || 'Не удалось подтвердить пароль.', 'danger');
      } finally { st.busy = false; renderAll('matrix'); }
      return;
    }
    // demo fallback
    await sleep(500);
    st.status = 'connected';
    st.account = { homeserver, username, name: username || 'Matrix (демо)' };
    st.activeTab = 'chats';
    if (!st.chats.length) st.chats = DEMO_CHATS.matrix.map(c => ({...c}));
    st.selectedIds = new Set(['!room1:matrix.org','!chan4:matrix.org']);
    $('mxPassword').value = '';
    st.busy = false; setFeedback('matrix','Демо: Matrix «подключён».','ok'); saveDemoState('matrix'); renderAll('matrix');
  }

  async function mxDisconnect() {
    const st = states.matrix;
    if (!window.confirm('Отключить Matrix-мост?')) return;
    st.busy = true; renderActions('matrix');
    if (st.mode === 'backend') {
      try { await apiRequest('/matrix/disconnect', {}); }
      catch (err) { setFeedback('matrix','Сервер недоступен, но локальный статус сброшен.','warn'); }
    }
    st.status='disconnected'; st.activeTab='account'; st.account=null;
    st.selectedIds=new Set(); st.syncedIds=new Set(); st.lastSyncAt=null;
    st.chats = st.mode==='demo' ? DEMO_CHATS.matrix.map(c=>({...c})) : [];
    $('mxPassword').value='';
    st.busy=false; clearDemoState('matrix'); setFeedback('matrix','Аккаунт отключён.','info'); renderAll('matrix');
  }

  async function mxLoadChats(opts) {
    opts = opts || {};
    const st = states.matrix;
    if (st.mode === 'backend') {
      try {
        const q = '/matrix/dialogs?refresh=' + (opts.refresh?'1':'0') + '&limit=200';
        const data = await apiRequest(q, null, 'GET');
        if (Array.isArray(data.chats)) {
          st.chats = data.chats.map(normalizeChat).filter(Boolean);
          st.selectedIds = new Set(st.chats.filter(c=>c.selected||c.synced).map(c=>c.id));
          if (opts.selectAllIfNone && !st.selectedIds.size && st.chats.length) st.selectedIds = new Set(st.chats.map(c=>c.id));
          st.syncedIds = new Set(st.chats.filter(c=>c.synced).map(c=>c.id));
          if (Array.isArray(data.synced_chat_ids)) st.syncedIds = new Set(data.synced_chat_ids.map(String));
        }
      } catch (_) {}
      finally { renderAll('matrix'); }
      return;
    }
    if (!st.chats.length) st.chats = DEMO_CHATS.matrix.map(c=>({...c}));
    if (opts.selectAllIfNone && !st.selectedIds.size && st.chats.length) st.selectedIds = new Set(st.chats.map(c=>c.id));
    renderAll('matrix');
  }

  async function mxSync() {
    const st = states.matrix;
    if (st.status !== 'connected') { setFeedback('matrix','Сначала подключите Matrix.','warn'); return; }
    const ids = Array.from(st.selectedIds);
    if (!ids.length) { setFeedback('matrix','Выберите хотя бы одну комнату.','warn'); return; }
    st.busy = true; renderActions('matrix');
    const syncStatus = $('mxSyncStatus'), syncSub = $('mxSyncSub');
    if (syncStatus) syncStatus.textContent = 'Синхронизация выполняется…';
    if (st.mode === 'backend') {
      try {
        const data = await apiRequest('/matrix/sync', { chat_ids: ids });
        if (data && Array.isArray(data.synced_chat_ids)) st.syncedIds = new Set(data.synced_chat_ids.map(String));
        else st.syncedIds = new Set(ids);
        st.chats.forEach(c => { c.synced = st.syncedIds.has(c.id); });
        st.lastSyncAt = nowIso();
        setFeedback('matrix','Синхронизация завершена.','ok');
      } catch (err) { setFeedback('matrix', err.message || 'Не удалось синхронизировать.', 'danger'); }
      finally { st.busy = false; renderAll('matrix'); }
      return;
    }
    await sleep(900);
    st.syncedIds = new Set(ids);
    st.chats.forEach(c => { c.synced = st.syncedIds.has(c.id); });
    st.lastSyncAt = nowIso();
    st.busy = false; setFeedback('matrix','Демо: синхронизация завершена.','ok'); saveDemoState('matrix'); renderAll('matrix');
  }

  // ---------- wiring ----------
  function wireProvider(provider) {
    const prefix = provider === 'telegram' ? 'tg' : 'mx';
    // tabs inside provider
    document.querySelectorAll('[data-provider="' + provider + '"] .bridge-tab').forEach(btn => {
      btn.addEventListener('click', () => {
        states[provider].activeTab = btn.dataset.tab;
        renderAll(provider);
      });
    });
    // filters
    const filtersEl = $(prefix + 'ChatFilters');
    if (filtersEl) {
      filtersEl.querySelectorAll('.filter-chip').forEach(btn => {
        btn.addEventListener('click', () => {
          states[provider].kindFilter = btn.dataset.kind;
          filtersEl.querySelectorAll('.filter-chip').forEach(b => b.classList.toggle('is-active', b === btn));
          renderChats(provider);
        });
      });
    }
    const searchEl = $(prefix + 'ChatSearch');
    if (searchEl) searchEl.addEventListener('input', (e) => { states[provider].filter = e.target.value || ''; renderChats(provider); });
    const selectAll = $(prefix + 'SelectAllBtn');
    if (selectAll) selectAll.addEventListener('click', () => { const st=states[provider]; st.chats.forEach(c=>st.selectedIds.add(c.id)); renderChats(provider); saveDemoState(provider); });
    const clearAll = $(prefix + 'ClearAllBtn');
    if (clearAll) clearAll.addEventListener('click', () => { states[provider].selectedIds.clear(); renderChats(provider); saveDemoState(provider); });
  }

  // telegram events
  $('tgConnectBtn').addEventListener('click', tgConnect);
  $('tgSendCodeBtn').addEventListener('click', tgSendCode);
  $('tgConfirmCodeBtn').addEventListener('click', tgConfirmCode);
  $('tgDisconnectBtn').addEventListener('click', tgDisconnect);
  $('tgSyncBtn').addEventListener('click', tgSync);
  const tgToggle = $('tgTogglePasswordBtn');
  if (tgToggle) tgToggle.addEventListener('click', () => {
    const inp = $('tgPassword'); const show = inp.type === 'password'; inp.type = show ? 'text' : 'password';
    tgToggle.textContent = show ? 'Скрыть' : 'Показать'; tgToggle.setAttribute('aria-pressed', show ? 'true' : 'false');
  });

  // matrix events
  $('mxConnectBtn').addEventListener('click', mxConnect);
  const mxPwBtn = $('mxTogglePasswordBtn');
  if (mxPwBtn) mxPwBtn.addEventListener('click', () => {
    const inp = $('mxPassword'); const show = inp.type === 'password'; inp.type = show ? 'text' : 'password';
    mxPwBtn.textContent = show ? 'Скрыть' : 'Показать'; mxPwBtn.setAttribute('aria-pressed', show ? 'true' : 'false');
  });
  $('mxDisconnectBtn').addEventListener('click', mxDisconnect);
  $('mxSyncBtn').addEventListener('click', mxSync);

  document.querySelectorAll('.provider-tab').forEach(btn => {
    btn.addEventListener('click', () => switchProvider(btn.dataset.provider));
  });

  wireProvider('telegram');
  wireProvider('matrix');

  // init
  (async () => {
    await detectMode('telegram');
    states.telegram.chats = states.telegram.mode === 'demo' ? DEMO_CHATS.telegram.map(c=>({...c})) : states.telegram.chats;
    if (states.telegram.mode === 'demo') {
      states.telegram.selectedIds = new Set(['tg-c-1001','tg-ch-2001','tg-c-1002']);
      loadDemoState('telegram');
    }
    if (states.telegram.status === 'connected') states.telegram.activeTab = 'chats'; else states.telegram.activeTab = 'account';
    renderAll('telegram');

    await detectMode('matrix');
    if (states.matrix.mode === 'demo') {
      if (!states.matrix.chats.length) states.matrix.chats = DEMO_CHATS.matrix.map(c=>({...c}));
      states.matrix.selectedIds = new Set(['!room1:matrix.org','!chan4:matrix.org']);
      loadDemoState('matrix');
    }
    if (states.matrix.status === 'connected') states.matrix.activeTab = 'chats'; else states.matrix.activeTab = 'account';
    renderAll('matrix');
  })();
})();
