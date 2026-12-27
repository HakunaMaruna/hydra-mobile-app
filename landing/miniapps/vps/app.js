(() => {
  'use strict';

  const Hydra = window.Hydra || null;
  const $ = (id) => document.getElementById(id);
  const $$ = (sel, root = document) => Array.from(root.querySelectorAll(sel));

  const state = {
    me: null,
    account: null,
    servers: [],
    locations: [],
    plans: [],
    images: [],
    filter: 'all',
    loading: false,
    selectedServerId: null,
    pollTimer: null,
    billing: null,
  };

  // ---------- utils ----------
  const fmtRub = (n) => {
    if (n === null || n === undefined || n === '' || Number.isNaN(Number(n))) return '—';
    const num = Number(n);
    try {
      return new Intl.NumberFormat('ru-RU', { maximumFractionDigits: 2 }).format(num) + ' ₽';
    } catch { return num + ' ₽'; }
  };
  const fmtRubShort = (n) => {
    if (n === null || n === undefined || Number.isNaN(Number(n))) return '—';
    const num = Number(n);
    try { return new Intl.NumberFormat('ru-RU', { maximumFractionDigits: 0 }).format(num) + ' ₽'; }
    catch { return Math.round(num) + ' ₽'; }
  };
  const fmtDate = (iso) => {
    if (!iso) return '—';
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return String(iso);
    return d.toLocaleDateString('ru-RU', { day: '2-digit', month: '2-digit', year: 'numeric' });
  };
  const fmtDateTime = (iso) => {
    if (!iso) return '—';
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return String(iso);
    return d.toLocaleString('ru-RU', { day: '2-digit', month: '2-digit', year: 'numeric', hour: '2-digit', minute: '2-digit' });
  };
  const daysLeft = (iso) => {
    if (!iso) return null;
    const d = new Date(iso).getTime();
    if (Number.isNaN(d)) return null;
    return Math.ceil((d - Date.now()) / 86400000);
  };
  const esc = (s) => String(s ?? '')
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;').replace(/'/g, '&#39;');

  function toast(msg) {
    const el = $('toast');
    el.textContent = msg;
    el.classList.add('show');
    clearTimeout(toast._t);
    toast._t = setTimeout(() => el.classList.remove('show'), 2200);
  }

  function haptic(kind = 'selection') {
    try {
      if (!Hydra) return;
      if (kind === 'success' && Hydra.hapticNotification) Hydra.hapticNotification('success');
      else if (kind === 'error' && Hydra.hapticNotification) Hydra.hapticNotification('error');
      else if (Hydra.hapticSelection) Hydra.hapticSelection();
    } catch (_) {}
  }

  function getBridgeUserId() {
    try {
      if (Hydra && typeof Hydra.getUserId === 'function') {
        const id = Hydra.getUserId();
        if (id) return String(id);
      }
      if (Hydra && typeof Hydra.initDataUnsafe === 'function') {
        const raw = Hydra.initDataUnsafe();
        if (raw) {
          const obj = JSON.parse(raw);
          const id = obj?.user?.id;
          if (id) return String(id);
        }
      }
    } catch (_) {}
    // Do NOT reuse stale random local IDs (they caused account split).
    try {
      const cached = localStorage.getItem('hydra_user_id');
      if (cached && cached.includes('@')) return cached;
    } catch (_) {}
    return '';
  }

  function cacheUserId(id) {
    try { if (id) localStorage.setItem('hydra_user_id', String(id)); } catch (_) {}
  }

  function apiHeaders() {
    const h = { 'Content-Type': 'application/json' };
    try {
      if (Hydra && typeof Hydra.initData === 'function') {
        const init = Hydra.initData();
        if (init) h['X-Hydra-Init-Data'] = init;
      }
    } catch (_) {}
    const uid = getBridgeUserId();
    if (uid) h['X-Hydra-User-Id'] = uid;
    return h;
  }

  const API_BASE = window.VPS_API_BASE || ((location.hostname === 'vps.cluster.h2onetwork.pro' || location.hostname === 'localhost' || location.hostname === 'app.hydrachat.online') ? '' : 'https://vps.cluster.h2onetwork.pro');
  async function api(path, opts = {}) {
    const url = path.startsWith('http') ? path : (API_BASE + path);
    const res = await fetch(url, {
      ...opts,
      headers: { ...apiHeaders(), ...(opts.headers || {}) },
    });
    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch { data = { raw: text }; }
    if (!res.ok) {
      const msg = (data && (data.error || data.message)) || `Ошибка ${res.status}`;
      const err = new Error(msg);
      err.status = res.status;
      err.data = data;
      throw err;
    }
    return data;
  }

  // ---------- navigation ----------
  function showScreen(name) {
    $$('.screen').forEach(s => s.classList.toggle('active', s.id === `screen-${name}`));
    $$('.tab').forEach(t => t.classList.toggle('active', t.dataset.tab === name));
    window.scrollTo({ top: 0, behavior: 'instant' });
    if (name === 'buy') ensureBuyData();
    if (name === 'admin') loadAdmin();
  }

  // ---------- rendering ----------
  function statusLabel(status) {
    const map = {
      active: 'Активен',
      provisioning: 'Создаётся',
      suspended: 'Остановлен',
      banned: 'Заблокирован',
    };
    return map[status] || status || '—';
  }

  function statusClass(status) {
    if (['active', 'provisioning', 'suspended', 'banned'].includes(status)) return status;
    return 'suspended';
  }

  function serverIcon(status) {
    const cls = statusClass(status);
    const pulse = status === 'provisioning' ? ' pulse' : '';
    return `<div class="server-icon ${cls}" aria-hidden="true">
      <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.7">
        <rect x="3" y="4" width="18" height="6" rx="2"/><rect x="3" y="14" width="18" height="6" rx="2"/>
        <path class="${pulse}" d="M7 7h.01M7 17h.01" stroke-width="2.4" stroke-linecap="round"/>
      </svg>
    </div>`;
  }

  function serverCard(s) {
    const name = esc(s.name || `VPS #${s.id}`);
    const ip = s.ip ? `<span class="mono">${esc(s.ip)}</span>` : `<span class="muted">IP выдаётся</span>`;
    const loc = esc(s.location_name || s.location || '—');
    const plan = esc(s.plan_name || s.plan_code || '—');
    const price = s.price != null ? fmtRub(s.price) : '—';
    const exp = s.expires_at ? `до ${fmtDate(s.expires_at)}` : 'срок не задан';
    const left = daysLeft(s.expires_at);
    const expWarn = (left !== null && left <= 3 && s.status !== 'banned') ? ` · <span style="color:var(--warn)">${left <= 0 ? 'истёк' : left + ' дн.'}</span>` : '';
    return `
      <button class="server-card" data-server-id="${esc(s.id)}">
        ${serverIcon(s.status)}
        <div class="server-body">
          <div class="server-top">
            <div class="server-name">${name}</div>
            <div class="server-price">${esc(price)}</div>
          </div>
          <div class="server-meta">
            ${ip}<span class="dot"></span><span>${plan}</span><span class="dot"></span><span>${loc}</span>
          </div>
          <div class="server-meta" style="margin-top:4px">
            <span>${exp}${expWarn}</span>
          </div>
          <span class="status-badge ${statusClass(s.status)}"><span class="dot-live${s.status === 'provisioning' ? ' pulse' : ''}"></span>${esc(statusLabel(s.status))}</span>
        </div>
      </button>`;
  }

  function renderAccount() {
    const a = state.account;
    const me = state.me;
    const bal = a ? Number(a.balance || 0) : 0;
    $('balanceValue').textContent = a ? new Intl.NumberFormat('ru-RU', { maximumFractionDigits: 2 }).format(bal) : '—';
    $('balanceCurrency').textContent = '₽';

    const isAdmin = !!(a?.mode === 'admin' || a?.role === 'ADMIN' || me?.isAdmin);
    const adminTab = $('tabAdmin');
    if (adminTab) adminTab.style.display = isAdmin ? '' : 'none';
    const nav = document.querySelector('.tabbar');
    if (nav) nav.classList.toggle('admin-mode', isAdmin);

    if (me && me.id) {
      $('discountPill').textContent = a && a.mode === 'admin' ? 'Админ' : 'Аккаунт Hydra';
      const shortId = String(me.id).length > 18 ? String(me.id).slice(0, 8) + '…' + String(me.id).slice(-4) : String(me.id);
      $('accountEmail').textContent = (a && a.mode === 'admin' ? 'ID ' : 'ID ') + shortId;
    } else {
      $('discountPill').textContent = 'Hydra';
      $('accountEmail').textContent = 'откройте внутри Hydra';
    }

    // buy notice
    const notice = $('buyBalanceNotice');
    const noticeText = $('buyBalanceNoticeText');
    if (a) {
      const plan = typeof selectedPlan === 'function' ? selectedPlan() : null;
      const price = plan ? Number(plan.price || 0) : null;
      if (price && bal < price) {
        notice.className = 'notice warn';
        noticeText.textContent = `На балансе ${fmtRub(bal)}. Для выбранного тарифа нужно ${fmtRub(price)}. Пополните баланс перед покупкой.`;
      } else {
        notice.className = 'notice';
        noticeText.textContent = `Ваш баланс: ${fmtRub(bal)}. Покупка спишет сумму с баланса кабинета.`;
      }
    } else {
      notice.className = 'notice';
      noticeText.textContent = 'Баланс проверяется перед созданием сервера.';
    }
  }

  function renderStats() {
    const servers = state.servers || [];
    const active = servers.filter(s => s.status === 'active').length;
    const prov = servers.filter(s => s.status === 'provisioning').length;
    $('statTotal').textContent = String(servers.length);
    $('statActive').textContent = String(active);
    $('statProv').textContent = String(prov);
  }

  function renderOverviewServers() {
    const root = $('overviewServers');
    const list = [...(state.servers || [])].sort(sortServers).slice(0, 4);
    if (!list.length) {
      root.innerHTML = `
        <div class="empty-state">
          <strong>Серверов пока нет</strong>
          <p>Создайте первый VPS — он появится здесь, а виджет покажет баланс и количество.</p>
        </div>`;
      return;
    }
    root.innerHTML = list.map(serverCard).join('');
    bindServerCards(root);
  }

  function sortServers(a, b) {
    const rank = (s) => ({ provisioning: 0, active: 1, suspended: 2, banned: 3 }[s.status] ?? 9);
    const ra = rank(a), rb = rank(b);
    if (ra !== rb) return ra - rb;
    const da = new Date(a.expires_at || 0).getTime() || 0;
    const db = new Date(b.expires_at || 0).getTime() || 0;
    return da - db;
  }

  function renderServersList() {
    const root = $('serversList');
    const f = state.filter;
    let list = [...(state.servers || [])].sort(sortServers);
    if (f !== 'all') list = list.filter(s => s.status === f);
    if (!list.length) {
      root.innerHTML = `
        <div class="empty-state">
          <strong>${f === 'all' ? 'Серверов пока нет' : 'Ничего не найдено'}</strong>
          <p>${f === 'all' ? 'Нажмите «Купить», чтобы создать VPS.' : 'В этом фильтре серверов нет.'}</p>
        </div>`;
      return;
    }
    root.innerHTML = list.map(serverCard).join('');
    bindServerCards(root);
  }

  function bindServerCards(root) {
    $$('.server-card[data-server-id]', root).forEach(btn => {
      btn.addEventListener('click', () => openServer(btn.dataset.serverId));
    });
  }

  function renderAll() {
    renderAccount();
    renderStats();
    renderOverviewServers();
    renderServersList();
  }

  // ---------- widget sync ----------
  function syncWidget() {
    if (!Hydra || typeof Hydra.setWidgetData !== 'function') return;
    try {
      const servers = state.servers || [];
      const count = servers.length;
      const active = servers.filter(s => s.status === 'active').length;
      const prov = servers.filter(s => s.status === 'provisioning').length;
      const balance = state.account ? Number(state.account.balance || 0) : null;
      const balanceText = balance === null ? '—' : fmtRubShort(balance);
      // Совместимость с текущим WebMiniApp.applyWidgetData(): from/to/rate.
      const payload = {
        from: 'VPS',
        to: String(count),
        rate: `Баланс ${balanceText}`,
        vps_count: count,
        active,
        provisioning,
        balance: balance,
        currency: 'RUB',
        updated_at: new Date().toISOString(),
      };
      Hydra.setWidgetData(JSON.stringify(payload));
    } catch (_) {}
  }

  // ---------- data loading ----------
  async function loadAll({ silent = false } = {}) {
    if (state.loading) return;
    state.loading = true;
    $('btnRefresh').classList.add('spin');
    try {
      const [meRes, accountRes, serversRes] = await Promise.allSettled([
        api('/api/me'),
        api('/api/account'),
        api('/api/servers'),
      ]);
      if (meRes.status === 'fulfilled') {
        state.me = meRes.value?.user || meRes.value;
        if (state.me?.id) cacheUserId(state.me.id);
      }
      if (accountRes.status === 'fulfilled') state.account = accountRes.value;
      if (serversRes.status === 'fulfilled') {
        state.servers = Array.isArray(serversRes.value?.servers) ? serversRes.value.servers : [];
      }
      const authErr = [meRes, accountRes, serversRes].map(r => r.status === 'rejected' ? r.reason : null).find(e => e && e.status === 401);
      if (authErr) throw authErr;
      if (accountRes.status === 'rejected' && serversRes.status === 'rejected') {
        throw accountRes.reason;
      }
      renderAll();
      syncWidget();
      scheduleProvisioningPoll();
      if (!silent && (accountRes.status === 'rejected' || serversRes.status === 'rejected')) {
        toast('Часть данных не загрузилась');
      }
    } catch (e) {
      console.error(e);
      if (e && e.status === 401) {
        $('accountEmail').textContent = 'откройте внутри Hydra';
        showAuthNotice();
      } else if (!silent) {
        toast(e.message || 'Не удалось загрузить данные');
      }
      if (!state.account) {
        $('accountEmail').textContent = e && e.status === 401 ? 'откройте внутри Hydra' : 'ошибка загрузки';
      }
      renderAccount();
      renderOverviewServers();
      renderServersList();
    } finally {
      state.loading = false;
      $('btnRefresh').classList.remove('spin');
    }
  }

  function showAuthNotice() {
    const root = $('overviewServers');
    root.innerHTML = `
      <div class="empty-state">
        <strong>Регистрация в VPS кабинете</strong>
        <p>Кабинет привязывается к вашему аккаунту Hydra. Нажмите «Зарегистрироваться» — это нужно один раз.</p>
        <div style="margin-top:14px; display:flex; gap:10px; justify-content:center; flex-wrap:wrap;">
          <button class="btn-primary btn-sm" id="btnBindHydra">Зарегистрироваться</button>
          <button class="btn-ghost btn-sm" id="btnRetryAuth">Проверить снова</button>
        </div>
        <p id="authHint" style="margin-top:12px; font-size:12px; color:var(--muted);"></p>
      </div>`;
    const bind = document.getElementById('btnBindHydra');
    if (bind) bind.onclick = bindHydraAccount;
    const retry = document.getElementById('btnRetryAuth');
    if (retry) retry.onclick = () => { haptic(); loadAll(); };
  }

  async function bindHydraAccount() {
    haptic();
    const hint = document.getElementById('authHint');
    const btn = document.getElementById('btnBindHydra');
    if (btn) { btn.disabled = true; btn.textContent = 'Проверяем…'; }
    try {
      const uid = getBridgeUserId();
      if (uid) cacheUserId(uid);
      try {
        if (Hydra && typeof Hydra.initDataUnsafe === 'function') {
          const raw = Hydra.initDataUnsafe();
          const obj = JSON.parse(raw || '{}');
          const id = obj?.user?.id;
          if (id) cacheUserId(String(id));
        }
      } catch (_) {}

      const idToUse = getBridgeUserId();
      // Если Hydra ID недоступен (старая сборка APK) — сервер может разрешить device-регистрацию.
      const res = await api('/api/register', { method: 'POST', body: JSON.stringify({ device: !idToUse }) });
      if (res && (res.user || res.ok)) {
        state.me = res.user || res;
        if (state.me?.id) cacheUserId(state.me.id);
        toast(res.authType === 'device' ? 'Кабинет создан (устройство)' : 'Аккаунт зарегистрирован');
        haptic('success');
        await loadAll();
        return;
      }
      if (hint) hint.textContent = 'Не удалось зарегистрироваться. Попробуйте ещё раз.';
    } catch (e) {
      if (e && e.status === 400 && (e.data?.error === 'hydra_id_required' || e.message === 'hydra_id_required')) {
        if (hint) hint.textContent = 'Hydra ID не передан этой сборкой. Обновите Hydra до новой версии — тогда регистрация привяжется к аккаунту Hydra. Если нужно войти сейчас, нажмите «Зарегистрироваться» ещё раз.';
      } else if (hint) {
        hint.textContent = (e && e.status === 401)
          ? 'Откройте mini-app из каталога Hydra внутри мессенджера.'
          : (e?.message || 'Ошибка регистрации');
      }
    } finally {
      if (btn) { btn.disabled = false; btn.textContent = 'Зарегистрироваться'; }
    }
  }

  function scheduleProvisioningPoll() {
    clearTimeout(state.pollTimer);
    const hasProv = (state.servers || []).some(s => s.status === 'provisioning');
    if (!hasProv) return;
    state.pollTimer = setTimeout(async () => {
      try { await refreshServersOnly(); } catch (_) {}
    }, 5000);
  }

  async function refreshServersOnly() {
    const data = await api('/api/servers');
    state.servers = Array.isArray(data?.servers) ? data.servers : [];
    renderStats();
    renderOverviewServers();
    renderServersList();
    syncWidget();
    // refresh open sheet
    if (state.selectedServerId) {
      const s = state.servers.find(x => String(x.id) === String(state.selectedServerId));
      if (s) renderServerSheet(s);
      else closeSheet();
    }
    scheduleProvisioningPoll();
  }

  // ---------- server sheet ----------
  function openServer(id) {
    const s = (state.servers || []).find(x => String(x.id) === String(id));
    if (!s) return;
    state.selectedServerId = String(s.id);
    renderServerSheet(s);
    $('sheetBackdrop').classList.add('open');
    $('sheetBackdrop').setAttribute('aria-hidden', 'false');
  }

  function closeSheet() {
    state.selectedServerId = null;
    $('sheetBackdrop').classList.remove('open');
    $('sheetBackdrop').setAttribute('aria-hidden', 'true');
  }

  function renderServerSheet(s) {
    $('sheetStatus').innerHTML = `<span class="status-badge ${statusClass(s.status)}" style="margin:0"><span class="dot-live${s.status === 'provisioning' ? ' pulse' : ''}"></span>${esc(statusLabel(s.status))}</span>`;
    $('sheetTitle').textContent = s.name || `VPS #${s.id}`;
    $('sheetSub').textContent = s.ip ? s.ip : (s.hostname || `ID ${s.id}`);
    const left = daysLeft(s.expires_at);
    const leftText = left === null ? '—' : (left < 0 ? `истёк ${Math.abs(left)} дн. назад` : `${left} дн.`);
    $('sheetBody').innerHTML = `
      <div class="detail-grid">
        <div class="detail-item"><div class="detail-label">IP</div><div class="detail-value mono">${esc(s.ip || 'ещё не выдан')}</div></div>
        <div class="detail-item"><div class="detail-label">Тариф</div><div class="detail-value">${esc(s.plan_name || s.plan_code || '—')}</div></div>
        <div class="detail-item"><div class="detail-label">Локация</div><div class="detail-value">${esc(s.location_name || s.location || '—')}</div></div>
        <div class="detail-item"><div class="detail-label">Цена</div><div class="detail-value">${s.price != null ? esc(fmtRub(s.price)) : '—'}</div></div>
        <div class="detail-item"><div class="detail-label">Оплачен до</div><div class="detail-value">${esc(fmtDate(s.expires_at))}</div></div>
        <div class="detail-item"><div class="detail-label">Осталось</div><div class="detail-value" style="color:${left !== null && left <= 3 ? 'var(--warn)' : 'inherit'}">${esc(leftText)}</div></div>
        <div class="detail-item"><div class="detail-label">CPU / RAM / Диск</div><div class="detail-value">${esc(formatLimits(s.limits))}</div></div>
        <div class="detail-item"><div class="detail-label">Hostname</div><div class="detail-value mono">${esc(s.hostname || '—')}</div></div>
        <div class="detail-item"><div class="detail-label">Создан</div><div class="detail-value">${esc(fmtDate(s.created_at))}</div></div>
        <div class="detail-item"><div class="detail-label">Логин</div><div class="detail-value mono">root</div></div>
        <div class="detail-item"><div class="detail-label">Пароль</div><div class="detail-value mono">${s.root_password_saved ? esc(s.root_password_saved) : '<span class="muted">не сохранён</span>'}</div></div>
        <div class="detail-item"><div class="detail-label">SSH</div><div class="detail-value mono">${s.ip ? esc('ssh root@' + s.ip) : '<span class="muted">IP ещё не выдан</span>'}</div></div>
      </div>

      <div class="sheet-actions">
        <div class="action-row">
          <button class="action-btn" id="actRenew">Продлить</button>
          ${s.status === 'suspended'
            ? `<button class="action-btn" id="actUnsuspend">Включить</button>`
            : `<button class="action-btn" id="actSuspend"${s.status !== 'active' ? ' disabled' : ''}>Выключить</button>`}
        </div>
        <div class="action-row">
          <button class="action-btn" id="actPtr">Сменить PTR</button>
          <button class="action-btn" id="actCopy">Скопировать IP</button>
        </div>
        <div class="action-row">
          <button class="action-btn" id="actCopySsh">Скопировать SSH</button>
          <button class="action-btn" id="actCopyPass" ${s.root_password_saved ? '' : 'disabled'}>Скопировать пароль</button>
        </div>
        <button class="action-btn danger" id="actDelete">Удалить сервер</button>
      </div>
      <p class="form-note">Удаление необратимо. Возврат возможен только по правилам xytor (остаток срока).</p>
    `;

    $('actRenew').onclick = () => openRenew(s);
    const unsuspend = $('actUnsuspend');
    if (unsuspend) unsuspend.onclick = () => runServerAction(s, 'unsuspend', { title: 'Включить сервер', text: `Включить ${s.name || 'сервер'}? Если срок истёк, сначала потребуется продление.`, ok: 'Включить' });
    const suspend = $('actSuspend');
    if (suspend) suspend.onclick = () => runServerAction(s, 'suspend', { title: 'Выключить сервер', text: `Выключить ${s.name || 'сервер'}? Он станет недоступен до включения.`, ok: 'Выключить' });
    $('actPtr').onclick = () => openPtr(s);
    $('actCopy').onclick = () => copyText(s.ip || '', 'IP скопирован');
    const sshBtn = $('actCopySsh');
    if (sshBtn) sshBtn.onclick = () => copyText(s.ip ? `ssh root@${s.ip}` : '', 'SSH-команда скопирована');
    const passBtn = $('actCopyPass');
    if (passBtn) passBtn.onclick = () => copyText(s.root_password_saved || '', 'Пароль скопирован');
    $('actDelete').onclick = () => openDelete(s);
  }

  function formatLimits(limits) {
    if (!limits) return '—';
    const cpu = limits.cpu != null ? `${limits.cpu} vCPU` : null;
    const ram = limits.memory != null ? `${formatMb(limits.memory)} RAM` : null;
    const disk = limits.disk != null ? `${limits.disk} GB` : null;
    return [cpu, ram, disk].filter(Boolean).join(' / ') || '—';
  }
  function formatMb(mb) {
    const n = Number(mb);
    if (!Number.isFinite(n)) return `${mb} MB`;
    if (n % 1024 === 0) return `${n / 1024} GB`;
    return `${n} MB`;
  }

  async function copyText(text, okMsg) {
    if (!text) { toast('Нечего копировать'); return; }
    try {
      await navigator.clipboard.writeText(text);
      toast(okMsg || 'Скопировано');
    } catch (_) {
      const ta = document.createElement('textarea');
      ta.value = text; ta.style.position = 'fixed'; ta.style.opacity = '0';
      document.body.appendChild(ta); ta.select();
      try { document.execCommand('copy'); toast(okMsg || 'Скопировано'); }
      catch { toast('Не удалось скопировать'); }
      ta.remove();
    }
  }

  // ---------- modal / actions ----------
  function openModal({ title, text, ok = 'Продолжить', danger = false, extraHtml = '', onOk }) {
    $('modalTitle').textContent = title;
    $('modalText').textContent = text || '';
    $('modalExtra').innerHTML = extraHtml || '';
    $('modalError').textContent = '';
    const okBtn = $('modalOk');
    okBtn.textContent = ok;
    okBtn.className = danger ? 'btn-primary' : 'btn-primary';
    okBtn.style.background = danger ? 'var(--danger)' : '';
    okBtn.style.borderColor = danger ? 'var(--danger)' : '';
    okBtn.style.color = danger ? '#fff' : '';
    okBtn.disabled = false;
    $('modalBackdrop').classList.add('open');
    $('modalBackdrop').setAttribute('aria-hidden', 'false');

    const close = () => {
      $('modalBackdrop').classList.remove('open');
      $('modalBackdrop').setAttribute('aria-hidden', 'true');
      okBtn.onclick = null;
      $('modalCancel').onclick = null;
    };
    $('modalCancel').onclick = close;
    $('modalBackdrop').onclick = (e) => { if (e.target === $('modalBackdrop')) close(); };
    okBtn.onclick = async () => {
      okBtn.disabled = true;
      $('modalError').textContent = '';
      try {
        await onOk(close, (msg) => { $('modalError').textContent = msg; });
      } catch (e) {
        $('modalError').textContent = e.message || 'Ошибка';
        okBtn.disabled = false;
      }
    };
  }

  function openRenew(server) {
    const options = [
      ['1d', '1 день'],
      ['1m', '30 дней'],
      ['3m', '90 дней (−5%)'],
      ['6m', '180 дней (−10%)'],
      ['12m', '360 дней (−15%)'],
    ];
    const extra = `
      <label class="field" style="margin:0">
        <span class="field-label">Период</span>
        <select id="renewPeriod" class="input">
          ${options.map(([v,l]) => `<option value="${v}" ${v==='1m'?'selected':''}>${l}</option>`).join('')}
        </select>
      </label>`;
    openModal({
      title: 'Продлить сервер',
      text: `${server.name || 'Сервер'} будет продлён. Средства спишутся с баланса.`,
      ok: 'Продлить',
      extraHtml: extra,
      onOk: async (close) => {
        const period = $('renewPeriod').value;
        const res = await api(`/api/servers/${encodeURIComponent(server.id)}/renew`, {
          method: 'POST',
          body: JSON.stringify({ period }),
        });
        haptic('success');
        toast(`Продлено до ${fmtDate(res.expires_at)}`);
        close();
        await loadAll({ silent: true });
        await openServerById(server.id);
      }
    });
  }

  function openPtr(server) {
    const extra = `
      <label class="field" style="margin:0">
        <span class="field-label">PTR-запись</span>
        <input id="ptrValue" class="input" placeholder="host.example.com" value="${esc(server.ptr || '')}">
        <span class="field-hint">Пустое значение — сброс на дефолт (если поддерживается).</span>
      </label>`;
    openModal({
      title: 'PTR-запись',
      text: `Смена PTR для ${server.name || 'сервера'}.`,
      ok: 'Сохранить',
      extraHtml: extra,
      onOk: async (close) => {
        const ptr = $('ptrValue').value.trim();
        await api(`/api/servers/${encodeURIComponent(server.id)}/ptr`, {
          method: 'POST',
          body: JSON.stringify({ ptr }),
        });
        haptic('success');
        toast('PTR обновлён');
        close();
        await loadAll({ silent: true });
        await openServerById(server.id);
      }
    });
  }

  function openDelete(server) {
    openModal({
      title: 'Удалить сервер',
      text: `Сервер ${server.name || server.id} будет удалён без возможности восстановления. Возможен частичный возврат по остатоку срока.`,
      ok: 'Удалить',
      danger: true,
      onOk: async (close) => {
        const res = await api(`/api/servers/${encodeURIComponent(server.id)}`, { method: 'DELETE' });
        haptic('success');
        const refund = res && res.refund ? ` Возврат: ${fmtRub(res.refund)}.` : '';
        toast('Сервер удалён.' + refund);
        close();
        closeSheet();
        await loadAll({ silent: true });
      }
    });
  }

  async function runServerAction(server, action, { title, text, ok }) {
    openModal({
      title, text, ok,
      onOk: async (close) => {
        await api(`/api/servers/${encodeURIComponent(server.id)}/${action}`, { method: 'POST', body: '{}' });
        haptic('success');
        toast('Готово');
        close();
        await loadAll({ silent: true });
        await openServerById(server.id);
      }
    });
  }

  async function openServerById(id) {
    try {
      const data = await api(`/api/servers/${encodeURIComponent(id)}`);
      const s = data?.server || data;
      if (s && s.id) {
        // update local cache
        const idx = state.servers.findIndex(x => String(x.id) === String(s.id));
        if (idx >= 0) state.servers[idx] = { ...state.servers[idx], ...s };
        else state.servers.push(s);
        renderAll();
        state.selectedServerId = String(s.id);
        renderServerSheet(s);
        $('sheetBackdrop').classList.add('open');
      }
    } catch (_) {
      // fallback to cached
      const s = state.servers.find(x => String(x.id) === String(id));
      if (s) { state.selectedServerId = String(s.id); renderServerSheet(s); $('sheetBackdrop').classList.add('open'); }
    }
  }

  // ---------- buy flow ----------
  let buyDataLoaded = false;

  async function ensureBuyData() {
    if (buyDataLoaded) return;
    try {
      const [locRes, plansRes, imagesRes] = await Promise.all([
        api('/api/locations'),
        api('/api/plans'),
        api('/api/images'),
      ]);
      state.locations = Array.isArray(locRes?.locations) ? locRes.locations : [];
      state.plans = Array.isArray(plansRes?.plans) ? plansRes.plans : [];
      state.images = Array.isArray(imagesRes?.images) ? imagesRes.images : [];
      fillLocations();
      fillImages();
      buyDataLoaded = true;
    } catch (e) {
      $('buyError').textContent = 'Не удалось загрузить каталог: ' + (e.message || 'ошибка');
    }
  }

  function fillLocations() {
    const sel = $('buyLocation');
    const locs = state.locations;
    sel.innerHTML = locs.map(l => {
      const cap = l.has_capacity === false ? ' (нет мест)' : '';
      const name = `${l.name || l.code || l.id}${cap}`;
      return `<option value="${esc(l.id)}">${esc(name)}</option>`;
    }).join('') || '<option value="">Нет локаций</option>';
    sel.onchange = () => fillPlans();
    fillPlans();
  }

  function fillPlans() {
    const locId = $('buyLocation').value;
    const plans = state.plans.filter(p => !locId || String(p.location_id) === String(locId));
    const sel = $('buyPlan');
    sel.innerHTML = plans.map(p => {
      const cap = p.has_capacity === false ? ' (нет мест)' : '';
      const price = p.price != null ? fmtRub(p.price) : '—';
      const label = `${p.name || p.code} — ${price}${cap}`;
      return `<option value="${esc(p.code)}" data-plan-id="${esc(p.id)}">${esc(label)}</option>`;
    }).join('') || '<option value="">Нет тарифов для локации</option>';
    sel.onchange = updatePlanSummary;
    updatePlanSummary();
  }

  function selectedPlan() {
    const code = $('buyPlan').value;
    const locId = $('buyLocation').value;
    return state.plans.find(p => p.code === code && (!locId || String(p.location_id) === String(locId)))
      || state.plans.find(p => p.code === code)
      || null;
  }

  function updatePlanSummary() {
    const p = selectedPlan();
    if (!p) {
      $('planHint').textContent = '';
      $('buyPrice').textContent = '—';
      $('buyListPrice').textContent = '—';
      return;
    }
    const lim = p.limits || {};
    const parts = [];
    if (lim.cpu) parts.push(`${lim.cpu} vCPU`);
    if (lim.memory) parts.push(formatMb(lim.memory));
    if (lim.disk) parts.push(`${lim.disk} GB NVMe`);
    if (lim.network) parts.push(`${lim.network} Mbps`);
    $('planHint').textContent = parts.join(' · ');
    $('buyPrice').textContent = p.price != null ? fmtRub(p.price) : '—';
    $('buyListPrice').textContent = p.list_price != null ? fmtRub(p.list_price) : '—';
    fillImages(); // re-filter by plan type restrictions
    renderAccount(); // обновить предупреждение о балансе
  }

  function fillImages() {
    const imgSel = $('buyImage');
    const verSel = $('buyVersion');
    const plan = selectedPlan();
    const planType = plan?.plan_type || null;
    const planId = plan?.id || null;

    const imgs = (state.images || []).filter(img => {
      const rpt = Array.isArray(img.restricted_plan_types) ? img.restricted_plan_types : [];
      const rpi = Array.isArray(img.restricted_plan_ids) ? img.restricted_plan_ids : [];
      if (planType && rpt.includes(planType)) return false;
      if (planId && rpi.includes(planId)) return false;
      return true;
    });

    const prev = imgSel.value;
    imgSel.innerHTML = imgs.map(img => `<option value="${esc(String(img.id))}">${esc(img.name || img.id)}</option>`).join('')
      || '<option value="">Нет образов</option>';
    if ([...imgSel.options].some(o => o.value === prev)) imgSel.value = prev;
    imgSel.onchange = () => fillVersions();
    fillVersions();
  }

  function fillVersions() {
    const imgId = $('buyImage').value;
    const img = (state.images || []).find(i => String(i.id) === String(imgId));
    const versions = img?.versions || [];
    const verSel = $('buyVersion');
    verSel.innerHTML = versions.map(v => `<option value="${esc(v.id)}">${esc(v.version || v.id)}</option>`).join('')
      || '<option value="">Нет версий</option>';
  }

  function genPassword() {
    const chars = 'ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#$%_-+=';
    const arr = new Uint32Array(20);
    crypto.getRandomValues(arr);
    return Array.from(arr).map(n => chars[n % chars.length]).join('');
  }

  async function createServer() {
    const err = $('buyError');
    err.textContent = '';
    const plan = selectedPlan();
    const location_id = Number($('buyLocation').value);
    const os_version_id = $('buyVersion').value;
    const server_name = $('buyName').value.trim();
    const hostname = $('buyHostname').value.trim();
    const root_password = $('buyPassword').value;
    const period = $('buyPeriod').value;

    if (!plan) return err.textContent = 'Выберите тариф.';
    if (!location_id) return err.textContent = 'Выберите локацию.';
    if (!os_version_id) return err.textContent = 'Выберите образ ОС.';
    if (!/^[A-Za-z0-9_]{2,49}$/.test(server_name)) return err.textContent = 'Имя: латиница, цифры, _, 2–49 символов.';
    if (root_password.length < 8) return err.textContent = 'Пароль должен быть не короче 8 символов.';

    const btn = $('btnCreateServer');
    btn.disabled = true;
    btn.innerHTML = '<span class="spinner"></span> Создаём…';
    try {
      const body = {
        plan_code: plan.code,
        server_name,
        root_password,
        location_id,
        os_version_id,
        period,
      };
      if (hostname) body.hostname = hostname;
      const res = await api('/api/servers', { method: 'POST', body: JSON.stringify(body) });
      haptic('success');
      toast(`Сервер создаётся (ID ${res.id})`);
      const createdPassword = $('buyPassword').value;
      $('buyPassword').value = '';
      $('buyName').value = '';
      $('buyHostname').value = '';
      await loadAll({ silent: true });
      showScreen('servers');
      if (res.id) {
        startCreatePolling(res.id);
        await openServerById(res.id);
        // Показать данные доступа сразу
        if (createdPassword) {
          openModal({
            title: 'Сервер создан',
            text: `Сервер #${res.id} создаётся. Сохраните пароль root — он нужен для входа по SSH.`,
            ok: 'Скопировать пароль',
            extraHtml: `<div class="topup-result" style="display:block"><div>Логин: <span class="mono">root</span></div><div style="margin-top:6px">Пароль: <span class="mono">${esc(createdPassword)}</span></div><div style="margin-top:6px;color:var(--muted)">IP появится после готовности (обычно 1–2 минуты).</div></div>`,
            onOk: async (close) => { await copyText(createdPassword, 'Пароль скопирован'); close(); }
          });
        }
      }
    } catch (e) {
      haptic('error');
      const msg = e.message || 'Ошибка создания';
      let hint = '';
      if (e.status === 402) {
        const need = e.data?.need;
        const bal = e.data?.balance;
        hint = (need != null) ? ` Недостаточно средств: нужно ${fmtRub(need)}, на балансе ${fmtRub(bal)}.` : ' Недостаточно средств на балансе.';
        // предложить пополнение
        setTimeout(() => { if (confirm('Недостаточно средств. Открыть пополнение баланса?')) openTopup(); }, 50);
      } else if (e.status === 409) {
        hint = ' Нет слотов или достигнут лимит.';
      } else if (e.status === 403) {
        hint = ' Создание недоступно.';
      }
      err.textContent = msg + hint;
    } finally {
      btn.disabled = false;
      btn.textContent = 'Создать сервер';
    }
  }

  function startCreatePolling(id) {
    let attempts = 0;
    const maxAttempts = 120; // ~6 минут при 3с
    const timer = setInterval(async () => {
      attempts++;
      try {
        const data = await api(`/api/servers/${encodeURIComponent(id)}`);
        const s = data?.server || data;
        if (s && s.id) {
          const idx = state.servers.findIndex(x => String(x.id) === String(s.id));
          if (idx >= 0) state.servers[idx] = { ...state.servers[idx], ...s };
          else state.servers.push(s);
          renderAll();
          if (state.selectedServerId && String(state.selectedServerId) === String(id)) renderServerSheet(s);
          if (s.status === 'active' && s.ip) {
            clearInterval(timer);
            toast(`Сервер готов: ${s.ip}`);
            haptic('success');
            syncWidget();
            return;
          }
          if (s.status === 'banned') { clearInterval(timer); toast('Сервер заблокирован'); return; }
        }
      } catch (e) {
        if (e.status === 404) {
          clearInterval(timer);
          toast('Создание не удалось (заказ отменён, средства возвращены)');
          haptic('error');
          await loadAll({ silent: true });
          closeSheet();
          return;
        }
      }
      if (attempts >= maxAttempts) clearInterval(timer);
    }, 3000);
  }

  // ---------- billing / topup ----------
  function openTopup() {
    $('topupAmount').value = '';
    $('topupError').textContent = '';
    $('topupResult').style.display = 'none';
    $('topupResult').innerHTML = '';
    $('topupSubmit').disabled = false;
    $('topupSubmit').textContent = 'Создать запрос';
    $('topupBackdrop').classList.add('open');
  }
  function closeTopup() { $('topupBackdrop').classList.remove('open'); }

  async function submitTopup() {
    const amount = Number($('topupAmount').value);
    const err = $('topupError');
    err.textContent = '';
    if (!Number.isFinite(amount) || amount < 10) { err.textContent = 'Введите сумму от 10 ₽'; return; }
    const btn = $('topupSubmit');
    btn.disabled = true; btn.textContent = 'Создаём…';
    try {
      const res = await api('/api/billing/topup-request', { method: 'POST', body: JSON.stringify({ amount }) });
      const t = res.topup || {};
      const pay = res.payment || {};
      const link = pay.url ? `<div style="margin-top:8px"><a href="${esc(pay.url)}" target="_blank" rel="noopener">Открыть оплату</a></div>` : '';
      $('topupResult').style.display = 'block';
      $('topupResult').innerHTML = `
        <strong>${pay.url ? 'Счёт создан' : 'Запрос создан'}</strong>
        <div style="margin-top:6px">Сумма: <strong>${esc(fmtRub(t.amount))}</strong></div>
        <div>Комментарий/референс: <span class="mono">${esc(t.ref || t.id || '')}</span></div>
        <div style="margin-top:8px;color:#c7d4d4">${esc(pay.instructions || 'После оплаты баланс пополнится после подтверждения.')}</div>
        ${link}
        <div style="margin-top:8px;color:var(--muted)">${pay.url ? 'После оплаты баланс зачислится автоматически. Обновите экран через пару секунд.' : 'Статус: ожидание подтверждения. После оплаты обновите баланс.'}</div>`;
      btn.textContent = 'Готово';
      toast(pay.url ? 'Счёт на оплату создан' : 'Запрос на пополнение создан');
      haptic('success');
      if (pay.url) {
        try { window.open(pay.url, '_blank'); } catch (_) {}
      }
      await loadAll({ silent: true });
    } catch (e) {
      err.textContent = e.message || 'Ошибка';
      btn.disabled = false; btn.textContent = 'Создать запрос';
    }
  }

  async function openHistory() {
    $('historyBackdrop').classList.add('open');
    $('historyBody').innerHTML = '<div class="skeleton-list"><div class="skeleton"></div><div class="skeleton"></div></div>';
    try {
      const data = await api('/api/billing');
      state.billing = data;
      const items = [];
      for (const t of (data.topups || [])) {
        items.push({
          at: t.createdAt,
          title: t.status === 'paid' ? 'Пополнение' : (t.status === 'rejected' ? 'Пополнение отклонено' : 'Запрос на пополнение'),
          sub: `Ref: ${t.ref || t.id}${t.status === 'pending' ? ' · ожидает подтверждения' : ''}`,
          amount: t.amount,
          kind: t.status === 'paid' ? 'plus' : 'neutral',
        });
      }
      for (const l of (data.ledger || [])) {
        if (l.type === 'credit' && String(l.reason || '').includes('topup')) continue; // avoid dup
        const isPlus = l.type === 'credit';
        const map = { vps_purchase_hold: 'Покупка VPS', vps_purchase_refund: 'Возврат (ошибка покупки)', vps_renew_hold: 'Продление VPS', vps_renew_refund: 'Возврат (ошибка продления)', manual_topup: 'Пополнение (админ)', topup_confirmed: 'Пополнение подтверждено', topup_webhook: 'Пополнение' };
        items.push({
          at: l.at,
          title: map[l.reason] || l.reason || l.type,
          sub: l.serverId ? `Сервер #${l.serverId}` : (l.planCode ? `Тариф ${l.planCode}` : ''),
          amount: l.amount,
          kind: isPlus ? 'plus' : 'minus',
        });
      }
      items.sort((a,b) => String(b.at).localeCompare(String(a.at)));
      if (!items.length) {
        $('historyBody').innerHTML = '<div class="empty-state"><strong>Пока пусто</strong><p>Здесь будут пополнения и списания.</p></div>';
        return;
      }
      $('historyBody').innerHTML = items.slice(0, 30).map(it => `
        <div class="history-item">
          <div>
            <div class="history-title">${esc(it.title)}</div>
            <div class="history-sub">${esc(fmtDateTime(it.at))}${it.sub ? ' · ' + esc(it.sub) : ''}</div>
          </div>
          <div class="history-amt ${it.kind === 'plus' ? 'plus' : (it.kind === 'minus' ? 'minus' : '')}">${it.kind === 'plus' ? '+' : (it.kind === 'minus' ? '−' : '')}${esc(fmtRub(it.amount))}</div>
        </div>`).join('');
    } catch (e) {
      $('historyBody').innerHTML = `<div class="empty-state"><strong>Не удалось загрузить</strong><p>${esc(e.message || 'Ошибка')}</p></div>`;
    }
  }

  // ---------- admin ----------
  async function loadAdmin() {
    const rootErr = $('admConfig');
    try {
      const r = await api('/api/admin/overview');
      renderAdmin(r);
    } catch (e) {
      if ($('admTopups')) $('admTopups').innerHTML = `<div class="empty-state"><strong>Нет доступа</strong><p>${esc(e.message||'Ошибка')}</p></div>`;
    }
  }

  function renderAdmin(d) {
    const fmt = (n) => new Intl.NumberFormat('ru-RU', { maximumFractionDigits: 2 }).format(Number(n||0));
    if ($('admResellerBalance')) $('admResellerBalance').textContent = d?.reseller?.balance != null ? fmt(d.reseller.balance) + ' ₽' : '—';
    if ($('admUsers')) $('admUsers').textContent = String(d?.usersCount ?? 0);
    if ($('admServers')) $('admServers').textContent = String(d?.resellerServers ?? (d?.servers||[]).length ?? 0);
    if ($('admPending')) $('admPending').textContent = String(d?.pendingTopups ?? 0);

    const topups = d?.topupsPending || [];
    $('admTopups').innerHTML = topups.length ? topups.map(t => `
      <div class="admin-item">
        <div class="admin-item-top">
          <div>
            <div class="admin-item-title">${esc(fmtRub(t.amount))} · <span class="mono">${esc(t.ref||t.id)}</span></div>
            <div class="admin-item-sub">user: ${esc(t.hydraUserId)} · ${esc(fmtDateTime(t.createdAt))} · ${esc(t.provider||'manual')}</div>
          </div>
          <span class="pill warn">pending</span>
        </div>
        <div class="admin-item-actions">
          <button class="btn-xs primary" data-adm-confirm="${esc(t.id)}">Подтвердить</button>
          <button class="btn-xs danger" data-adm-reject="${esc(t.id)}">Отклонить</button>
        </div>
      </div>`).join('') : '<div class="empty-state"><strong>Нет ожидающих пополнений</strong><p>Когда пользователь создаст запрос, он появится здесь.</p></div>';

    const users = d?.users || [];
    $('admUsersList').innerHTML = users.length ? users.map(u => `
      <div class="admin-item">
        <div class="admin-item-top">
          <div>
            <div class="admin-item-title">${esc(u.hydraUserId)} ${u.isAdmin ? '<span class="pill" style="margin-left:6px">admin</span>' : ''}</div>
            <div class="admin-item-sub">Баланс: ${esc(fmtRub(u.balance))} · VPS: ${u.servers||0} · Был: ${esc(fmtDateTime(u.lastSeenAt))}</div>
          </div>
        </div>
        <div class="admin-item-actions">
          <button class="btn-xs" data-adm-credit="${esc(u.hydraUserId)}">+ Начислить</button>
          ${!u.isAdmin ? `<button class="btn-xs" data-adm-promote="${esc(u.hydraUserId)}">Сделать админом</button>` : ''}
          ${u.hydraUserId !== (state.me?.id||'') ? `<button class="btn-xs danger" data-adm-deluser="${esc(u.hydraUserId)}">Удалить</button>` : ''}
        </div>
      </div>`).join('') : '<div class="empty-state"><strong>Пользователей нет</strong></div>';

    const servers = d?.servers || [];
    $('admServersList').innerHTML = servers.length ? servers.slice(0,50).map(s => `
      <div class="admin-item">
        <div class="admin-item-top">
          <div>
            <div class="admin-item-title">${esc(s.name||('VPS #'+s.id))} <span class="muted">#${esc(s.id)}</span></div>
            <div class="admin-item-sub">${esc(s.status||'—')} · ${esc(s.ip||'—')} · ${esc(formatLimits(s.limits||{}))} · ${esc(fmtRub(s.price))}/мес · до ${esc(fmtDate(s.paid_until))}</div>
            <div class="admin-item-sub">Владелец: ${s.owner_hydra_user_id ? `<span class="mono">${esc(s.owner_hydra_user_id)}</span>` : '<span style="color:var(--warn)">не привязан</span>'}</div>
          </div>
          <span class="pill ${esc(statusClass(s.status))}">${esc(statusLabel(s.status))}</span>
        </div>
        <div class="admin-item-actions">
          ${!s.owner_hydra_user_id ? `<button class="btn-xs primary" data-adm-claimsrv="${esc(s.id)}">Привязать ко мне</button>` : ''}
          <button class="btn-xs" data-adm-open-srv="${esc(s.id)}">Открыть</button>
        </div>
      </div>`).join('') : '<div class="empty-state"><strong>Серверов нет</strong></div>';

    const c = d?.config || {};
    const ledger = (d?.recentLedger || []).slice(0,10);
    $('admConfig').innerHTML = `
      <div class="kv"><span class="k">Провайдер оплаты</span><span class="v">${esc(c.paymentProvider||'manual')}</span></div>
      <div class="kv"><span class="k">RollyPay настроен</span><span class="v">${c.rollypayConfigured ? 'да' : 'нет'}</span></div>
      <div class="kv"><span class="k">Webhook URL</span><span class="v mono" style="font-size:11px">${esc(c.webhookUrl||'—')}</span></div>
      <div class="kv"><span class="k">Admin auto-first</span><span class="v">${c.adminAutoFirst ? 'включён' : 'выключен'}</span></div>
      <div class="kv"><span class="k">Device register</span><span class="v">${c.allowDeviceRegister ? 'включён' : 'выключен'}</span></div>
      <div class="kv"><span class="k">Хостинг</span><span class="v">${esc(PUBLIC_APP_URL || location.origin)}</span></div>
      <div style="margin-top:14px; border-top:1px solid var(--line-soft); padding-top:14px">
        <div class="field-label" style="margin-bottom:8px">Назначить админа по Hydra ID</div>
        <div style="display:flex; gap:8px">
          <input class="input" id="admPromoteId" placeholder="user@hydra... или ID" style="flex:1; min-width:0" />
          <button class="btn-xs primary" id="admPromoteBtn">Назначить</button>
        </div>
        <div class="muted" style="font-size:12px; margin-top:8px">Текущий ID: <span class="mono">${esc(state.me?.id||'—')}</span></div>
      </div>
      <div style="margin-top:14px; border-top:1px solid var(--line-soft); padding-top:14px">
        <div class="field-label" style="margin-bottom:8px">Последние операции</div>
        ${ledger.length ? ledger.map(l => `<div class="kv"><span class="k">${esc(l.reason||l.type||'op')} · ${esc((l.userId||'').slice(0,18))}</span><span class="v">${l.type==='debit' ? '-' : '+'}${esc(fmtRub(l.amount))}</span></div>`).join('') : '<div class="muted" style="font-size:12px">Пока нет операций</div>'}
      </div>`;

    $$('#admTopups [data-adm-confirm]').forEach(b => b.onclick = () => adminConfirmTopup(b.dataset.admConfirm));
    $$('#admTopups [data-adm-reject]').forEach(b => b.onclick = () => adminRejectTopup(b.dataset.admReject));
    $$('#admUsersList [data-adm-credit]').forEach(b => b.onclick = () => adminCreditUser(b.dataset.admCredit));
    $$('#admUsersList [data-adm-promote]').forEach(b => b.onclick = async () => {
      try { await api(`/api/admin/users/${encodeURIComponent(b.dataset.admPromote)}/promote`, { method:'POST', body: JSON.stringify({ isAdmin:true }) }); toast('Админ назначен'); await loadAdmin(); } catch(e){ toast(e.message||'Ошибка'); }
    });
    $$('#admUsersList [data-adm-deluser]').forEach(b => b.onclick = async () => {
      if (!confirm('Удалить пользователя ' + b.dataset.admDeluser + '?')) return;
      try { await api(`/api/admin/users/${encodeURIComponent(b.dataset.admDeluser)}/delete`, { method:'POST', body: JSON.stringify({}) }); toast('Пользователь удалён'); await loadAdmin(); } catch(e){ toast(e.message||'Ошибка'); }
    });
    $$('#admServersList [data-adm-claimsrv]').forEach(b => b.onclick = async () => {
      try { await api(`/api/admin/servers/${encodeURIComponent(b.dataset.admClaimsrv)}/assign`, { method:'POST', body: JSON.stringify({ ownerHydraUserId: state.me?.id }) }); toast('Сервер привязан'); await loadAdmin(); await loadAll({silent:true}); } catch(e){ toast(e.message||'Ошибка'); }
    });
    $$('#admServersList [data-adm-open-srv]').forEach(b => b.onclick = () => { showScreen('servers'); openServer(b.dataset.admOpenSrv); });
    const pBtn = $('admPromoteBtn');
    if (pBtn) pBtn.onclick = async () => {
      const id = ($('admPromoteId')?.value || '').trim();
      if (!id) return toast('Укажите ID');
      try {
        await api(`/api/admin/users/${encodeURIComponent(id)}/promote`, { method:'POST', body: JSON.stringify({ isAdmin: true }) });
        toast('Админ назначен'); $('admPromoteId').value=''; await loadAdmin();
      } catch(e) { toast(e.message||'Ошибка'); }
    };
  }

  async function adminConfirmTopup(id) {
    if (!confirm('Подтвердить пополнение и зачислить баланс?')) return;
    try {
      await api(`/api/admin/topups/${encodeURIComponent(id)}/confirm`, { method:'POST', body: JSON.stringify({}) });
      toast('Пополнение подтверждено');
      await loadAdmin();
      await loadAll({ silent:true });
    } catch(e) { toast(e.message||'Ошибка'); }
  }
  async function adminRejectTopup(id) {
    if (!confirm('Отклонить запрос на пополнение?')) return;
    try {
      await api(`/api/admin/topups/${encodeURIComponent(id)}/reject`, { method:'POST', body: JSON.stringify({}) });
      toast('Отклонено');
      await loadAdmin();
    } catch(e) { toast(e.message||'Ошибка'); }
  }
  async function adminCreditUser(hydraUserId) {
    const amount = prompt('Сумма начисления (₽):', '100');
    if (!amount) return;
    try {
      await api(`/api/admin/users/${encodeURIComponent(hydraUserId)}/credit`, { method:'POST', body: JSON.stringify({ amount: Number(amount), reason:'manual_admin_credit' }) });
      toast('Баланс начислен');
      await loadAdmin();
      await loadAll({ silent:true });
    } catch(e) { toast(e.message||'Ошибка'); }
  }

  // ---------- events / init ----------
  function bindEvents() {
    $('btnRefresh').onclick = () => { haptic(); loadAll(); };
    $('btnQuickBuy').onclick = () => { haptic(); showScreen('buy'); };
    $('btnBuyFromList').onclick = () => { haptic(); showScreen('buy'); };
    $('btnTopup').onclick = () => { haptic(); openTopup(); };
    $('btnHistory').onclick = () => { haptic(); openHistory(); };
    const ar = $('btnAdminRefresh'); if (ar) ar.onclick = () => { haptic(); loadAdmin(); };
    $('topupCancel').onclick = closeTopup;
    $('topupSubmit').onclick = submitTopup;
    $('topupBackdrop').addEventListener('click', (e) => { if (e.target === $('topupBackdrop')) closeTopup(); });
    $('historyClose').onclick = () => $('historyBackdrop').classList.remove('open');
    $('historyBackdrop').addEventListener('click', (e) => { if (e.target === $('historyBackdrop')) $('historyBackdrop').classList.remove('open'); });

    $$('.tab').forEach(t => t.addEventListener('click', () => { haptic(); showScreen(t.dataset.tab); }));

    $$('.stat-card[data-go]').forEach(card => {
      card.addEventListener('click', () => {
        haptic();
        const filter = card.dataset.filter || 'all';
        state.filter = filter;
        $$('#serverFilters .filter').forEach(f => f.classList.toggle('active', f.dataset.filter === filter));
        showScreen(card.dataset.go);
      });
    });

    $$('.text-btn[data-go]').forEach(btn => {
      btn.addEventListener('click', () => {
        haptic();
        state.filter = btn.dataset.filter || 'all';
        $$('#serverFilters .filter').forEach(f => f.classList.toggle('active', f.dataset.filter === state.filter));
        showScreen(btn.dataset.go);
      });
    });

    $$('#serverFilters .filter').forEach(btn => {
      btn.addEventListener('click', () => {
        state.filter = btn.dataset.filter;
        $$('#serverFilters .filter').forEach(f => f.classList.toggle('active', f === btn));
        renderServersList();
      });
    });

    $('sheetClose').onclick = closeSheet;
    $('sheetBackdrop').addEventListener('click', (e) => { if (e.target === $('sheetBackdrop')) closeSheet(); });

    $('btnCreateServer').onclick = createServer;
    $('btnGenPass').onclick = () => { $('buyPassword').value = genPassword(); $('buyPassword').type = 'text'; toast('Пароль сгенерирован'); };
    $('btnTogglePass').onclick = () => {
      const p = $('buyPassword');
      p.type = p.type === 'password' ? 'text' : 'password';
    };

    // Esc closes overlays (desktop)
    document.addEventListener('keydown', (e) => {
      if (e.key === 'Escape') { closeSheet(); $('modalBackdrop').classList.remove('open'); }
    });
  }

  async function init() {
    bindEvents();
    // Initial skeleton already in HTML
    await loadAll();
    // Preload catalog lazily
    setTimeout(() => { ensureBuyData().catch(() => {}); }, 800);
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init);
  else init();
})();
