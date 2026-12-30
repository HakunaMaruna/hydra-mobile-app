(function(){
  const _fetch = (typeof window !== 'undefined' && window.fetch) ? window.fetch.bind(window) : null;
  let csrfToken='';
  let authenticated=false;

  async function apiFetch(url, options={}) {
    const headers = Object.assign({}, options.headers || {});
    const method = (options.method || 'GET').toUpperCase();
    if (method !== 'GET' && method !== 'HEAD') {
      if (options.body && !headers['Content-Type'] && typeof options.body === 'string') headers['Content-Type'] = 'application/json';
      if (csrfToken) headers['X-CSRF-Token'] = csrfToken;
    }
    const resp = await _fetch(url, Object.assign({}, options, { headers }));
    const data = await resp.json().catch(()=>({}));
    if (resp.status === 401) { renderLogin(data.error === 'invalid_credentials' ? 'Неверный логин или пароль' : 'Требуется вход'); throw new Error(data.error || 'unauthorized'); }
    if (resp.status === 403) { throw new Error(data.error || 'forbidden'); }
    if (!resp.ok || data.error) { throw new Error(data.error || 'HTTP ' + resp.status); }
    return data;
  }

  function renderLogin(message, pendingToken){
    authenticated=false;
    document.body.classList.remove('authed');
    document.body.classList.add('not-authed');
    const shell=document.querySelector('.shell'); if(shell) shell.hidden=true;
    const loginRoot=document.getElementById('loginRoot'); if(!loginRoot) return;
    loginRoot.hidden=false;
    loginRoot.innerHTML = `
      <div class="loginCard">
        <div class="loginBrand"><span class="brandMark">HG</span><span>ejabberd Admin</span></div>
        <h1 class="loginTitle">Вход в админку</h1>
        <p class="muted">${pendingToken ? 'Пароль принят. Введите код из приложения-аутентификатора (TOTP).' : 'Без регистрации. Введите логин и пароль администратора.'}</p>
        ${message ? `<div class="empty err">${esc(message)}</div>` : ''}
        ${pendingToken ? `
        <form id="totpForm" class="form">
          <label>Код TOTP <input id="totpCode" name="code" inputmode="numeric" autocomplete="one-time-code" required></label>
          <button class="btn btnPrimary" type="submit">Подтвердить</button>
          <button class="btn" type="button" id="totpBack">Назад к паролю</button>
        </form>` : `
        <form id="loginForm" class="form">
          <label>Логин <input id="loginUser" name="username" autocomplete="username" required></label>
          <label>Пароль <input id="loginPass" name="password" type="password" autocomplete="current-password" required></label>
          <button class="btn btnPrimary" type="submit">Войти</button>
        </form>`}
      </div>`;
    const form=document.getElementById('loginForm');
    form?.addEventListener('submit', async (e)=>{
      e.preventDefault();
      const username = document.getElementById('loginUser')?.value || '';
      const password = document.getElementById('loginPass')?.value || '';
      try {
        const r = await apiFetch('/api/login',{method:'POST',body:JSON.stringify({username,password})});
        if(r && r.totpRequired && r.pendingToken){ renderLogin('', r.pendingToken); return; }
        csrfToken = r.csrfToken || '';
        authenticated=true;
        renderPage(currentPage || 'dashboard');
      } catch(ex) {
        renderLogin(ex?.message==='invalid_credentials' ? 'Неверный логин или пароль' : (ex?.message || 'Ошибка входа'));
      }
    });
    const totpForm=document.getElementById('totpForm');
    totpForm?.addEventListener('submit', async (e)=>{
      e.preventDefault();
      const code = document.getElementById('totpCode')?.value || '';
      try {
        const r = await apiFetch('/api/login/totp',{method:'POST',body:JSON.stringify({pendingToken,code})});
        csrfToken = r.csrfToken || '';
        authenticated=true;
        renderPage(currentPage || 'dashboard');
      } catch(ex) {
        renderLogin(ex?.message==='invalid_totp' ? 'Неверный код TOTP — войдите заново по паролю' : (ex?.message || 'Ошибка входа'));
      }
    });
    document.getElementById('totpBack')?.addEventListener('click', ()=>renderLogin(''));
    document.getElementById(pendingToken ? 'totpCode' : 'loginUser')?.focus();
  }

  // (demo modal removed)

  const $content = document.querySelector('.content');
  const esc = (s) => String(s ?? '').replace(/[&<>'"]/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;',"'":'&#39;','"':'&quot;'}[c]));
  const fmtBytes = (b) => { b=Number(b||0); if(b>=1073741824)return (b/1073741824).toFixed(1)+' ГБ'; if(b>=1048576)return (b/1048576).toFixed(1)+' МБ'; if(b>=1024)return (b/1024).toFixed(0)+' КБ'; return b+' Б'; };
  const fmtUptime = (s) => { s=Number(s||0); const d=Math.floor(s/86400),h=Math.floor(s%86400/3600),m=Math.floor(s%3600/60); return (d?d+'д ':'')+(h?h+'ч ':'')+m+'м'; };
  const pill = (s,kind='') => `<span class="pill ${kind}">${esc(s)}</span>`;

  function spark(data, valueKey, color='#7c5cff'){
    const vals=(data||[]).map(x=>Number(x[valueKey]||0)); if(!vals.length) return '';
    const max=Math.max(1,...vals); const min=Math.min(0,...vals); const w=240,h=48; 
    const pts=vals.map((v,i)=>{ const x=vals.length===1?0:i*w/(vals.length-1); const y=h-((v-min)/(max-min||1))*(h-4)-2; return x.toFixed(1)+','+y.toFixed(1); }).join(' ');
    return `<svg viewBox="0 0 ${w} ${h}" width="100%" height="48" preserveAspectRatio="none"><polyline fill="none" stroke="${color}" stroke-width="2.5" points="${pts}"/></svg>`;
  }

  function donut(percent,color='#7c5cff'){
    percent=Math.max(0,Math.min(100,Number(percent||0))); const r=36,c=2*Math.PI*r, dash=c*percent/100;
    return `<svg viewBox="0 0 96 96" width="96" height="96"><circle cx="48" cy="48" r="${r}" fill="none" stroke="var(--surface-3)" stroke-width="10"/><circle cx="48" cy="48" r="${r}" fill="none" stroke="${color}" stroke-width="10" stroke-linecap="round" stroke-dasharray="${dash} ${c-dash}" transform="rotate(-90 48 48)"/><text x="48" y="53" text-anchor="middle" fill="var(--fg)" font-size="18">${percent.toFixed(0)}%</text></svg>`;
  }

  function card(title,kpi,sub,extra=''){ return `<div class="card"><h3>${esc(title)}</h3><div class="kpi">${esc(kpi)}</div><div class="sub">${esc(sub||'')}</div>${extra}</div>`; }

  function monitorBlock(d, sys, st){
    const problems=[];
    let checkedAge=null;
    if(st && Array.isArray(st.problems)){
      (st.problems||[]).forEach(p=>problems.push(p && p.title ? p.title : String(p)));
      if(st.checkedAt){ checkedAge=Math.max(0, Math.round(Date.now()/1000 - st.checkedAt/1000)); }
      if(checkedAge!==null && checkedAge>60) problems.push('нет свежих проверок ('+checkedAge+' с)');
    } else {
      const srv = d.server||{}; const mem=sys.memory||{}; const disk=sys.disk||{}; const cpu=sys.cpu||{};
      if(!srv.online) problems.push('ejabberd недоступен');
      if((mem.percent||0) >= 90) problems.push('Память: ' + (mem.percent||0) + '%');
      if((disk.percent||0) >= 90) problems.push('Диск: ' + (disk.percent||0) + '%');
      if((cpu.percent||0) >= 95) problems.push('CPU: ' + (cpu.percent||0) + '%');
    }
    const ok = problems.length===0;
    const n = problems.length;
    const word = n===1 ? 'проблема' : (n>=2 && n<=4 ? 'проблемы' : 'проблем');
    const title = ok ? 'Всё доступно' : ('Найдено ' + n + ' ' + word);
    const icon = ok ? '&#10003;' : '&#9888;';
    const color = ok ? 'var(--green,#4caf7d)' : 'var(--amber,#f0b45c)';
    const bg = ok ? 'rgba(74,216,127,.10)' : 'rgba(240,180,92,.12)';
    const border = ok ? 'rgba(74,216,127,.35)' : 'rgba(240,180,92,.45)';
    const comps = (st && st.components) || {};
    const bits = [];
    if(comps.ejabberd) bits.push('ejabberd ' + (comps.ejabberd.ok ? 'OK' : 'FAIL'));
    if(comps.db) bits.push('БД ' + (comps.db.ok === false ? 'FAIL' : 'OK'));
    if(comps.muc) bits.push('MUC ' + (comps.muc.ok ? 'OK' : 'FAIL'));
    if(comps.tls && comps.tls.daysLeft != null) bits.push('TLS ' + comps.tls.daysLeft + ' дн.');
    if(comps.disk) bits.push('диск ' + comps.disk.percent + '%');
    if(comps.memory) bits.push('память ' + comps.memory.percent + '%');
    const meta = st && Array.isArray(st.problems)
      ? (checkedAge!=null ? ('проверено ' + checkedAge + ' с назад') : 'проверено только что')
      : 'по данным дашборда';
    const details = ok
      ? '<span class="muted">' + (bits.length ? esc(bits.join(' · ')) + ' — ' : '') + meta + '</span>'
      : '<span class="muted">' + esc(problems.join(' · ')) + ' — ' + meta + '</span>';
    return `<div class="panel" style="padding:14px 16px;display:flex;align-items:center;gap:14px;border:1px solid ${border};background:${bg}">
      <div style="width:36px;height:36px;border-radius:10px;display:flex;align-items:center;justify-content:center;background:${color};color:#111;font-weight:700;font-size:18px;flex:0 0 36px">${icon}</div>
      <div style="min-width:0"><div style="font-weight:700;color:var(--fg);font-size:15px">${esc(title)}</div><div style="margin-top:2px;font-size:13px">${details}</div></div>
      <div style="margin-left:auto">${ok?pill('OK','pillGreen'):pill('attention','pillAmber')}</div>
    </div>`;
  }

  function renderLoading(title){
    if(!$content) return;
    $content.innerHTML = `<div class="pageHead"><div><h1>${esc(title)}</h1><p>Загрузка данных…</p></div></div><div class="panel"><div class="empty">Загрузка…</div></div>`;
  }

  let dashboardLoading=false;
  let metricsRange = '1h';
  const METRICS_RANGES = [
    {key:'1h', label:'1 ч'},
    {key:'6h', label:'6 ч'},
    {key:'24h', label:'24 ч'},
    {key:'7d', label:'7 дн'},
  ];
  function fmtAgo(ms){
    if(!ms) return 'нет данных';
    const sec = Math.max(0, Math.round(Date.now() - Number(ms)));
    if(sec < 15000) return 'только что';
    const s = Math.round(sec/1000);
    if(s < 60) return s + ' с назад';
    const m = Math.round(s/60);
    if(m < 60) return m + ' мин назад';
    const h = Math.round(m/60);
    return h + ' ч назад';
  }
  let dashboardSoftBusy=false;
  async function updateDashboardData(){
    if(dashboardSoftBusy || !$content || currentPage!=='dashboard' || document.hidden || !authenticated) return;
    dashboardSoftBusy=true;
    try {
      const [dr,hr]=await Promise.allSettled([apiFetch('/api/dashboard'), apiFetch('/api/dashboard/history?range='+encodeURIComponent(metricsRange))]);
      if(dr.status!=='fulfilled' || !dr.value || dr.value.error) return;
      const d=dr.value; const hist=hr.status==='fulfilled'?hr.value:{};
      const sys=d.system||{}; const mem=sys.memory||{}; const disk=sys.disk||{}; const cpu=sys.cpu||{};
      const cards=d.cards||{}; const net=sys.net||{}; const bkp=d.backups||{}; const bkpDisk=bkp.disk||{};
      const updatedAt=(hist&&hist.updatedAt)||d.generatedAt||0;
      const fresh=document.getElementById('dataFresh'); if(fresh) fresh.textContent='Данные: '+fmtAgo(updatedAt);
      const hdrStatus=document.getElementById('hdrStatus'); if(hdrStatus){ const on=!!(d.server&&d.server.online); hdrStatus.textContent=on?'online':'offline'; hdrStatus.className='pill '+(on?'pillGreen':'pillRed'); }
      const hdrDomain=document.getElementById('hdrDomain'); if(hdrDomain) hdrDomain.textContent=(d.server&&d.server.domain)||'—';
      const monitorBox=document.getElementById('monitorBox'); if(monitorBox) monitorBox.innerHTML=monitorBlock(d,sys,null);
      const kpis=$content.querySelectorAll('.cards .kpi');
      const lastBackupAge=bkp.lastAgeSec!=null?fmtUptime(bkp.lastAgeSec)+' назад':'нет';
      const vals=[cards.users||0,cards.online||0,cards.muc||0,cards.messages||0,(cpu.percent||0)+'%',fmtBytes(mem.used),fmtBytes(disk.used),fmtUptime(sys.uptimeSeconds),fmtBytes(net.rxBps||0)+'/s',fmtBytes(net.txBps||0)+'/s',bkp.count||0,fmtBytes(bkp.totalSize||0)];
      vals.forEach((v,i)=>{ if(kpis[i]) kpis[i].textContent=String(v); });
      const subs=$content.querySelectorAll('.cards .sub');
      const subVals={8:'всего '+fmtBytes(net.rxBytes||0),9:'всего '+fmtBytes(net.txBytes||0),10:'последний: '+lastBackupAge,11:fmtBytes(bkpDisk.free||0)+' свободно'};
      Object.entries(subVals).forEach(([i,v])=>{ const el=subs[Number(i)]; if(el) el.textContent=v; });
    } catch(e) {} finally { dashboardSoftBusy=false; }
  }
  // Компактная сводка модерации для общего дашборда (P4.2 follow-up).
  // Использует тот же read-only /api/v1/catalog/admin/metrics, что и вкладка
  // «Метрики» в «Модерации»; при недоступности блок просто не рисуется.
  function moderationDashPanel(m){
    if(!m || typeof m!=='object') return '';
    const s = m.submissions || {}; const byS = s.by_status || {};
    const it = m.items || {}; const byI = it.by_status || {};
    const ap = m.appeals || {}; const byA = ap.by_status || {};
    const cm = m.comments || {}; const byC = cm.by_status || {};
    const rate = (s.reject_rate_pct===null || s.reject_rate_pct===undefined) ? '—' : (s.reject_rate_pct + '%');
    const pendingTotal = (byS.pending||0) + (byC.pending||0) + (byA.open||0);
    const recent = (m.recent||[]).slice(0,3);
    return `<div class="panel">
      <div class="panelHead"><h2>Модерация · сводка</h2>
        <button class="btn btnSm" id="dashModOpen">Открыть метрики</button></div>
      <div class="cards" style="padding:0 0 10px">
        ${card('Очередь ждёт', m.queue_pending||0, 'заявки: '+(byS.pending||0)+' · отзывы: '+(byC.pending||0)+' · апелляции: '+(byA.open||0))}
        ${card('Одобрено / отклонено', (s.approved||0)+' / '+(s.rejected||0), 'доля отказов: '+rate)}
        ${card('Среднее время ревью', fmtDurationSec(s.avg_review_sec), 'медиана: '+fmtDurationSec(s.median_review_sec))}
        ${card('На модерации сейчас', pendingTotal, 'заявок: '+(s.total||0)+' · элементов: '+(it.total||0))}
      </div>
      ${recent.length ? `<div class="tableWrap"><table>
        <thead><tr><th>Время</th><th>Кто</th><th>Действие</th><th>Элемент</th><th>Комментарий</th></tr></thead>
        <tbody>${recent.map(e=>`<tr>
          <td class="muted">${esc(fmtDateTime(e.ts))}</td>
          <td class="mono">${esc(e.actor||'—')}</td>
          <td>${esc(e.action||'')}</td>
          <td class="mono muted">${esc(e.item_id||'—')}</td>
          <td style="max-width:340px">${esc(e.note||'')}</td>
        </tr>`).join('')}</tbody></table></div>` : ''}
    </div>`;
  }

  async function renderDashboard(){
    if(!$content || dashboardLoading) return;
    dashboardLoading=true;
    try { await renderDashboardInner(); } finally { dashboardLoading=false; }
  }
  async function renderDashboardInner(){
    if(!$content) return;
    renderLoading('Дашборд');
    let d=null,hist={items:[]},mod=null;
    let statusPromise=null;
    try {
      statusPromise = apiFetch('/api/status').catch(()=>null);
      const [dr, hr, mr] = await Promise.allSettled([
        apiFetch('/api/dashboard'),
        apiFetch('/api/dashboard/history?range=' + encodeURIComponent(metricsRange)),
        apiFetch('/api/v1/catalog/admin/metrics'),
      ]);
      if (dr.status==='fulfilled') d = dr.value;
      if (hr.status==='fulfilled') hist = hr.value;
      // Метрики модерации — необязательный блок: при ошибке/401 дашборд
      // всё равно рисуется (тот же контракт, что у /api/status).
      if (mr.status==='fulfilled') mod = mr.value;
    } catch(e){}
    if(!d || d.error){
      $content.innerHTML = `<div class="pageHead"><div><h1>Дашборд</h1></div></div><div class="empty">Нет данных API: ${esc(d?.error||'server unavailable')}</div>`; return;
    }
    const sys=d.system||{}; const mem=sys.memory||{}; const disk=sys.disk||{}; const cpu=sys.cpu||{}; const xmpp=d.xmpp||{};
    const cards=d.cards||{}; 
    const users=d.users||[]; const onlineSet=new Set((d.onlineSessions||[]).map(j=>j.split('/')[0]));
    const channels=d.channels||[];
    const h = Array.isArray(hist) ? hist : (hist.items || []);
    const updatedAt = (hist && hist.updatedAt) || d.generatedAt || 0;
    const sourceLabel = hist && hist.source === 'memory' ? ' · память' : '';
    const rangeBtns = METRICS_RANGES.map(r=>`<button class="btn${metricsRange===r.key?' btnPrimary':''}" data-range="${r.key}">${r.label}</button>`).join('');
    const serverMetric = (title,value,sub,pct,color,key)=>`<div class="card"><h3>${esc(title)}</h3><div style="display:flex;align-items:center;justify-content:space-between;gap:12px"><div><div class="kpi">${esc(value)}</div><div class="sub">${esc(sub||'')}</div></div>${donut(pct,color)}</div>${spark(h,key,color)}</div>`;
    // update header
    const hdrStatus = document.getElementById('hdrStatus');
    if(hdrStatus){ const on = !!(d.server&&d.server.online); hdrStatus.textContent = on ? 'online' : 'offline'; hdrStatus.className = 'pill ' + (on ? 'pillGreen' : 'pillRed'); }
    const hdrDomain = document.getElementById('hdrDomain');
    if(hdrDomain) hdrDomain.textContent = (d.server&&d.server.domain) || '—';

    const net = (sys && sys.net) || {};
    const bkp = d.backups || {};
    const rxRate = fmtBytes(net.rxBps||0) + '/s';
    const txRate = fmtBytes(net.txBps||0) + '/s';
    const lastBackupAge = bkp.lastAgeSec!=null ? fmtUptime(bkp.lastAgeSec) + ' назад' : 'нет';
    const bkpDisk = bkp.disk || {};
    $content.innerHTML = `
      <div class="pageHead"><div><h1>Дашборд</h1><p>Состояние сервера и ejabberd.</p></div><div class="rowActions"><span class="muted" id="dataFresh">Данные: ${esc(fmtAgo(updatedAt))}${esc(sourceLabel)}</span><button class="btn" id="refresh">Обновить</button></div></div>
      <div id="monitorBox">${monitorBlock(d, sys, null)}</div>
      <div class="cards">
        ${card('Пользователи',cards.users||0,'registered')}
        ${card('Активные сессии',cards.online||0,'online')}
        ${card('Каналы / MUC',cards.muc||0,'online rooms')}
        ${card('Сообщения',cards.messages||0,'MAM + offline')}
      </div>
      <div class="cards">
        ${serverMetric('CPU',(cpu.percent||0)+'%',(cpu.load||[])[0]?.toFixed?.(2)+' load',cpu.percent,'#7c5cff','cpu')}
        ${serverMetric('Память',fmtBytes(mem.used),fmtBytes(mem.total)+' total',mem.percent,'#4ad8ff','memoryPercent')}
        ${serverMetric('Диск',fmtBytes(disk.used),fmtBytes(disk.total)+' total',disk.percent,'#ffb454','diskPercent')}
        ${serverMetric('Uptime',fmtUptime(sys.uptimeSeconds),'server',Math.min(100,(sys.uptimeSeconds||0)/86400),'#8ff0b4','uptimeSeconds')}
      </div>
      <div class="cards">
        ${card('Трафик ↓ RX', rxRate, 'всего ' + fmtBytes(net.rxBytes||0))}
        ${card('Трафик ↑ TX', txRate, 'всего ' + fmtBytes(net.txBytes||0))}
        ${card('Бэкапы', bkp.count||0, 'последний: ' + lastBackupAge)}
        ${card('Хранилище бэкапов', fmtBytes(bkp.totalSize||0), fmtBytes(bkpDisk.free||0) + ' свободно')}
      </div>
      ${mod ? moderationDashPanel(mod) : ''}
      <div class="panel" style="padding:12px 14px;display:flex;align-items:center;gap:10px;flex-wrap:wrap">
        <span class="muted">История:</span>
        <div class="rowActions" id="metricsRangeBtns">${rangeBtns}</div>
        <span class="muted" style="margin-left:auto">Обновлено: ${esc(fmtAgo(updatedAt))}${esc(sourceLabel)}</span>
      </div>
      <div class="grid2">
        <div class="panel"><div class="panelHead"><h2>Метрики CPU / Memory / Disk</h2><span class="muted">${h.length} точек</span></div><div class="card">${spark(h,'cpu','#7c5cff')}${spark(h,'memoryPercent','#4ad8ff')}${spark(h,'diskPercent','#ffb454')}</div></div>
        <div class="panel"><div class="panelHead"><h2>Трафик сети (реальный)</h2><span class="muted">RX/TX</span></div><div class="card"><div class="muted" style="margin-bottom:8px">↓ ${esc(rxRate)} · ↑ ${esc(txRate)}</div>${spark(h,'rxBps','#4ad8ff')}${spark(h,'txBps','#8ff0b4')}</div></div>
      </div>
      <div class="grid2">
        <div class="panel"><div class="panelHead"><h2>XMPP</h2></div><div class="card">MAM ${esc(xmpp.mamCount||0)} · Offline ${esc(xmpp.offline||0)} · Occupants ${esc(xmpp.mucOccupants||0)}${spark(h,'mamCount','#d4b7ff')}</div></div>
        <div class="panel"><div class="panelHead"><h2>Сервер бэкапов / хранилище</h2>${pill((bkp.count||0)+' файлов',(bkp.count>0?'pillGreen':'pillYellow'))}</div>
          <div class="card" style="display:flex;flex-direction:column;gap:8px">
            <div><span class="muted">Путь:</span> <span class="mono">${esc(bkp.path||'/var/lib/hg-server-admin/backups')}</span></div>
            <div><span class="muted">Последний бэкап:</span> <strong>${esc(lastBackupAge)}</strong>${bkp.last?.name?` <span class="muted mono">(${esc(bkp.last.name)})</span>`:''}</div>
            <div><span class="muted">Размер хранилища:</span> ${esc(fmtBytes(bkp.totalSize||0))} · <span class="muted">свободно на диске:</span> ${esc(fmtBytes(bkpDisk.free||0))}</div>
            <div class="rowActions" style="margin-top:4px"><button class="btn btnSm" id="dashBackupNow">Создать бэкап</button><button class="btn btnSm" id="dashBackupRefresh">Обновить</button></div>
            <div id="dashBackupOut" class="muted" style="font-size:12px"></div>
          </div>
        </div>
      </div>
      <div class="panel"><div class="panelHead"><h2>Каналы и MUC-комнаты</h2>${pill(channels.length+' total','pillPurple')}</div><div class="tableWrap"><table>
        <thead><tr><th>Канал</th><th>JID</th><th class="right">Occupants</th></tr></thead><tbody>
        ${channels.length?channels.map(r=>`<tr><td><div class="userCell"><span class="pill pillPurple">C</span>${esc(r.name)}</div></td><td class="mono muted">${esc(r.jid)}</td><td class="right">${esc(r.occupants ?? '—')}</td></tr>`).join(''):'<tr><td colspan="3" class="empty">Нет онлайн-комнат</td></tr>'}
      </tbody></table></div></div>
      <div class="panel"><div class="panelHead"><h2>Пользователи</h2>${pill(users.length+' registered','pillBlue')}</div><div class="tableWrap"><table>
        <thead><tr><th>Пользователь</th><th>JID</th><th>Presence</th></tr></thead><tbody>
        ${users.length?users.map(u=>{const bare=(u.jid||'').split('/')[0]; return `<tr><td><div class="userCell"><div class="avatar">${esc((u.jid||'?').slice(0,1).toUpperCase())}</div><strong>${esc((u.jid||'').split('@')[0])}</strong></div></td><td class="mono muted">${esc(u.jid)}</td><td>${(u.online||onlineSet.has(bare))?pill('online','pillGreen'):pill('offline')}</td></tr>`;}).join(''):'<tr><td colspan="3" class="empty">Нет пользователей</td></tr>'}
      </tbody></table></div></div>`;
    document.getElementById('refresh')?.addEventListener('click', renderDashboard);
    document.getElementById('dashBackupRefresh')?.addEventListener('click', renderDashboard);
    document.getElementById('dashModOpen')?.addEventListener('click', ()=>{
      moderationState.tab = 'metrics';
      renderPage('moderation');
    });
    document.getElementById('dashBackupNow')?.addEventListener('click', async ()=>{
      const out=document.getElementById('dashBackupOut'); if(out) out.textContent='Создаю бэкап...';
      try{ const r=await apiFetch('/api/backup',{method:'POST',headers:{'Content-Type':'application/json'},body:'{}'}); if(out) out.textContent='Готово: '+(r.backup?.name||r.name||'ok'); renderDashboard(); }
      catch(e){ if(out) out.textContent='Ошибка: '+(e.message||e); }
    });
    document.querySelectorAll('[data-range]').forEach(btn=>btn.addEventListener('click', ()=>{
      metricsRange = btn.getAttribute('data-range') || '1h';
      renderDashboard();
    }));
    if(statusPromise){
      statusPromise.then(st=>{
        if(!st || currentPage!=='dashboard') return;
        const box=document.getElementById('monitorBox');
        if(!box) return;
        box.innerHTML=monitorBlock(d, sys, st);
        const hs=document.getElementById('hdrStatus');
        if(hs){ const on=!!st.ok; hs.textContent=on?'online':'offline'; hs.className='pill '+(on?'pillGreen':'pillRed'); }
      }).catch(()=>{});
    }
  }

  let usersState = { q:'', status:'all', sort:'jid', dir:'asc', page:1, limit:50, selected:{} };

  function genPassword(len=18){
    const chars='ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#$%_-';
    const a = new Uint32Array(len);
    (window.crypto||window.msCrypto).getRandomValues(a);
    return Array.from(a).map(n=>chars[n % chars.length]).join('');
  }
  async function copyText(text){
    try { await navigator.clipboard.writeText(text); return true; } catch(e) {
      const t=document.createElement('textarea'); t.value=text; t.style.position='fixed'; t.style.opacity='0'; document.body.appendChild(t); t.select();
      try { document.execCommand('copy'); return true; } catch(_) { return false; } finally { t.remove(); }
    }
  }
  function showModal(title, bodyHtml, actionsHtml=''){
    closeModal();
    const wrap=document.createElement('div');
    wrap.id='modalRoot';
    wrap.style.cssText='position:fixed;inset:0;background:rgba(0,0,0,.45);display:flex;align-items:center;justify-content:center;z-index:9999;padding:20px;';
    wrap.innerHTML=`<div class="panel" style="max-width:760px;width:100%;max-height:90vh;overflow:auto;padding:18px 18px 16px">
      <div style="display:flex;align-items:flex-start;justify-content:space-between;gap:12px;margin-bottom:12px">
        <div><h2 style="margin:0;font-size:20px">${esc(title)}</h2></div>
        <button class="btn btnSm" id="modalClose">Закрыть</button>
      </div>
      <div id="modalBody">${bodyHtml}</div>
      ${actionsHtml?`<div class="rowActions" style="margin-top:14px;justify-content:flex-end;flex-wrap:wrap">${actionsHtml}</div>`:''}
    </div>`;
    wrap.addEventListener('click', (e)=>{ if(e.target===wrap) closeModal(); });
    document.body.appendChild(wrap);
    wrap.querySelector('#modalClose')?.addEventListener('click', closeModal);
    return wrap;
  }
  function closeModal(){ document.getElementById('modalRoot')?.remove(); }

  async function openUserCard(localpart){
    showModal('Пользователь ' + localpart, '<div class="empty">Загрузка…</div>');
    let d;
    try { d = await apiFetch('/api/users/' + encodeURIComponent(localpart) + '/card'); }
    catch(e){ showModal('Пользователь ' + localpart, `<div class="empty">Ошибка: ${esc(e.message||e)}</div>`); return; }
    const u = d.user || {};
    const sessions = d.sessions || [];
    const rooms = d.rooms || [];
    const vcard = d.vcard || {};
    const roster = d.roster || [];
    const VC_LABELS = {FN:'Имя',NICKNAME:'Ник',BDAY:'Дата рождения',TITLE:'Должность',ROLE:'Роль',URL:'Сайт',EMAIL:'Email',ORG:'Организация',DESC:'О себе'};
    const vcardRows = Object.entries(vcard).filter(([k,v])=>v).map(([k,v])=>`<tr><th style="width:180px">${esc(VC_LABELS[k]||k)}</th><td>${esc(v)}</td></tr>`).join('');
    const last = d.lastActivity || {};
    const lastText = last.status === 'never' ? 'никогда' : (last.last || last.text || 'недоступно');
    const body = `
      <div class="cards" style="margin-bottom:12px">
        ${card('Сессии', sessions.length, u.online ? 'online' : 'offline')}
        ${card('MAM', d.mamCount||0, 'сообщений в архиве')}
        ${card('Offline', d.offlineCount||0, 'в очереди')}
      </div>
      <div class="tableWrap"><table><tbody>
        <tr><th style="width:180px">JID</th><td class="mono">${esc(u.jid||'')}</td></tr>
        <tr><th>Статус</th><td>${u.banned?pill('banned','pillAmber'):pill(u.role||'user','pillBlue')} ${u.online?pill('online','pillGreen'):pill('offline')}</td></tr>
        <tr><th>Последняя активность</th><td class="mono muted">${esc(String(lastText))}</td></tr>
        <tr><th>Комнаты (аффилиация)</th><td>${rooms.length ? rooms.map(r=>`<span class="pill pillPurple" style="margin:2px 4px 2px 0">${esc(r.name)}${r.affiliation?': '+esc(r.affiliation):''}</span>`).join('') : '<span class="muted">нет данных / не найдено</span>'}</td></tr>
        ${vcardRows}
      </tbody></table></div>
      <div style="margin-top:12px"><div class="muted" style="margin-bottom:6px">Активные сессии</div>
        <div class="tableWrap"><table><thead><tr><th>Ресурс</th><th>IP</th><th>Приоритет</th></tr></thead><tbody>
          ${sessions.length ? sessions.map(s=>`<tr><td class="mono">${esc((s.fullJid||'').split('/').slice(1).join('/')||'—')}</td><td class="mono muted">${esc(s.ip||'—')}</td><td>${esc(s.priority ?? '—')}</td></tr>`).join('') : '<tr><td colspan="3" class="empty">Нет активных сессий</td></tr>'}
        </tbody></table></div></div>
      <div style="margin-top:12px"><div class="muted" style="margin-bottom:6px">Контакты (roster): ${roster.length}</div>
        <div class="tableWrap"><table><thead><tr><th>JID</th><th>Ник</th><th>Подписка</th><th>Группы</th></tr></thead><tbody>
          ${roster.length ? roster.slice(0,50).map(r=>`<tr><td class="mono">${esc(r.jid)}</td><td>${esc(r.nick||'—')}</td><td>${esc(r.subscription||'—')}</td><td>${esc(r.groups||'—')}</td></tr>`).join('') : '<tr><td colspan="4" class="empty">Нет контактов</td></tr>'}
        </tbody></table></div></div>`;
    const actions = `
      <button class="btn" id="ucPass">Сменить пароль</button>
      <button class="btn" id="ucKick">Force logout</button>
      ${u.banned ? `<button class="btn" id="ucUnban">Разбан</button>` : `<button class="btn btnDanger" id="ucBan">Бан</button>`}
      <button class="btn btnDanger" id="ucDelete">Удалить</button>`;
    showModal('Пользователь ' + (u.localpart||localpart), body, actions);
    document.getElementById('ucPass')?.addEventListener('click', ()=>changeUserPassword(u.localpart||localpart));
    document.getElementById('ucKick')?.addEventListener('click', async()=>{
      if(!confirm('Сбросить все сессии пользователя '+(u.localpart||localpart)+'?')) return;
      await apiFetch('/api/users/'+encodeURIComponent(u.localpart||localpart)+'/kick',{method:'POST'});
      openUserCard(u.localpart||localpart); renderUsers();
    });
    document.getElementById('ucBan')?.addEventListener('click', async()=>{
      const reason=prompt('Причина бана','admin panel')||'admin panel';
      if(!confirm('Заблокировать '+(u.localpart||localpart)+'?')) return;
      await apiFetch('/api/users/'+encodeURIComponent(u.localpart||localpart)+'/ban',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({reason})});
      closeModal(); renderUsers();
    });
    document.getElementById('ucUnban')?.addEventListener('click', async()=>{
      await apiFetch('/api/users/'+encodeURIComponent(u.localpart||localpart)+'/unban',{method:'POST'});
      closeModal(); renderUsers();
    });
    document.getElementById('ucDelete')?.addEventListener('click', async()=>{
      const name=u.localpart||localpart;
      const typed=prompt('Удалить пользователя. Введите имя для подтверждения:', '');
      if(typed !== name) return;
      await apiFetch('/api/users/'+encodeURIComponent(name),{method:'DELETE'});
      closeModal(); renderUsers();
    });
  }

  async function changeUserPassword(localpart){
    const generated = genPassword();
    const password = prompt('Новый пароль для ' + localpart + ' (можно заменить сгенерированный):', generated);
    if(!password) return;
    await apiFetch('/api/users/'+encodeURIComponent(localpart)+'/password',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({password})});
    const copied = await copyText(password);
    alert('Пароль обновлён.' + (copied ? ' Новый пароль скопирован в буфер обмена.' : ''));
  }

  async function renderUsers(){
    if(!$content) return;
    if(window.__usersPrefillQuery){ usersState.q = window.__usersPrefillQuery; usersState.page=1; window.__usersPrefillQuery=''; }
    renderLoading('Пользователи');
    const params = new URLSearchParams({
      q: usersState.q, status: usersState.status, sort: usersState.sort, dir: usersState.dir,
      page: String(usersState.page), limit: String(usersState.limit)
    });
    let d;
    try { d = await apiFetch('/api/users?' + params.toString()); } catch(e){ pageError('Пользователи', e); return; }
    const rows = (d && d.items) || [];
    const counts = d.counts || {total:rows.length, online:0, offline:0, banned:0};
    const total = Number(d.total || 0);
    const from = total ? ((d.page-1)*d.limit + 1) : 0;
    const to = (d.page-1)*d.limit + rows.length;
    const exportQs = new URLSearchParams({q: usersState.q, status: usersState.status, sort: usersState.sort, dir: usersState.dir, format:'csv'});
    const allChecked = rows.length>0 && rows.every(r=>usersState.selected[r.localpart]);
    $content.innerHTML = `
      <div class="pageHead"><div><h1>Пользователи</h1><p>Аккаунты, presence, сессии, бан/разбан, пароль, force logout, экспорт.</p></div>
        <div class="rowActions"><a class="btn" href="/api/users?${exportQs.toString()}">Экспорт CSV</a><button class="btn btnPrimary" id="newUser">+ Пользователь</button></div></div>
      <div class="cards">
        ${card('Всего', counts.total||0, 'registered')}
        ${card('Online', counts.online||0, 'сессии активны')}
        ${card('Offline', counts.offline||0, 'нет активных сессий')}
        ${card('Banned', counts.banned||0, 'заблокированы')}
      </div>
      <div class="panel">
        <div class="toolbar">
          <input id="userQ" placeholder="Поиск по JID / имени" value="${esc(usersState.q)}"/>
          <select id="userStatus">
            <option value="all">Все</option>
            <option value="online">Online</option>
            <option value="offline">Offline</option>
            <option value="banned">Banned</option>
          </select>
          <select id="userSort">
            <option value="jid">Сортировка: JID</option>
            <option value="online">Сортировка: online</option>
            <option value="sessions">Сортировка: сессии</option>
            <option value="status">Сортировка: статус</option>
          </select>
          <select id="userDir">
            <option value="asc">По возрастанию</option>
            <option value="desc">По убыванию</option>
          </select>
          <button class="btn btnPrimary" id="usersApply">Применить</button>
          <button class="btn" id="usersReset">Сброс</button>
        </div>
        <div class="toolbar" id="bulkBar" style="display:${Object.keys(usersState.selected).length?'flex':'none'}">
          <span class="muted">Выбрано: <strong id="selCount">${Object.keys(usersState.selected).length}</strong></span>
          <button class="btn" data-bulk="kick">Force logout</button>
          <button class="btn" data-bulk="ban">Бан</button>
          <button class="btn" data-bulk="unban">Разбан</button>
          <button class="btn btnDanger" data-bulk="delete">Удалить</button>
          <button class="btn" id="clearSel">Снять выбор</button>
        </div>
        <div class="tableWrap"><table>
          <thead><tr>
            <th style="width:36px"><input type="checkbox" id="usersSelAll" ${allChecked?'checked':''}/></th>
            <th>Пользователь</th><th>JID</th><th>Presence</th><th>Сессии</th><th>Статус</th><th class="right">Действия</th>
          </tr></thead>
          <tbody id="userRows">
          ${rows.length?rows.map(u=>`<tr data-jid="${esc(u.localpart)}">
            <td><input type="checkbox" class="userSel" data-user="${esc(u.localpart)}" ${usersState.selected[u.localpart]?'checked':''}/></td>
            <td><div class="userCell"><div class="avatar">${esc((u.localpart||'?').slice(0,1).toUpperCase())}</div><strong><a href="#" data-open-user="${esc(u.localpart)}" style="color:inherit;text-decoration:none">${esc(u.localpart)}</a></strong></div></td>
            <td class="mono muted">${esc(u.jid)}</td>
            <td>${u.online?pill('online','pillGreen'):pill('offline')}</td>
            <td class="right">${esc(u.sessions||0)}</td>
            <td>${u.banned?pill('banned','pillAmber'):pill(u.role||'user','pillBlue')}</td>
            <td class="actions">
              <button class="btn btnSm" data-act="open">Карточка</button>
              <button class="btn btnSm" data-act="password">Пароль</button>
              ${u.banned?`<button class="btn btnSm" data-act="unban">Разбан</button>`:`<button class="btn btnSm btnDanger" data-act="ban">Бан</button>`}
              <button class="btn btnSm btnDanger" data-act="delete">Удалить</button>
            </td></tr>`).join(''):'<tr><td colspan="7" class="empty">Пользователи не найдены</td></tr>'}
          </tbody></table></div>
        <div class="tableFooter"><span>Показано ${from}–${to} из ${total}</span>
          <div class="pagination">
            <button id="usersPrev" ${d.page<=1?'disabled':''}>‹</button>
            <span class="muted" style="padding:0 8px">${d.page||1} / ${d.pages||1}</span>
            <button id="usersNext" ${d.page>=d.pages?'disabled':''}>›</button>
          </div></div>
      </div>`;
    const statusSel=document.getElementById('userStatus'); if(statusSel) statusSel.value=usersState.status;
    const sortSel=document.getElementById('userSort'); if(sortSel) sortSel.value=usersState.sort;
    const dirSel=document.getElementById('userDir'); if(dirSel) dirSel.value=usersState.dir;
    const apply=()=>{ usersState.q=(document.getElementById('userQ')?.value||'').trim(); usersState.status=document.getElementById('userStatus')?.value||'all'; usersState.sort=document.getElementById('userSort')?.value||'jid'; usersState.dir=document.getElementById('userDir')?.value||'asc'; usersState.page=1; renderUsers(); };
    document.getElementById('usersApply')?.addEventListener('click', apply);
    document.getElementById('userQ')?.addEventListener('keydown', e=>{ if(e.key==='Enter'){ e.preventDefault(); apply(); } });
    // Live search (like bans/rooms filters): debounce 400ms, then re-render
    // from the server. renderUsers() replaces the whole page body, so put
    // the caret back into the search box afterwards or typing would stop.
    let userQTimer=null;
    document.getElementById('userQ')?.addEventListener('input', e=>{
      const value=e.target.value;
      if(userQTimer) clearTimeout(userQTimer);
      userQTimer=setTimeout(()=>{
        usersState.q=value.trim(); usersState.page=1;
        window.__refocusUserQ=true;
        renderUsers();
      },400);
    });
    if(window.__refocusUserQ){
      window.__refocusUserQ=false;
      const qInput=document.getElementById('userQ');
      if(qInput){ qInput.focus(); try{ qInput.setSelectionRange(qInput.value.length,qInput.value.length); }catch(_){} }
    }
    document.getElementById('usersReset')?.addEventListener('click', ()=>{ usersState={q:'',status:'all',sort:'jid',dir:'asc',page:1,limit:usersState.limit,selected:usersState.selected}; renderUsers(); });
    document.getElementById('usersPrev')?.addEventListener('click', ()=>{ usersState.page=Math.max(1, usersState.page-1); renderUsers(); });
    document.getElementById('usersNext')?.addEventListener('click', ()=>{ usersState.page=usersState.page+1; renderUsers(); });
    document.getElementById('newUser')?.addEventListener('click', async()=>{
      const user=prompt('Имя пользователя (localpart)'); if(!user) return;
      const password=prompt('Пароль (оставьте пустым для автогенерации)', genPassword());
      if(!password) return;
      await apiFetch('/api/users',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({user,password})});
      await copyText(password);
      alert('Пользователь создан. Пароль скопирован в буфер обмена.');
      renderUsers();
    });

    const updateBulkBar=()=>{ const n=Object.keys(usersState.selected).length; const bar=document.getElementById('bulkBar'); if(bar) bar.style.display=n?'flex':'none'; const c=document.getElementById('selCount'); if(c) c.textContent=String(n); };
    document.getElementById('usersSelAll')?.addEventListener('change', (e)=>{
      rows.forEach(r=>{ if(e.target.checked) usersState.selected[r.localpart]=true; else delete usersState.selected[r.localpart]; });
      renderUsers();
    });
    document.querySelectorAll('.userSel').forEach(cb=>cb.addEventListener('change', ()=>{ const u=cb.dataset.user; if(!u) return; if(cb.checked) usersState.selected[u]=true; else delete usersState.selected[u]; updateBulkBar(); }));
    document.getElementById('clearSel')?.addEventListener('click', ()=>{ usersState.selected={}; renderUsers(); });
    document.querySelectorAll('[data-bulk]').forEach(btn=>btn.addEventListener('click', async()=>{
      const action=btn.dataset.bulk; const selected=Object.keys(usersState.selected);
      if(!selected.length) return;
      let reason='admin panel';
      if(action==='ban') reason=prompt('Причина бана для '+selected.length+' польз.', 'admin panel') || 'admin panel';
      const label={kick:'сбросить сессии',ban:'заблокировать',unban:'разблокировать',delete:'УДАЛИТЬ'}[action]||action;
      let ok=true;
      if(action==='delete'){
        const typed=prompt('Введите DELETE чтобы '+label+' '+selected.length+' пользователей:', '');
        ok = typed === 'DELETE';
      } else {
        ok = confirm('Подтвердите: '+label+' '+selected.length+' пользователей?');
      }
      if(!ok) return;
      const res = await apiFetch('/api/users/bulk',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({action,users:selected,reason})});
      usersState.selected={};
      const msg = `Готово: ${res.okCount||0}/${res.count||0}` + ((res.results||[]).some(r=>!r.ok) ? '\nОшибки: '+(res.results||[]).filter(r=>!r.ok).map(r=>r.user+': '+r.error).join(', ') : '');
      alert(msg);
      renderUsers();
    }));

    document.querySelectorAll('[data-open-user]').forEach(a=>a.addEventListener('click',(e)=>{ e.preventDefault(); openUserCard(a.dataset.openUser); }));
    document.querySelectorAll('#userRows [data-act]').forEach(b=>b.addEventListener('click', async()=>{
      const row=b.closest('tr'); const user=row?.dataset.jid; const act=b.dataset.act; if(!user||!act) return;
      if(act==='open'){ openUserCard(user); return; }
      if(act==='password'){ await changeUserPassword(user); return; }
      if(act==='ban'){ const reason=prompt('Причина бана','admin panel')||'admin panel'; if(!confirm('Заблокировать '+user+'?')) return; await apiFetch('/api/users/'+encodeURIComponent(user)+'/ban',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({reason})}); renderUsers(); return; }
      if(act==='unban'){ await apiFetch('/api/users/'+encodeURIComponent(user)+'/unban',{method:'POST'}); renderUsers(); return; }
      if(act==='delete'){ const typed=prompt('Удалить пользователя. Введите имя для подтверждения:',''); if(typed!==user) return; await apiFetch('/api/users/'+encodeURIComponent(user),{method:'DELETE'}); renderUsers(); }
    }));
  }

  async function renderBans(){
    if(!$content) return;
    renderLoading('Баны');
    let d;
    try { d = await apiFetch('/api/bans'); } catch(e){ pageError('Баны', e); return; }
    const items = (d && d.items) || [];
    const fmtDate = (v) => {
      if(!v) return '—';
      const dt = new Date(v);
      return isNaN(dt) ? String(v) : dt.toLocaleString('ru-RU');
    };
    $content.innerHTML = `
      <div class="pageHead"><div><h1>Баны</h1><p>Заблокированные аккаунты ejabberd: причина и дата.</p></div><div class="rowActions"><button class="btn" id="bansRefresh">Обновить</button></div></div>
      <div class="cards">${card('Заблокировано', d.total||0, 'аккаунтов')}</div>
      <div class="panel">
        <div class="toolbar"><input id="banFilter" placeholder="Фильтр по JID / причине"/></div>
        <div class="tableWrap"><table>
          <thead><tr><th>JID</th><th>Причина</th><th>Дата бана</th><th>Последняя активность</th><th class="right">Действия</th></tr></thead>
          <tbody id="banRows">
            ${items.length ? items.map(b=>`<tr data-jid="${esc(b.localpart||'')}" data-search="${esc(((b.jid||'')+' '+(b.reason||'')+' '+(b.lastReason||'')).toLowerCase())}">
              <td class="mono">${esc(b.jid||'')}</td>
              <td>${esc(b.reason||'—')}</td>
              <td class="muted">${esc(fmtDate(b.banDate))}</td>
              <td class="muted">${esc(fmtDate(b.lastDate))}${b.lastReason?`<div class="muted" style="font-size:12px">${esc(b.lastReason)}</div>`:''}</td>
              <td class="actions"><button class="btn btnSm" data-act="unban">Разбан</button><button class="btn btnSm" data-act="open">Карточка</button></td>
            </tr>`).join('') : '<tr><td colspan="5" class="empty">Нет заблокированных пользователей</td></tr>'}
          </tbody></table></div></div>`;
    document.getElementById('bansRefresh')?.addEventListener('click', renderBans);
    document.getElementById('banFilter')?.addEventListener('input', ()=>{
      const q=(document.getElementById('banFilter')?.value||'').toLowerCase().trim();
      document.querySelectorAll('#banRows tr[data-search]').forEach(r=>{ r.style.display = !q || (r.dataset.search||'').includes(q) ? '' : 'none'; });
    });
    document.querySelectorAll('#banRows [data-act]').forEach(btn=>btn.addEventListener('click', async()=>{
      const row=btn.closest('tr'); const user=row?.dataset.jid; const act=btn.dataset.act; if(!user) return;
      if(act==='open'){ openUserCard(user); return; }
      if(act==='unban'){
        if(!confirm('Разблокировать '+user+'?')) return;
        await apiFetch('/api/users/'+encodeURIComponent(user)+'/unban',{method:'POST'});
        renderBans();
      }
    }));
  }

  let reportsState = { status:'new', q:'', reportId:'' };
  async function updateReportsBadge(){
    const badge=document.getElementById('reportsBadge'); if(!badge || !authenticated) return;
    try {
      const d=await apiFetch('/api/reports?status=new&limit=1');
      const n=(d && d.counts && d.counts.new) || 0;
      badge.textContent=n?String(n):'';
      badge.style.display=n?'':'none';
    } catch(e) {}
  }

  async function renderReports(){
    if(!$content) return;
    try { const qs=new URLSearchParams(location.search); if(qs.get('report')) reportsState.reportId=qs.get('report'); } catch(e) {}
    renderLoading('Жалобы');
    const params=new URLSearchParams({status:reportsState.status,q:reportsState.q,limit:'200',offset:'0'});
    let d;
    try { d=await apiFetch('/api/reports?'+params.toString()); } catch(e){ pageError('Жалобы',e); return; }
    const items=(d&&d.items)||[]; const counts=(d&&d.counts)||{};
    const fmtDate=(v)=>{ if(!v) return '—'; const dt=new Date(v); return isNaN(dt)?String(v):dt.toLocaleString('ru-RU'); };
    const statusPill=(st)=> st==='new'?pill('новая','pillAmber'):st==='resolved'?pill('решена','pillGreen'):pill('отклонена');
    const reasonLabel=(r)=>esc(r.reasonLabel||r.reason||'Другое');
    $content.innerHTML=`
      <div class="pageHead"><div><h1>Жалобы</h1><p>Сообщения и аккаунты, на которые пожаловались пользователи. Отметьте результат проверки или заблокируйте нарушителя.</p></div><div class="rowActions"><button class="btn" id="reportsRefresh">Обновить</button></div></div>
      <div class="cards">
        ${card('Новые',counts.new||0,'ждут проверки')}
        ${card('Решено',counts.resolved||0,'жалоб')}
        ${card('Отклонено',counts.dismissed||0,'жалоб')}
        ${card('Всего',counts.total||0,'жалоб')}
      </div>
      <div class="panel">
        <div class="toolbar">
          <select id="reportStatus">
            <option value="new">Новые</option><option value="all">Все</option><option value="resolved">Решённые</option><option value="dismissed">Отклонённые</option>
          </select>
          <input id="reportQ" placeholder="Поиск: аккаунт, чат, причина, текст" value="${esc(reportsState.q)}"/>
          <button class="btn btnPrimary" id="reportsApply">Применить</button>
        </div>
        <div class="tableWrap"><table>
          <thead><tr><th>Дата</th><th>Причина</th><th>Жалоба на</th><th>Где</th><th>От кого</th><th>Сообщение / комментарий</th><th>Статус</th><th class="right">Действия</th></tr></thead>
          <tbody id="reportRows">
          ${items.length?items.map(r=>{
            const selected=reportsState.reportId && reportsState.reportId===r.id;
            const targetLocal=(r.targetJid||'').split('/')[0].split('@')[0];
            const roomLocal=(r.roomJid||'').split('/')[0].split('@')[0];
            const isRoomTarget=!r.roomJid || r.targetJid===r.roomJid;
            return `<tr id="report-${esc(r.id)}" data-report-id="${esc(r.id)}" data-target="${esc(r.targetJid||'')}" data-room="${esc(r.roomJid||'')}" ${selected?'style="background:rgba(255,176,60,.14)"':''}>
              <td class="muted">${esc(fmtDate(r.ts))}<div class="mono muted" style="font-size:11px">${esc(r.id)}</div></td>
              <td>${reasonLabel(r)}</td>
              <td class="mono">${esc(r.targetJid||'—')}</td>
              <td class="mono muted">${esc(r.roomJid||'Личный чат')}</td>
              <td class="mono muted">${esc(r.reporter||'—')}</td>
              <td style="max-width:360px">${r.preview?`<div>${esc(r.preview)}</div>`:''}${r.comment?`<div class="muted" style="margin-top:4px">${esc(r.comment)}</div>`:''}${(!r.preview&&!r.comment)?'<span class="muted">—</span>':''}</td>
              <td>${statusPill(r.status)}</td>
              <td class="actions">
                ${isRoomTarget&&roomLocal?`<button class="btn btnSm" data-act="room">Чат-комната</button>`:''}
                ${!isRoomTarget&&targetLocal?`<button class="btn btnSm" data-act="user">Пользователь</button>`:''}
                ${r.status==='new'?`<button class="btn btnSm" data-act="resolved">Решена</button><button class="btn btnSm" data-act="dismissed">Отклонить</button>${!isRoomTarget&&targetLocal?`<button class="btn btnSm btnDanger" data-act="ban">Заблокировать</button>`:''}`:`<button class="btn btnSm" data-act="new">Снова новая</button>`}
              </td></tr>`;
          }).join(''):'<tr><td colspan="8" class="empty">Жалоб нет</td></tr>'}
          </tbody></table></div></div>`;
    const sel=document.getElementById('reportStatus'); if(sel) sel.value=reportsState.status;
    const apply=()=>{ reportsState.status=document.getElementById('reportStatus')?.value||'new'; reportsState.q=(document.getElementById('reportQ')?.value||'').trim(); reportsState.reportId=''; renderReports(); };
    document.getElementById('reportsRefresh')?.addEventListener('click', renderReports);
    document.getElementById('reportsApply')?.addEventListener('click', apply);
    document.getElementById('reportQ')?.addEventListener('keydown', e=>{ if(e.key==='Enter'){ e.preventDefault(); apply(); } });
    document.querySelectorAll('#reportRows [data-act]').forEach(btn=>btn.addEventListener('click', async()=>{
      const row=btn.closest('tr'); const id=row?.dataset.reportId; const act=btn.dataset.act; if(!id||!act) return;
      const target=(row.dataset.target||'').split('/')[0]; const room=(row.dataset.room||'').split('/')[0];
      const targetLocal=target.split('@')[0]; const roomLocal=room.split('@')[0];
      try {
        if(act==='user'){ window.__usersPrefillQuery=targetLocal; renderPage('users'); return; }
        if(act==='room'){ window.__roomsPrefillQuery=roomLocal; renderPage('rooms'); return; }
        if(act==='ban'){
          if(!confirm('Заблокировать '+targetLocal+' и закрыть жалобу?')) return;
          await apiFetch('/api/users/'+encodeURIComponent(targetLocal)+'/ban',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({reason:'Жалоба '+id})});
          await apiFetch('/api/reports/'+encodeURIComponent(id)+'/status',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({status:'resolved'})});
        } else {
          await apiFetch('/api/reports/'+encodeURIComponent(id)+'/status',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({status:act})});
        }
        updateReportsBadge();
        renderReports();
      } catch(e){ alert('Не удалось выполнить действие: '+(e?.message||e)); }
    }));
    if(reportsState.reportId){ const __escId=(window.CSS&&CSS.escape)?CSS.escape(reportsState.reportId):String(reportsState.reportId).replace(/[^a-zA-Z0-9_-]/g,'-'); const el=document.getElementById('report-'+__escId); if(el) el.scrollIntoView({block:'center'}); }
  }

  async function renderBots(){
    if(!$content) return;
    renderLoading('Боты');
    let bots=[];
    try{ const d=await apiFetch('/api/bots'); bots=(d&&d.bots)||[]; }catch(e){ bots=[]; }
    $content.innerHTML=`
      <div class="pageHead"><div><h1>Боты</h1><p>Bot API-шлюз: https://panel.hydrachat.online/bot&lt;TOKEN&gt;/метод. Токен показывается один раз.</p></div><button class="btn btnPrimary" id="newBot">+ Бот</button></div>
      <div class="panel"><div class="tableWrap"><table>
        <thead><tr><th>Имя</th><th>JID</th><th>Владелец</th><th>Создан</th><th>Модерация</th><th>Webhook</th><th>Токен</th><th class="right">Действия</th></tr></thead>
        <tbody id="botRows">${bots.length?bots.map(b=>{const _mst=b.moderation_status||'approved'; return `<tr data-bot="${esc(b.name)}"><td><strong>${esc(b.name)}</strong></td><td class="mono muted">${esc(b.jid||'')}</td><td>${esc(b.owner||'')}</td><td>${esc((b.created||'').slice(0,10))}</td><td>${modStatusPill(_mst)}${b.public?pill('public','pillGreen'):''}</td><td class="mono muted">${b.webhook_url?esc(b.webhook_url):pill('нет')}</td><td>${b.has_token?pill('есть','muted'):pill('нет','danger')}</td><td class="actions"><button class="btn btnSm" data-act="token">Токен</button> <button class="btn btnSm" data-act="webhook">Webhook</button> <button class="btn btnSm btnDanger" data-act="delete">Удалить</button></td></tr>`;}).join(''):'<tr><td colspan="8" class="empty">Нет ботов</td></tr>'}</tbody>
      </table></div></div>`;
    const nb=document.getElementById('newBot');
    if(nb) nb.addEventListener('click', async()=>{
      const name=prompt('Имя бота (латиница строчная, 3-30 символов, напр. echo_bot)'); if(!name) return;
      const owner=prompt('Владелец (JID)','alice@localhost')||'alice@localhost';
      const r=await apiFetch('/api/bots',{method:'POST',body:JSON.stringify({name:name.trim().toLowerCase(),owner:owner.trim().toLowerCase()})});
      if(r&&r.token) prompt('Токен бота — сохраните, больше не покажется:', r.token);
      renderBots();
    });
    document.querySelectorAll('#botRows [data-act]').forEach(b=>b.addEventListener('click', async()=>{
      const row=b.closest('tr'); const name=row&&row.dataset.bot; const act=b.dataset.act;
      if(!name||!act) return;
      const base='/api/bots/'+encodeURIComponent(name);
      if(act==='token'){ const r=await apiFetch(base+'/token',{method:'POST'}); if(r&&r.token) prompt('Новый токен бота — сохраните:', r.token); return; }
      if(act==='webhook'){
        const url=prompt('Webhook URL (пусто — очистить webhook)'); if(url===null) return;
        if(!url){ await apiFetch(base+'/webhook',{method:'DELETE'}); renderBots(); return; }
        const secret=prompt('Webhook secret (необязательно)')||'';
        await apiFetch(base+'/webhook',{method:'POST',body:JSON.stringify({url:url.trim(),secret:secret.trim()})});
        renderBots(); return;
      }
      if(act==='delete'){ if(!confirm('Удалить бота '+name+'? Токен перестанет работать.')) return; await apiFetch(base,{method:'DELETE'}); renderBots(); }
    }));
  }

  // --- Модерация ботов BotFather ---------------------------------------------
  // Новые боты создаются со статусом pending и не видны в публичном каталоге,
  // пока модератор не одобрит запись (или не отклонит с причиной).
  let botModState = { status:'pending', q:'' };
  async function updateBotsModBadge(){
    const badge = document.getElementById('botsModBadge'); if(!badge || !authenticated) return;
    try {
      const d = await apiFetch('/api/v1/botfather/admin/queue?status=pending&limit=1');
      const n = (d && d.total) || 0;
      badge.textContent = n ? String(n) : '';
      badge.style.display = n ? '' : 'none';
    } catch(e) {}
  }
  async function renderBotsModeration(){
    if(!$content) return;
    renderLoading('Модерация ботов');
    const params = new URLSearchParams({ status: botModState.status || 'pending', limit:'200', offset:'0' });
    if(botModState.q) params.set('q', botModState.q);
    let d;
    try { d = await apiFetch('/api/v1/botfather/admin/queue?' + params.toString()); }
    catch(e){ pageError('Модерация ботов', e); return; }
    const rows = (d && d.entries) || []; const counts = (d && d.counts) || {};
    const statuses = [['pending','На модерации'],['approved','Одобренные'],['rejected','Отклонённые'],['all','Все']];
    const body = rows.length ? rows.map(b=>{
      const st = b.moderation_status || 'approved';
      const actions = st === 'pending'
        ? `<button class="btn btnSm btnPrimary" data-bmact="approve" data-bname="${esc(b.name)}">Одобрить</button>
           <button class="btn btnSm" data-bmact="reject" data-bname="${esc(b.name)}">Отклонить</button>`
        : (st === 'approved'
          ? `<button class="btn btnSm" data-bmact="reject" data-bname="${esc(b.name)}">Снять с публикации</button>`
          : '');
      return `<tr>
        <td><strong>${esc(b.name)}</strong><div class="muted" style="font-size:11px">${esc(b.description||'')}</div></td>
        <td class="mono muted">${esc(b.owner||'—')}</td>
        <td class="muted">${esc(String(b.created||'').slice(0,19).replace('T',' '))}</td>
        <td>${b.public?pill('публичный','pillGreen'):pill('приватный')}</td>
        <td>${modStatusPill(st)}${b.moderation_note?`<div class="muted" style="font-size:11px">${esc(b.moderation_note)}</div>`:''}</td>
        <td class="actions">${actions}<a class="btn btnSm" href="${esc(b.profile_url||'#')}" target="_blank" rel="noopener noreferrer">Профиль</a></td>
      </tr>`;
    }).join('') : '<tr><td colspan="6" class="empty">Нет ботов</td></tr>';
    $content.innerHTML = `
      <div class="pageHead"><div><h1>Модерация ботов</h1><p>Новые боты BotFather ждут одобрения. После одобрения владелец может включить публикацию в каталоге.</p></div><div class="rowActions"><button class="btn" id="bmRefresh">Обновить</button></div></div>
      <div class="cards">
        ${card('Ждут решения', counts.pending||0, 'pending')}
        ${card('Одобрены', counts.approved||0, 'approved')}
        ${card('Отклонены', counts.rejected||0, 'rejected')}
        ${card('Всего ботов', (counts.pending||0)+(counts.approved||0)+(counts.rejected||0), 'в реестре')}
      </div>
      <div class="panel" style="padding:0">
        <div class="toolbar">
          <select id="bmStatus">${statuses.map(([v,l])=>`<option value="${v}" ${botModState.status===v?'selected':''}>${esc(l)}</option>`).join('')}</select>
          <input id="bmQ" placeholder="Поиск: имя / владелец / описание" value="${esc(botModState.q)}"/>
          <button class="btn btnPrimary" id="bmApply">Применить</button>
        </div>
        <div class="tableWrap"><table>
          <thead><tr><th>Бот</th><th>Владелец</th><th>Создан</th><th>Видимость</th><th>Модерация</th><th class="right">Действия</th></tr></thead>
          <tbody>${body}</tbody></table></div>
        <div class="tableFooter"><span class="muted">Показано: ${rows.length} · всего: ${(d&&d.total)||0}</span></div>
      </div>`;
    const apply = ()=>{
      botModState.status = document.getElementById('bmStatus')?.value || 'pending';
      botModState.q = (document.getElementById('bmQ')?.value || '').trim();
      renderBotsModeration();
    };
    document.getElementById('bmRefresh')?.addEventListener('click', renderBotsModeration);
    document.getElementById('bmApply')?.addEventListener('click', apply);
    document.getElementById('bmStatus')?.addEventListener('change', apply);
    document.getElementById('bmQ')?.addEventListener('keydown', e=>{ if(e.key==='Enter'){ e.preventDefault(); apply(); } });
    $content.querySelectorAll('[data-bmact]').forEach(btn=>btn.addEventListener('click', async()=>{
      const name = btn.dataset.bname; const act = btn.dataset.bmact; if(!name||!act) return;
      let note = '';
      if(act==='reject'){
        note = prompt('Причина отклонения/снятия бота @'+name+' (обязательно)');
        if(note===null) return;
        note = note.trim();
        if(!note){ alert('Причина обязательна'); return; }
      } else {
        const n = prompt('Комментарий (необязательно)', '');
        if(n===null) return;
        note = n.trim();
      }
      try {
        await apiFetch('/api/v1/botfather/admin/bots/'+encodeURIComponent(name)+'/'+act, {method:'POST', body:JSON.stringify({note})});
        updateBotsModBadge();
        renderBotsModeration();
      } catch(e){ alert('Ошибка: '+(e?.message||e)); }
    }));
  }

  // --- Модерация каталога мини-приложений (фаза P2) --------------------------
  // Раздел опирается на admin-роуты P1:
  //   GET  /api/v1/catalog/admin/queue[/{id}]   — заявки + отзывы (пре-модерация)
  //   GET  /api/v1/catalog/admin/items          — элементы во всех статусах
  //   GET  /api/v1/catalog/admin/appeals        — апелляции авторов
  //   GET  /api/v1/catalog/admin/log            — журнал действий модератора
  // Действия (approve/reject/status/feature/resolve) — POST-роуты c CSRF.
  let moderationState = { tab:'queue', kind:'', q:'', queueStatus:'pending', itemsStatus:'all', appealStatus:'open' };

  // Единый перевод статусов конвейера (item/submission/comment/appeal) в пилюлю.
  function modStatusPill(st){
    st = String(st||'');
    const kind = { draft:'', pending:'pillAmber', published:'pillGreen', rejected:'pillAmber',
                   moderation:'pillAmber', hidden:'', approved:'pillGreen', withdrawn:'',
                   open:'pillAmber', accepted:'pillGreen', declined:'' }[st] || '';
    const label = { draft:'черновик', pending:'на модерации', published:'опубликовано',
                    rejected:'отклонено', moderation:'на проверке', hidden:'скрыто',
                    approved:'одобрено', withdrawn:'отозвано', open:'открыта',
                    accepted:'принята', declined:'отклонена', comment:'отзыв',
                    submission:'заявка', appeal:'апелляция', new:'новая' }[st] || st || '—';
    return pill(label, kind);
  }
  function modKindPill(kind){
    const map = { submission:'заявка', comment:'отзыв', appeal:'апелляция' };
    return pill(map[kind] || kind || '—', kind==='appeal' ? 'pillPurple' : (kind==='comment' ? 'pillBlue' : ''));
  }
  function fmtDateTime(v){
    if(!v) return '—';
    const dt = new Date(v);
    return isNaN(dt) ? String(v) : dt.toLocaleString('ru-RU');
  }

  // Бейдж в меню: сколько всего ждёт внимания (заявки/отзывы + открытые апелляции).
  async function updateModerationBadge(){
    const badge = document.getElementById('moderationBadge'); if(!badge || !authenticated) return;
    try {
      const q = await apiFetch('/api/v1/catalog/admin/queue?status=pending&limit=1');
      const a = await apiFetch('/api/v1/catalog/admin/appeals?status=open&limit=1');
      const n = ((q && q.total) || 0) + ((a && a.total) || 0);
      badge.textContent = n ? String(n) : '';
      badge.style.display = n ? '' : 'none';
    } catch(e) {}
  }

  async function renderModeration(){
    if(!$content) return;
    renderLoading('Модерация');
    const tab = moderationState.tab;
    const tabs = [['queue','Очередь'],['items','Элементы'],['appeals','Апелляции'],['metrics','Метрики'],['log','Журнал']];
    let body = '';
    try {
      if(tab==='items') body = await moderationItemsHtml();
      else if(tab==='appeals') body = await moderationAppealsHtml();
      else if(tab==='metrics') body = await moderationMetricsHtml();
      else if(tab==='log') body = await moderationLogHtml();
      else body = await moderationQueueHtml();
    } catch(e){ pageError('Модерация', e); return; }
    $content.innerHTML = `
      <div class="pageHead"><div><h1>Модерация приложений</h1><p>Публикация мини-приложений: очередь заявок, отзывы, элементы каталога, апелляции и журнал действий.</p></div><div class="rowActions"><button class="btn" id="modRefresh">Обновить</button></div></div>
      <div class="panel" style="padding:0">
        <div class="tabs" id="modTabs">${tabs.map(([k,l])=>`<button data-mtab="${k}" class="${tab===k?'active':''}">${esc(l)}</button>`).join('')}</div>
        ${body}
      </div>`;
    document.getElementById('modRefresh')?.addEventListener('click', renderModeration);
    document.querySelectorAll('#modTabs [data-mtab]').forEach(b=>b.addEventListener('click', ()=>{ moderationState.tab = b.dataset.mtab; renderModeration(); }));
    wireModerationActions();
  }

  async function moderationQueueHtml(){
    const params = new URLSearchParams({ status: moderationState.queueStatus || 'pending', limit:'100', offset:'0' });
    if(moderationState.kind) params.set('kind', moderationState.kind);
    if(moderationState.q) params.set('q', moderationState.q);
    const d = await apiFetch('/api/v1/catalog/admin/queue?' + params.toString());
    const rows = (d && d.entries) || []; const counts = (d && d.counts) || {};
    const queueStatuses = [['pending','На модерации'],['approved','Одобренные'],['rejected','Отклонённые'],['all','Все статусы']];
    const head = `<div class="toolbar">
        <select id="modQueueStatus">${queueStatuses.map(([v,l])=>`<option value="${v}" ${moderationState.queueStatus===v?'selected':''}>${esc(l)}</option>`).join('')}</select>
        <select id="modQueueKind">
          <option value="">Все типы</option>
          <option value="submission" ${moderationState.kind==='submission'?'selected':''}>Заявки</option>
          <option value="comment" ${moderationState.kind==='comment'?'selected':''}>Отзывы</option>
          <option value="appeal" ${moderationState.kind==='appeal'?'selected':''}>Апелляции</option>
        </select>
        <input id="modQueueQ" placeholder="Поиск: заголовок / автор" value="${esc(moderationState.q)}"/>
        <button class="btn btnPrimary" id="modQueueApply">Применить</button>
      </div>`;
    const body = rows.length ? rows.map(e=>{
      const isComment = e.kind === 'comment';
      const details = e.kind==='appeal' ? 'Апелляция' : (e.url ? esc(e.url) : '');
      const openBtn = `<button class="btn btnSm" data-mact="open" data-mid="${esc(e.id)}">Подробнее</button>`;
      const appBtn = e.kind === 'submission' ? modOpenApp(e.review_url, 'Открыть') : '';
      const modActions = e.status==='pending' || e.status==='open'
        ? `<button class="btn btnSm btnPrimary" data-mact="approve" data-mkind="${esc(e.kind)}" data-mid="${esc(e.id)}">Одобрить</button>
          <button class="btn btnSm" data-mact="reject" data-mkind="${esc(e.kind)}" data-mid="${esc(e.id)}">Отклонить</button>`
        : '';
      return `<tr>
        <td>${modKindPill(e.kind)}</td>
        <td style="max-width:380px"><strong>${esc(e.title||'—')}</strong>
          ${details?`<div class="muted" style="font-size:11px;word-break:break-all">${details}</div>`:''}
          ${isComment?`<div class="muted mono" style="font-size:11px">${esc(e.item_id||'')}</div>`:''}</td>
        <td class="mono muted">${esc(e.owner||e.user_id||'—')}</td>
        <td class="mono muted">${esc(e.item_id||'—')}</td>
        <td class="muted">${esc(fmtDateTime(e.created_at))}</td>
        <td>${modStatusPill(e.status)}</td>
        <td class="actions">${openBtn} ${appBtn} ${modActions}</td>
      </tr>`;
    }).join('') : '<tr><td colspan="7" class="empty">В очереди пусто</td></tr>';
    const countsLine = `Заявки: ${counts.submission||0} · Отзывы: ${counts.comment||0} · Апелляции: ${counts.appeal||0} · Всего: ${(d&&d.total)||0}`;
    return `${head}<div class="tableWrap"><table>
        <thead><tr><th>Тип</th><th>Заголовок</th><th>Автор</th><th>Элемент</th><th>Дата</th><th>Статус</th><th class="right">Действия</th></tr></thead>
        <tbody>${body}</tbody></table></div>
      <div class="tableFooter"><span class="muted">${esc(countsLine)}</span></div>`;
  }

  async function moderationItemsHtml(){
    const params = new URLSearchParams({ limit:'200', offset:'0' });
    if(moderationState.itemsStatus && moderationState.itemsStatus!=='all') params.set('status', moderationState.itemsStatus);
    if(moderationState.q) params.set('q', moderationState.q);
    const d = await apiFetch('/api/v1/catalog/admin/items?' + params.toString());
    const rows = (d && d.items) || []; const counts = (d && d.counts) || {};
    const statuses = [['all','Все'],['draft','Черновики'],['pending','На модерации'],['published','Опубликованные'],['rejected','Отклонённые'],['moderation','На проверке'],['hidden','Скрытые']];
    const head = `<div class="toolbar">
        <select id="modItemsStatus">${statuses.map(([v,l])=>`<option value="${v}" ${moderationState.itemsStatus===v?'selected':''}>${esc(l)}</option>`).join('')}</select>
        <input id="modItemsQ" placeholder="Поиск: название / владелец" value="${esc(moderationState.q)}"/>
        <button class="btn btnPrimary" id="modItemsApply">Применить</button>
      </div>`;
    const body = rows.length ? rows.map(it=>{
      const id = it.id;
      const feat = !!it.is_featured, rec = !!it.is_recommended;
      const statusBtns = [];
      if(it.status!=='published') statusBtns.push(`<button class="btn btnSm" data-mact="item-status" data-mid="${esc(id)}" data-mstatus="published">Опубликовать</button>`);
      if(it.status!=='hidden') statusBtns.push(`<button class="btn btnSm" data-mact="item-status" data-mid="${esc(id)}" data-mstatus="hidden">Скрыть</button>`);
      if(it.status!=='moderation') statusBtns.push(`<button class="btn btnSm" data-mact="item-status" data-mid="${esc(id)}" data-mstatus="moderation">На проверку</button>`);
      return `<tr>
        <td><strong>${esc(it.title||'—')}</strong><div class="muted mono" style="font-size:11px">${esc(id)}${it.short_name?' · /'+esc(it.short_name):''}</div></td>
        <td class="muted">${esc(it.type||'miniapp')}</td>
        <td class="mono muted">${esc(it.owner||'—')}</td>
        <td class="muted">${esc(it.category||'—')}</td>
        <td>${modStatusPill(it.status)}</td>
        <td>${feat?pill('featured','pillPurple'):''} ${rec?pill('recommended','pillBlue'):''}</td>
        <td class="muted">${esc((it.updated_at||'').slice(0,10)||'—')}</td>
        <td class="actions">
          <button class="btn btnSm" data-mact="open-item" data-mid="${esc(id)}">Подробнее</button>
          ${statusBtns.join(' ')}
          <button class="btn btnSm" data-mact="feature" data-mid="${esc(id)}" data-mflag="is_featured" data-mval="${feat?'0':'1'}">${feat?'− featured':'+ featured'}</button>
          <button class="btn btnSm" data-mact="feature" data-mid="${esc(id)}" data-mflag="is_recommended" data-mval="${rec?'0':'1'}">${rec?'− rec':'+ rec'}</button>
        </td>
      </tr>`;
    }).join('') : '<tr><td colspan="8" class="empty">Нет элементов</td></tr>';
    const countsLine = Object.keys(counts).sort().map(k=>`${k}: ${counts[k]}`).join(' · ') || 'нет данных';
    return `${head}<div class="tableWrap"><table>
        <thead><tr><th>Название</th><th>Тип</th><th>Владелец</th><th>Категория</th><th>Статус</th><th>Флаги</th><th>Обновлён</th><th class="right">Действия</th></tr></thead>
        <tbody>${body}</tbody></table></div>
      <div class="tableFooter"><span class="muted">${esc(countsLine)}</span><span class="muted">Всего: ${(d&&d.total)||0}</span></div>`;
  }

  async function moderationAppealsHtml(){
    const params = new URLSearchParams({ limit:'100', offset:'0' });
    if(moderationState.appealStatus && moderationState.appealStatus!=='all') params.set('status', moderationState.appealStatus);
    const d = await apiFetch('/api/v1/catalog/admin/appeals?' + params.toString());
    const rows = (d && d.appeals) || []; const counts = (d && d.counts) || {};
    const statuses = [['open','Открытые'],['accepted','Принятые'],['declined','Отклонённые'],['all','Все']];
    const head = `<div class="toolbar">
        <select id="modAppealsStatus">${statuses.map(([v,l])=>`<option value="${v}" ${moderationState.appealStatus===v?'selected':''}>${esc(l)}</option>`).join('')}</select>
      </div>`;
    const body = rows.length ? rows.map(ap=>{
      const detailBtn = `<button class="btn btnSm" data-mact="open" data-mid="${esc(ap.id)}">Подробнее</button>`;
      const actions = ap.status==='open'
        ? `${detailBtn}
           <button class="btn btnSm btnPrimary" data-mact="appeal" data-mid="${esc(ap.id)}" data-mdecision="accepted">Принять</button>
           <button class="btn btnSm" data-mact="appeal" data-mid="${esc(ap.id)}" data-mdecision="declined">Отклонить</button>`
        : `${detailBtn} <span class="muted">${esc(ap.resolver?('обработал '+ap.resolver):'—')}</span>`;
      return `<tr>
        <td class="muted">${esc(fmtDateTime(ap.created_at))}</td>
        <td class="mono muted">${esc(ap.item_id||'—')}</td>
        <td class="mono muted">${esc(ap.owner||'—')}</td>
        <td style="max-width:420px">${esc(ap.text||'')}${ap.resolution_note?`<div class="muted">итог: ${esc(ap.resolution_note)}</div>`:''}</td>
        <td>${modStatusPill(ap.status)}</td>
        <td class="actions">${actions}</td>
      </tr>`;
    }).join('') : '<tr><td colspan="6" class="empty">Апелляций нет</td></tr>';
    return `${head}<div class="tableWrap"><table>
        <thead><tr><th>Дата</th><th>Элемент</th><th>Автор</th><th>Текст</th><th>Статус</th><th class="right">Действия</th></tr></thead>
        <tbody>${body}</tbody></table></div>
      <div class="tableFooter"><span class="muted">Открытые: ${counts.open||0} · Всего: ${(d&&d.total)||0}</span></div>`;
  }

  function fmtDurationSec(sec){
    if(sec===null || sec===undefined || sec==='') return '—';
    sec = Number(sec);
    if(!isFinite(sec) || sec < 0) return '—';
    if(sec < 60) return Math.round(sec) + ' с';
    const m = Math.floor(sec/60);
    if(m < 60) return m + ' мин';
    const h = Math.floor(m/60); const rm = m%60;
    if(h < 48) return h + ' ч ' + rm + ' мин';
    const d = Math.floor(h/24); const rh = h%24;
    return d + ' д ' + rh + ' ч';
  }

  async function moderationMetricsHtml(){
    const m = await apiFetch('/api/v1/catalog/admin/metrics');
    const s = m.submissions || {}; const byS = s.by_status || {};
    const it = m.items || {}; const byI = it.by_status || {};
    const ap = m.appeals || {}; const byA = ap.by_status || {};
    const cm = m.comments || {}; const byC = cm.by_status || {};
    const rate = (s.reject_rate_pct===null || s.reject_rate_pct===undefined) ? '—' : (s.reject_rate_pct + '%');
    const cards = `
      <div class="cards" style="padding:12px 12px 0">
        ${card('Заявок всего', s.total||0, 'черновики: '+(byS.draft||0)+' · на модерации: '+(byS.pending||0))}
        ${card('Одобрено / отклонено', (s.approved||0)+' / '+(s.rejected||0), 'доля отказов: '+rate)}
        ${card('Среднее время ревью', fmtDurationSec(s.avg_review_sec), 'медиана: '+fmtDurationSec(s.median_review_sec))}
        ${card('Очередь сейчас', m.queue_pending||0, 'заявки: '+(byS.pending||0)+' · отзывы: '+(byC.pending||0)+' · апелляции: '+(byA.open||0))}
      </div>`;
    const statusRows = (obj, map) => Object.keys(map).map(k=>`<tr><td>${esc(map[k])}</td><td class="mono">${esc(String((obj||{})[k]||0))}</td></tr>`).join('') || '<tr><td colspan="2" class="empty">нет данных</td></tr>';
    const subMap = {pending:'На модерации',approved:'Одобрено',rejected:'Отклонено',withdrawn:'Отозвано',draft:'Черновик'};
    const itemMap = {published:'Опубликовано',pending:'На модерации',draft:'Черновик',rejected:'Отклонено',hidden:'Скрыто',moderation:'На проверке'};
    const appealMap = {open:'Открыта',accepted:'Принята',declined:'Отклонена'};
    const commentMap = {pending:'На модерации',published:'Опубликовано',rejected:'Отклонено'};
    const recent = (m.recent||[]).length ? (m.recent||[]).map(e=>`<tr>
        <td class="muted">${esc(fmtDateTime(e.ts))}</td>
        <td class="mono">${esc(e.actor||'—')}</td>
        <td>${esc(e.action||'')}</td>
        <td class="mono muted">${esc(e.item_id||'—')}</td>
        <td style="max-width:340px">${esc(e.note||'')}</td>
      </tr>`).join('') : '<tr><td colspan="5" class="empty">Пока нет действий</td></tr>';
    return `${cards}
      <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(260px,1fr));gap:12px;padding:12px">
        <div class="panel" style="padding:0"><div class="panelHead"><h3>Заявки</h3></div><div class="tableWrap"><table><thead><tr><th>Статус</th><th>Кол-во</th></tr></thead><tbody>${statusRows(byS,subMap)}</tbody></table></div></div>
        <div class="panel" style="padding:0"><div class="panelHead"><h3>Элементы каталога</h3></div><div class="tableWrap"><table><thead><tr><th>Статус</th><th>Кол-во</th></tr></thead><tbody>${statusRows(byI,itemMap)}</tbody></table></div></div>
        <div class="panel" style="padding:0"><div class="panelHead"><h3>Апелляции</h3></div><div class="tableWrap"><table><thead><tr><th>Статус</th><th>Кол-во</th></tr></thead><tbody>${statusRows(byA,appealMap)}</tbody></table></div></div>
        <div class="panel" style="padding:0"><div class="panelHead"><h3>Отзывы</h3></div><div class="tableWrap"><table><thead><tr><th>Статус</th><th>Кол-во</th></tr></thead><tbody>${statusRows(byC,commentMap)}</tbody></table></div></div>
      </div>
      <div class="panel" style="margin:0 12px 12px;padding:0">
        <div class="panelHead"><h3>Последние действия модерации</h3></div>
        <div class="tableWrap"><table>
          <thead><tr><th>Время</th><th>Кто</th><th>Действие</th><th>Элемент</th><th>Комментарий</th></tr></thead>
          <tbody>${recent}</tbody>
        </table></div>
      </div>`;
  }

  async function moderationLogHtml(){
    const d = await apiFetch('/api/v1/catalog/admin/log?limit=200&offset=0');
    const rows = (d && d.entries) || [];
    const body = rows.length ? rows.map(e=>`<tr>
        <td class="muted">${esc(fmtDateTime(e.ts))}</td>
        <td class="mono">${esc(e.actor||'—')}</td>
        <td>${esc(e.action||'')}</td>
        <td class="mono muted">${esc(e.item_id||'—')}</td>
        <td class="mono muted">${esc(e.submission_id||e.appeal_id||e.comment_id||'—')}</td>
        <td style="max-width:340px">${esc(e.note||'')}</td>
      </tr>`).join('') : '<tr><td colspan="6" class="empty">Журнал пуст</td></tr>';
    return `<div class="tableWrap"><table>
        <thead><tr><th>Время</th><th>Кто</th><th>Действие</th><th>Элемент</th><th>Заявка/апелляция</th><th>Комментарий</th></tr></thead>
        <tbody>${body}</tbody></table></div>
      <div class="tableFooter"><span class="muted">Всего записей: ${(d&&d.total)||0}</span></div>`;
  }

  // Карточка записи очереди: модератор видит URL, описание, скриншоты,
  // историю ревью и причину отклонения, не заглядывая в JSON-файлы.
  function modDetailRow(label, valueHtml){
    return `<tr><th style="width:170px;text-align:left;color:var(--muted);font-weight:600;vertical-align:top">${esc(label)}</th><td>${valueHtml||'—'}</td></tr>`;
  }
  function modLink(url, label){
    const href = String(url||'').trim();
    if(!href) return '—';
    if(!/^https?:\/\//i.test(href)) return esc(href);
    return `<a href="${esc(href)}" target="_blank" rel="noopener noreferrer" style="color:#9ecbff;word-break:break-all">${esc(label||href)}</a>`;
  }
  function modOpenApp(url, label){
    const href = String(url||'').trim();
    if(!/^https?:\/\//i.test(href)) return '';
    return `<a class="btn btnSm btnPrimary" href="${esc(href)}" target="_blank" rel="noopener noreferrer">${esc(label||'Открыть приложение')}</a>`;
  }
  function modPreviewHtml(p){
    const v = (p && typeof p === 'object') ? p : {};
    const img = v.image || v.icon || '';
    const title = v.title || '';
    const desc = v.description || '';
    if(!img && !title && !desc) return '—';
    return `<div style="display:flex;gap:10px;align-items:flex-start;max-width:620px">
      ${img?`<img src="${esc(img)}" alt="" style="width:72px;height:72px;object-fit:cover;border-radius:10px;border:1px solid var(--line,#263248);background:#111827" onerror="this.style.display='none'"/>`:''}
      <div style="min-width:0">
        ${title?`<div style="font-weight:600">${esc(title)}</div>`:''}
        ${desc?`<div class="muted" style="white-space:pre-wrap;font-size:12px;margin-top:2px">${esc(desc)}</div>`:''}
        ${v.final_url?`<div class="mono muted" style="font-size:11px;word-break:break-all;margin-top:4px">${esc(v.final_url)}</div>`:''}
      </div></div>`;
  }
  function modLinks(list){
    const arr = Array.isArray(list) ? list : [];
    if(!arr.length) return '—';
    return arr.map((u,i)=>modLink(u, 'скриншот ' + (i+1))).join('<br>');
  }
  function modTags(tags){
    const arr = Array.isArray(tags) ? tags : [];
    return arr.length ? arr.map(t=>pill(t,'pillBlue')).join(' ') : '—';
  }
  async function openModerationEntry(id){
    showModal('Запись модерации · ' + id, '<div class="empty">Загрузка…</div>');
    let d;
    try { d = await apiFetch('/api/v1/catalog/admin/queue/' + encodeURIComponent(id)); }
    catch(e){ showModal('Запись модерации · ' + id, `<div class="empty">Ошибка: ${esc(e?.message||e)}</div>`); return; }
    const e = (d && d.entry) || {};
    const kindLabel = {submission:'Заявка на публикацию', comment:'Отзыв', appeal:'Апелляция'}[e.kind] || e.kind || 'Запись';
    const rows = [];
    rows.push(modDetailRow('Тип', modKindPill(e.kind)));
    rows.push(modDetailRow('Статус', modStatusPill(e.status)));
    rows.push(modDetailRow('Название', esc(e.title || e.item_title || '—')));
    if(e.kind === 'submission'){
      rows.push(modDetailRow('Подзаголовок', esc(e.subtitle || '—')));
      rows.push(modDetailRow('Описание', `<div style="white-space:pre-wrap">${esc(e.description || '—')}</div>`));
      rows.push(modDetailRow('Рабочая ссылка', modLink(e.url) + (e.review_url ? ' ' + modOpenApp(e.review_url, 'Открыть приложение') : '')));
      rows.push(modDetailRow('Превью', modPreviewHtml(e.preview)));
      if(e.preview && e.preview.final_url && e.preview.final_url !== e.url){
        rows.push(modDetailRow('URL после редиректов', modLink(e.preview.final_url)));
      }
      rows.push(modDetailRow('Категория', esc(e.category || '—')));
      rows.push(modDetailRow('Теги', modTags(e.tags)));
      rows.push(modDetailRow('Короткое имя', e.short_name ? `<span class="mono">/${esc(e.short_name)}</span>` : '—'));
      rows.push(modDetailRow('Тип элемента', esc(e.type || '—')));
      rows.push(modDetailRow('Иконка', e.icon ? modLink(e.icon, 'иконка') : '—'));
      rows.push(modDetailRow('Фото', e.photo ? modLink(e.photo, 'фото') : '—'));
      rows.push(modDetailRow('Скриншоты', modLinks(e.screenshots)));
      rows.push(modDetailRow('Ревизия', esc(String(e.revision || 1))));
      rows.push(modDetailRow('Статус элемента', modStatusPill(e.item_status)));
      rows.push(modDetailRow('Отправлено', esc(fmtDateTime(e.submitted_at || e.created_at))));
      rows.push(modDetailRow('Решение', esc(fmtDateTime(e.decided_at))));
      rows.push(modDetailRow('Проверил', esc(e.reviewer || '—')));
      rows.push(modDetailRow('Комментарий', esc(e.review_note || '—')));
    } else if(e.kind === 'comment'){
      rows.push(modDetailRow('Текст отзыва', `<div style="white-space:pre-wrap">${esc(e.text || e.title || '—')}</div>`));
      if(e.rating !== undefined && e.rating !== null) rows.push(modDetailRow('Оценка', esc(String(e.rating))));
      rows.push(modDetailRow('Элемент', esc(e.item_title || '—') + (e.item_id ? ` <span class="mono muted">(${esc(e.item_id)})</span>` : '')));
      rows.push(modDetailRow('Создан', esc(fmtDateTime(e.created_at))));
      rows.push(modDetailRow('Проверил', esc(e.reviewer || '—')));
      rows.push(modDetailRow('Комментарий', esc(e.review_note || '—')));
    } else if(e.kind === 'appeal'){
      rows.push(modDetailRow('Текст апелляции', `<div style="white-space:pre-wrap">${esc(e.text || e.title || '—')}</div>`));
      rows.push(modDetailRow('Элемент', esc(e.item_title || '—') + (e.item_id ? ` <span class="mono muted">(${esc(e.item_id)})</span>` : '')));
      rows.push(modDetailRow('Создана', esc(fmtDateTime(e.created_at))));
      rows.push(modDetailRow('Решена', esc(fmtDateTime(e.resolved_at))));
      rows.push(modDetailRow('Кто решил', esc(e.resolver || '—')));
      rows.push(modDetailRow('Комментарий', esc(e.resolution_note || '—')));
    } else {
      rows.push(modDetailRow('Текст', `<div style="white-space:pre-wrap">${esc(e.text || '—')}</div>`));
    }
    rows.push(modDetailRow('Автор', esc(e.owner || e.user_id || '—')));
    rows.push(modDetailRow('ID элемента', `<span class="mono">${esc(e.item_id || '—')}</span>`));
    rows.push(modDetailRow('Запись', `<span class="mono">${esc(e.id || id)}</span>`));
    showModal(kindLabel + ' · ' + (e.title || id),
      `<table class="table" style="margin:0"><tbody>${rows.join('')}</tbody></table>`);
  }
  async function openModerationItem(id){
    showModal('Элемент каталога · ' + id, '<div class="empty">Загрузка…</div>');
    let d;
    try { d = await apiFetch('/api/v1/catalog/admin/items?limit=200&offset=0&q=' + encodeURIComponent(id)); }
    catch(e){ showModal('Элемент каталога · ' + id, `<div class="empty">Ошибка: ${esc(e?.message||e)}</div>`); return; }
    const items = (d && d.items) || [];
    const it = items.find(x=>x.id === id);
    if(!it){ showModal('Элемент каталога · ' + id, '<div class="empty">Элемент не найден</div>'); return; }
    const rows = [];
    rows.push(modDetailRow('Название', esc(it.title || '—')));
    rows.push(modDetailRow('ID', `<span class="mono">${esc(it.id || '—')}</span>`));
    rows.push(modDetailRow('Статус', modStatusPill(it.status)));
    rows.push(modDetailRow('Тип', esc(it.type || 'miniapp')));
    rows.push(modDetailRow('Владелец', esc(it.owner || '—')));
    rows.push(modDetailRow('Подзаголовок', esc(it.subtitle || '—')));
    rows.push(modDetailRow('Описание', `<div style="white-space:pre-wrap">${esc(it.description || '—')}</div>`));
    rows.push(modDetailRow('URL', modLink(it.url)));
    rows.push(modDetailRow('Категория', esc(it.category || '—')));
    rows.push(modDetailRow('Теги', modTags(it.tags)));
    rows.push(modDetailRow('Иконка', it.icon ? modLink(it.icon, 'иконка') : '—'));
    rows.push(modDetailRow('Фото', it.photo ? modLink(it.photo, 'фото') : '—'));
    rows.push(modDetailRow('Скриншоты', modLinks(it.screenshots)));
    rows.push(modDetailRow('Флаги', `${it.is_featured?pill('featured','pillPurple'):''} ${it.is_recommended?pill('recommended','pillBlue'):''}`.trim() || '—'));
    rows.push(modDetailRow('Проверил', esc(it.reviewer || '—')));
    rows.push(modDetailRow('Комментарий', esc(it.review_note || '—')));
    rows.push(modDetailRow('Создан', esc(fmtDateTime(it.created_at))));
    rows.push(modDetailRow('Обновлён', esc(fmtDateTime(it.updated_at))));
    showModal('Элемент каталога · ' + (it.title || id),
      `<table class="table" style="margin:0"><tbody>${rows.join('')}</tbody></table>`);
  }

  // Обработчики кнопок и фильтров активной вкладки модерации.
  function wireModerationActions(){
    // Фильтры вкладки «Очередь».
    document.getElementById('modQueueApply')?.addEventListener('click', ()=>{
      moderationState.queueStatus = document.getElementById('modQueueStatus')?.value || 'pending';
      moderationState.kind = document.getElementById('modQueueKind')?.value || '';
      moderationState.q = (document.getElementById('modQueueQ')?.value || '').trim();
      renderModeration();
    });
    document.getElementById('modQueueStatus')?.addEventListener('change', ()=>{
      moderationState.queueStatus = document.getElementById('modQueueStatus')?.value || 'pending';
      moderationState.kind = document.getElementById('modQueueKind')?.value || '';
      moderationState.q = (document.getElementById('modQueueQ')?.value || '').trim();
      renderModeration();
    });
    document.getElementById('modQueueQ')?.addEventListener('keydown', e=>{ if(e.key==='Enter'){ e.preventDefault(); document.getElementById('modQueueApply')?.click(); } });
    // Фильтры вкладки «Элементы».
    document.getElementById('modItemsApply')?.addEventListener('click', ()=>{
      moderationState.itemsStatus = document.getElementById('modItemsStatus')?.value || 'all';
      moderationState.q = (document.getElementById('modItemsQ')?.value || '').trim();
      renderModeration();
    });
    document.getElementById('modItemsQ')?.addEventListener('keydown', e=>{ if(e.key==='Enter'){ e.preventDefault(); document.getElementById('modItemsApply')?.click(); } });
    // Смена статуса апелляций перерисовывает список.
    document.getElementById('modAppealsStatus')?.addEventListener('change', ()=>{
      moderationState.appealStatus = document.getElementById('modAppealsStatus')?.value || 'open';
      renderModeration();
    });
    // Действия модерации (одобрение/отклонение/статус/флаги/апелляции).
    document.querySelectorAll('[data-mact]').forEach(btn=>btn.addEventListener('click', async()=>{
      const act = btn.dataset.mact; const id = btn.dataset.mid; const kind = btn.dataset.mkind || '';
      if(act==='open'){ openModerationEntry(id); return; }
      if(act==='open-item'){ openModerationItem(id); return; }
      try {
        if((act==='approve' || act==='reject') && kind==='appeal'){
          // Апелляция из вкладки «Очередь»: решение принимает resolve_appeal,
          // а не approve/reject заявки.
          let note = '';
          if(act==='reject'){
            note = prompt('Причина отклонения апелляции (обязательно)'); if(note===null) return;
            note = (note||'').trim(); if(!note){ alert('Нужна причина отклонения'); return; }
          }
          const decision = act==='approve' ? 'accepted' : 'declined';
          await apiFetch('/api/v1/catalog/admin/appeals/' + encodeURIComponent(id) + '/resolve', { method:'POST', body:JSON.stringify({decision, note}) });
        } else if(act==='approve' || act==='reject'){
          const base = kind==='comment' ? '/api/v1/catalog/admin/queue/comment/' : '/api/v1/catalog/admin/queue/';
          let note = '';
          if(act==='reject'){
            note = prompt('Причина отклонения (обязательно)'); if(note===null) return;
            note = (note||'').trim(); if(!note){ alert('Нужна причина отклонения'); return; }
          }
          await apiFetch(base + encodeURIComponent(id) + '/' + act, { method:'POST', body:JSON.stringify({note}) });
        } else if(act==='item-status'){
          const status = btn.dataset.mstatus || '';
          let note = '';
          if(status==='hidden' || status==='moderation') note = (prompt('Комментарий (необязательно)') || '').trim();
          await apiFetch('/api/v1/catalog/admin/items/' + encodeURIComponent(id) + '/status', { method:'POST', body:JSON.stringify({status, note}) });
        } else if(act==='feature'){
          const flag = btn.dataset.mflag === 'is_featured' ? 'featured' : (btn.dataset.mflag === 'is_recommended' ? 'recommended' : (btn.dataset.mflag || ''));
          const val = btn.dataset.mval === '1';
          const payload = {}; payload[flag] = val;
          await apiFetch('/api/v1/catalog/admin/items/' + encodeURIComponent(id) + '/feature', { method:'POST', body:JSON.stringify(payload) });
        } else if(act==='appeal'){
          const decision = btn.dataset.mdecision || '';
          const note = (prompt('Комментарий к решению (необязательно)') || '').trim();
          await apiFetch('/api/v1/catalog/admin/appeals/' + encodeURIComponent(id) + '/resolve', { method:'POST', body:JSON.stringify({decision, note}) });
        } else { return; }
        updateModerationBadge();
        renderModeration();
      } catch(e){ alert('Не удалось выполнить действие: ' + (e?.message||e)); }
    }));
  }

  async function openRoomCard(name){
    showModal('Комната ' + name, '<div class="empty">Загрузка…</div>');
    let d;
    try { d = await apiFetch('/api/rooms/' + encodeURIComponent(name)); }
    catch(e){ showModal('Комната ' + name, `<div class="empty">Ошибка: ${esc(e.message||e)}</div>`); return; }
    const opts = d.options || {};
    const affs = d.affiliations || [];
    const occ = d.occupants || [];
    const body = `
      <div class="cards" style="margin-bottom:12px">
        ${card('Участники онлайн', d.occupantsCount||0, 'occupants')}
        ${card('Аффилиации', affs.length, 'записей')}
        ${card('Тип', opts.public ? 'public' : 'private', opts.members_only ? 'members-only' : 'open')}
      </div>
      <div class="tableWrap" style="margin-bottom:12px"><table><tbody>
        <tr><th style="width:180px">JID</th><td class="mono">${esc(d.jid||'')}</td></tr>
        <tr><th>Название</th><td><input id="roomTitle" value="${esc(opts.title||d.title||'')}" style="width:100%"/></td></tr>
        <tr><th>Описание</th><td><textarea id="roomDesc" style="width:100%;min-height:70px">${esc(opts.description||d.description||'')}</textarea></td></tr>
        <tr><th>Опции</th><td>
          <label style="margin-right:12px"><input type="checkbox" id="roomPublic" ${opts.public?'checked':''}/> public</label>
          <label style="margin-right:12px"><input type="checkbox" id="roomMembersOnly" ${opts.members_only?'checked':''}/> members_only</label>
          <label style="margin-right:12px"><input type="checkbox" id="roomModerated" ${opts.moderated?'checked':''}/> moderated</label>
          <label style="margin-right:12px"><input type="checkbox" id="roomPersistent" ${opts.persistent?'checked':''}/> persistent</label>
          <label style="margin-right:12px"><input type="checkbox" id="roomMam" ${opts.mam?'checked':''}/> mam</label>
        </td></tr>
      </tbody></table></div>
      <div style="display:flex;gap:8px;flex-wrap:wrap;margin-bottom:14px">
        <button class="btn btnPrimary" id="roomSave">Сохранить опции</button>
        <button class="btn btnDanger" id="roomDestroy">Удалить комнату</button>
      </div>

      <div class="grid2">
        <div class="panel"><div class="panelHead"><h2>Аффилиации</h2></div>
          <div class="toolbar" style="padding:0 0 10px 0">
            <input id="affJid" placeholder="JID или localpart" style="min-width:180px"/>
            <select id="affRole"><option value="member">member</option><option value="admin">admin</option><option value="owner">owner</option><option value="outcast">outcast (бан)</option><option value="none">none (убрать)</option></select>
            <button class="btn btnSm" id="affApply">Применить</button>
          </div>
          <div class="tableWrap"><table><thead><tr><th>JID</th><th>Аффилиация</th><th class="right">Действие</th></tr></thead><tbody>
            ${affs.length ? affs.map(a=>`<tr><td class="mono">${esc(a.jid)}</td><td>${pill(a.affiliation||'none', a.affiliation==='owner'?'pillPurple':a.affiliation==='admin'?'pillBlue':a.affiliation==='outcast'?'pillAmber':'')}</td><td class="actions"><button class="btn btnSm" data-aff-jid="${esc(a.jid)}" data-aff-set="member">member</button><button class="btn btnSm" data-aff-jid="${esc(a.jid)}" data-aff-set="outcast">outcast</button><button class="btn btnSm" data-aff-jid="${esc(a.jid)}" data-aff-set="none">убрать</button></td></tr>`).join('') : '<tr><td colspan="3" class="empty">Нет аффилиаций</td></tr>'}
          </tbody></table></div></div>

        <div class="panel"><div class="panelHead"><h2>Онлайн-участники</h2></div>
          <div class="tableWrap"><table><thead><tr><th>Nick</th><th>JID</th><th>Role</th><th class="right">Действие</th></tr></thead><tbody>
            ${occ.length ? occ.map(o=>`<tr><td>${esc(o.nick||'—')}</td><td class="mono muted">${esc(o.jid||'—')}</td><td>${esc(o.role||'—')}</td><td class="actions"><button class="btn btnSm btnDanger" data-occ-jid="${esc(o.jid)}" data-occ-ban="1">Забанить в комнате</button></td></tr>`).join('') : '<tr><td colspan="4" class="empty">Нет онлайн-участников</td></tr>'}
          </tbody></table></div>
          <div class="muted" style="margin-top:8px;font-size:12px">Прямой kick-occupant по XMPP-команде ejabberdctl недоступен; доступен outcast (бан в комнате) через аффилиацию.</div>
        </div>
      </div>`;
    const actions = `<button class="btn" id="roomRefresh">Обновить</button>`;
    showModal('Комната ' + (d.title || name), body, actions);

    document.getElementById('roomRefresh')?.addEventListener('click', ()=>openRoomCard(name));
    document.getElementById('roomSave')?.addEventListener('click', async()=>{
      const payload = {
        title: document.getElementById('roomTitle')?.value || '',
        description: document.getElementById('roomDesc')?.value || '',
        public: !!document.getElementById('roomPublic')?.checked,
        membersOnly: !!document.getElementById('roomMembersOnly')?.checked,
        moderated: !!document.getElementById('roomModerated')?.checked,
        persistent: !!document.getElementById('roomPersistent')?.checked,
        mam: !!document.getElementById('roomMam')?.checked,
      };
      await apiFetch('/api/rooms/'+encodeURIComponent(name)+'/options',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(payload)});
      await openRoomCard(name); renderRooms();
    });
    document.getElementById('roomDestroy')?.addEventListener('click', async()=>{
      const typed = prompt('Удалить комнату навсегда. Введите имя комнаты для подтверждения:', '');
      if(typed !== name) return;
      await apiFetch('/api/rooms/'+encodeURIComponent(name),{method:'DELETE'});
      closeModal(); renderRooms();
    });
    document.getElementById('affApply')?.addEventListener('click', async()=>{
      const jid=(document.getElementById('affJid')?.value||'').trim();
      const affiliation=document.getElementById('affRole')?.value||'member';
      if(!jid) return;
      await apiFetch('/api/rooms/'+encodeURIComponent(name)+'/affiliation',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({jid,affiliation})});
      openRoomCard(name); renderRooms();
    });
    document.querySelectorAll('[data-aff-jid]').forEach(btn=>btn.addEventListener('click', async()=>{
      const jid=btn.getAttribute('data-aff-jid'); const affiliation=btn.getAttribute('data-aff-set');
      await apiFetch('/api/rooms/'+encodeURIComponent(name)+'/affiliation',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({jid,affiliation})});
      openRoomCard(name); renderRooms();
    }));
    document.querySelectorAll('[data-occ-ban]').forEach(btn=>btn.addEventListener('click', async()=>{
      const jid=btn.getAttribute('data-occ-jid'); if(!jid) return;
      const local = jid.split('/')[0];
      if(!confirm('Забанить '+local+' в комнате '+name+'?')) return;
      await apiFetch('/api/rooms/'+encodeURIComponent(name)+'/affiliation',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({jid:local,affiliation:'outcast'})});
      openRoomCard(name); renderRooms();
    }));
  }

  async function renderRooms(){
    if(!$content) return; renderLoading('MUC-комнаты / Каналы'); let rooms=[];
    try { rooms=await apiFetch('/api/rooms'); } catch(e){ pageError('Комнаты / MUC', e); return; }
    if(!Array.isArray(rooms)) rooms = rooms.items || [];
    let maint=null, maintError='';
    try { maint=await apiFetch('/api/rooms/maintenance?days=90'); } catch(e){ maintError=e?.message||String(e); }
    $content.innerHTML=`
      <div class="pageHead"><div><h1>MUC-комнаты / Каналы</h1><p>Управление MUC: опции, аффилиации, участники, удаление с подтверждением.</p></div><div class="rowActions"><button class="btn" id="roomsRefresh">Обновить</button><button class="btn btnPrimary" id="newRoom">+ Канал</button></div></div>
      <div class="panel">
        <div class="toolbar"><input id="roomFilter" placeholder="Фильтр по имени / JID / title"/></div>
        <div class="tableWrap"><table><thead><tr><th>Название</th><th>JID</th><th>Тип</th><th class="right">Occupants</th><th>Флаги</th><th class="right">Действия</th></tr></thead><tbody id="roomRows">
      ${rooms.length?rooms.map(r=>`<tr data-room="${esc(r.name)}" data-search="${esc(((r.name||'')+' '+(r.jid||'')+' '+(r.title||'')+' '+(r.description||'')).toLowerCase())}"><td><strong><a href="#" data-open-room="${esc(r.name)}" style="color:inherit;text-decoration:none">${esc(r.title||r.name)}</a></strong><div class="sub">${esc(r.description||'')}</div></td><td class="mono muted">${esc(r.jid)}</td><td>${r.membersOnly?pill('private','pillAmber'):pill('public','pillGreen')}</td><td class="right">${esc(r.occupants??'—')}</td><td>${r.moderated?pill('moderated','pillBlue'):''} ${r.persistent?pill('persistent','pillPurple'):''} ${r.mam?pill('MAM','pillGreen'):''}</td><td class="actions"><button class="btn btnSm" data-act="open">Открыть</button><button class="btn btnSm btnDanger" data-act="destroy">Удалить</button></td></tr>`).join(''):'<tr><td colspan="6" class="empty">Нет онлайн-комнат</td></tr>'}
      </tbody></table></div></div>
      <div class="panel">
        <div class="panelHead"><h2>Обслуживание комнат</h2>${maint?pill('пустых: '+(maint.emptyCount??0),'pillBlue'):''}</div>
        ${maintError?`<div class="empty">Не удалось получить список обслуживания: ${esc(maintError)}</div>`:`<p class="muted" style="margin-top:0">Пустые комнаты — без сообщений в архиве. Неиспользуемые — без активности ${esc(maint?.unusedDays??90)}+ дней. Удаление необратимо; DNS-записи <span class="mono">*.channel.hydrachat.online</span> удалённых комнат watcher снесёт сам.</p>
        <div class="grid2" style="margin-top:10px">
          <div><div class="muted" style="margin-bottom:6px">Пустые (${esc(maint?.emptyCount??0)}):</div><pre style="white-space:pre-wrap;overflow:auto;max-height:160px;margin:0 0 8px" class="mono">${esc((maint?.empty||[]).slice(0,20).join('\n')||'— нет —')}${(maint?.emptyCount||0)>20?'\n…и ещё '+((maint.emptyCount)-20):''}</pre><button class="btn btnSm btnDanger" id="roomsDestroyEmpty" ${(maint?.emptyCount)?'':'disabled'}>Удалить пустые комнаты</button></div>
          <div><div class="muted" style="margin-bottom:6px">Неиспользуемые ${esc(maint?.unusedDays??90)}+ дн. (${esc(maint?.unusedCount??0)}):</div><pre style="white-space:pre-wrap;overflow:auto;max-height:160px;margin:0 0 8px" class="mono">${esc((maint?.unused||[]).slice(0,20).join('\n')||'— нет —')}${(maint?.unusedCount||0)>20?'\n…и ещё '+((maint.unusedCount)-20):''}</pre><button class="btn btnSm btnDanger" id="roomsDestroyUnused" ${(maint?.unusedCount)?'':'disabled'}>Удалить неиспользуемые</button></div>
        </div>`}
      </div>`;
    document.getElementById('roomsRefresh')?.addEventListener('click', renderRooms);
    const roomMaintDestroy=async(kind)=>{
      const typed=prompt(kind==='unused'?'Удалить неиспользуемые комнаты (90+ дней без активности)? Введите PURGE для подтверждения:':'Удалить пустые комнаты (без сообщений в архиве)? Введите PURGE для подтверждения:','');
      if(typed!=='PURGE') return;
      try{ const r=await apiFetch('/api/rooms/maintenance/'+(kind==='unused'?'destroy-unused':'destroy-empty'),{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(kind==='unused'?{confirm:'PURGE',days:90}:{confirm:'PURGE'})}); alert('Готово. Удалено комнат: '+(r.destroyed??'—')+(r.result?' '+r.result:'')); renderRooms(); }
      catch(e){ alert('Ошибка: '+(e?.message||e)); }
    };
    document.getElementById('roomsDestroyEmpty')?.addEventListener('click', ()=>roomMaintDestroy('empty'));
    document.getElementById('roomsDestroyUnused')?.addEventListener('click', ()=>roomMaintDestroy('unused'));
    document.getElementById('roomFilter')?.addEventListener('input', ()=>{
      const q=(document.getElementById('roomFilter')?.value||'').toLowerCase().trim();
      document.querySelectorAll('#roomRows tr[data-search]').forEach(r=>{ r.style.display=!q || (r.dataset.search||'').includes(q)?'':'none'; });
    });
    if(window.__roomsPrefillQuery){
      const q=String(window.__roomsPrefillQuery); window.__roomsPrefillQuery='';
      const input=document.getElementById('roomFilter');
      if(input){ input.value=q; input.dispatchEvent(new Event('input',{bubbles:true})); }
    }
    document.getElementById('newRoom')?.addEventListener('click', async()=>{
      const name=prompt('Имя комнаты (localpart)'); if(!name) return;
      const title=prompt('Название', name)||name;
      const description=prompt('Описание')||'';
      const membersOnly=confirm('Приватная (members-only)? ОК = да, Отмена = public');
      const owner=prompt('Owner JID или localpart (необязательно)')||'';
      await apiFetch('/api/rooms',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({name,title,description,membersOnly,public:!membersOnly,persistent:true,moderated:membersOnly,mam:true,owner})});
      renderRooms();
    });
    document.querySelectorAll('[data-open-room]').forEach(a=>a.addEventListener('click',(e)=>{ e.preventDefault(); openRoomCard(a.dataset.openRoom); }));
    document.querySelectorAll('#roomRows [data-act]').forEach(b=>b.addEventListener('click',async()=>{
      const room=b.closest('tr')?.dataset.room; const act=b.dataset.act; if(!room||!act) return;
      if(act==='open'){ openRoomCard(room); return; }
      if(act==='destroy'){
        const typed=prompt('Удалить комнату навсегда. Введите имя комнаты для подтверждения:','');
        if(typed!==room) return;
        await apiFetch('/api/rooms/'+encodeURIComponent(room),{method:'DELETE'}); renderRooms(); return;
      }
    }));
  }

  async function fetchAdminJson(url){
    return apiFetch(url);
  }

  function pageError(title,error){ $content.innerHTML=`<div class="pageHead"><div><h1>${esc(title)}</h1></div></div><div class="empty">Не удалось загрузить данные: ${esc(error?.message||error||'server unavailable')}</div>`; }

  async function renderMessages(){
    if(!$content) return;
    renderLoading('Сообщения / MAM'); let d={};
    try { d=await fetchAdminJson('/api/messages'); } catch(e){ pageError('Сообщения / MAM',e); return; }
    const accounts=d.accounts||d.userRows||[];
    $content.innerHTML=`
      <div class="pageHead"><div><h1>Сообщения / MAM</h1><p>Архив и оффлайн-счётчики по аккаунтам. Тела сообщений не читаются и не выводятся.</p></div><button class="btn" id="refreshMessages">Обновить</button></div>
      <div class="cards">${card('MAM',d.mamCount||d.mamTotal||0,'архивированные сообщения')}${card('Offline',d.offline||d.offlineTotal||0,'непрочитанные offline')}${card('Всего',d.total||d.messages||0,'MAM + offline')}${card('MUC MAM',d.mamRooms||0,'комнаты с MAM')}</div>
      <div class="panel"><div class="panelHead"><h2>Аккаунты</h2>${pill(accounts.length+' registered','pillBlue')}</div><div class="tableWrap"><table><thead><tr><th>JID</th><th>Presence</th><th class="right">MAM</th><th class="right">Offline</th><th class="right">Всего</th></tr></thead><tbody>
      ${accounts.length?accounts.map(u=>`<tr><td class="mono">${esc(u.jid)}</td><td>${u.online?pill('online','pillGreen'):pill('offline')}</td><td class="right mono">${esc(u.mamCount||0)}</td><td class="right mono">${esc(u.offline||0)}</td><td class="right mono">${esc(u.total||0)}</td></tr>`).join(''):'<tr><td colspan="5" class="empty">Нет аккаунтов</td></tr>'}
      </tbody></table></div></div>
      <div class="panel"><div class="panelHead"><h2>MUC-комнаты с MAM</h2></div><div class="tableWrap"><table><thead><tr><th>Канал</th><th>JID</th><th class="right">Occupants</th></tr></thead><tbody>
      ${(d.mamRoomsList||[]).length?(d.mamRoomsList||[]).map(r=>`<tr><td>${esc(r.title||r.name)}</td><td class="mono muted">${esc(r.jid)}</td><td class="right">${esc(r.occupants??'—')}</td></tr>`).join(''):'<tr><td colspan="3" class="empty">Нет комнат с MAM</td></tr>'}
      </tbody></table></div></div>`;
    document.getElementById('refreshMessages')?.addEventListener('click',renderMessages);
  }

  async function renderMAM(){
    if(!$content) return; let d={};
    try { d=await fetchAdminJson('/api/mam'); } catch(e){ pageError('MAM',e); return; }
    const accounts=d.accounts||[];
    $content.innerHTML=`<div class="pageHead"><div><h1>MAM</h1><p>XEP-0313 ` + '`mam`' + `: ` + '`get_mam_count`' + `, per-user + MUC. Сообщения/XML не выводятся.</p></div></div><div class="panel"><div class="tableWrap"><table><thead><tr><th>JID</th><th class="right">MAM count</th></tr></thead><tbody>${accounts.map(u=>`<tr><td class="mono">${esc(u.jid)}</td><td class="right mono">${esc(u.mamCount||0)}</td></tr>`).join('')||'<tr><td colspan="2" class="empty">Нет данных</td></tr>'}</tbody></table></div></div>`;
  }

  async function renderOffline(){
    if(!$content) return; let d={};
    try { d=await fetchAdminJson('/api/offline'); } catch(e){ pageError('Оффлайн-очередь',e); return; }
    const accounts=d.accounts||[]; const rows=accounts.filter(u=>(u.offline||0)>0);
    $content.innerHTML=`<div class="pageHead"><div><h1>Оффлайн-очередь</h1><p>` + '`get_offline_count`' + `: количество непрочитанных offline, без payload сообщений.</p></div></div><div class="cards">${card('Offline total',d.offlineTotal||0,'unread')}</div><div class="panel"><div class="tableWrap"><table><thead><tr><th>JID</th><th class="right">Offline</th></tr></thead><tbody>${rows.length?rows.map(u=>`<tr><td class="mono">${esc(u.jid)}</td><td class="right mono">${esc(u.offline||0)}</td></tr>`).join(''):'<tr><td colspan="2" class="empty">Нет offline-сообщений</td></tr>'}</tbody></table></div></div>`;
  }

  async function renderReactions(){
    if(!$content) return;
    $content.innerHTML=`<div class="pageHead"><div><h1>Реакции</h1><p>XEP-0444 reactions.</p></div></div><div class="panel"><div class="empty">Не реализовано: нет подтверждённой ` + '`ejabberdctl`' + `-команды для чтения реакций. Не читаю MAM/XML и не показываю содержимое сообщений.</div></div>`;
  }

  async function renderVhosts(){
    if(!$content) return;
    renderLoading('Домены / vhosts'); let rows=[];
    try { rows=await fetchAdminJson('/api/vhosts'); } catch(e){ pageError('Домены',e); return; }
    if(!Array.isArray(rows)) rows=[]; const registered=rows.reduce((a,r)=>a+(r.registered||0),0); const online=rows.reduce((a,r)=>a+(r.online||0),0);
    $content.innerHTML=`<div class="pageHead"><div><h1>Домены / Vhosts</h1><p>` + '`registered_vhosts`' + `, ` + '`registered_users`' + `, ` + '`connected_users_vhost`' + `.</p></div></div><div class="cards">${card('Vhosts',rows.length,'registered')}${card('Registered',registered,'users')}${card('Online',online,'sessions')}</div><div class="panel"><div class="tableWrap"><table><thead><tr><th>Vhost</th><th class="right">Registered</th><th class="right">Online</th><th class="right">Sessions</th></tr></thead><tbody>${rows.length?rows.map(v=>`<tr><td class="mono">${esc(v.vhost||v.host)}</td><td class="right">${esc(v.registered||0)}</td><td class="right">${esc(v.online||0)}</td><td class="right">${esc(v.onlineSessions||v.connected||0)}</td></tr>`).join(''):'<tr><td colspan="4" class="empty">Нет vhosts</td></tr>'}</tbody></table></div></div>`;
  }

  async function renderModules(){
    if(!$content) return;
    renderLoading('Модули ejabberd'); let d={};
    try { d=await fetchAdminJson('/api/modules'); } catch(e){ pageError('Модули',e); return; }
    const installed=d.installed||[]; const available=d.available||[];
    let updItems=null;
    try { const u=await apiFetch('/api/ejabberd/update-list'); updItems=u.items||[]; } catch(e){ updItems=null; }
    let builtin=null;
    try { builtin=await apiFetch('/api/modules/builtin'); } catch(e){ builtin=null; }
    const builtinPanel = !builtin
      ? `<div class="panel"><div class="panelHead"><h2>Встроенные модули</h2></div><div class="empty">Не удалось получить список встроенных модулей</div></div>`
      : `<div class="panel"><div class="panelHead"><h2>Встроенные модули</h2><span class="muted">активно: ${esc(builtin.enabledCount??(builtin.enabled||[]).length)}</span></div><p class="muted" style="margin-top:0">Модули ejabberd из секции <span class="mono">modules</span> конфига. Значение <span class="mono">false</span> — отключён.</p><div class="grid2"><div><div class="muted" style="margin-bottom:6px">Активные (${esc(builtin.enabledCount??0)}):</div><div>${(builtin.enabled||[]).slice(0,120).map(m=>`<span class="pill pillGreen" style="margin:2px 4px 2px 0">${esc(m)}</span>`).join('')||'<span class="muted">—</span>'}</div></div><div><div class="muted" style="margin-bottom:6px">Отключённые (${esc(builtin.disabledCount??0)}):</div><div>${(builtin.disabled||[]).slice(0,120).map(m=>`<span class="pill" style="margin:2px 4px 2px 0">${esc(m)}</span>`).join('')||'<span class="muted">—</span>'}</div></div></div></div>`;
    const updPanel = updItems===null
      ? `<div class="panel"><div class="panelHead"><h2>Можно обновить</h2></div><div class="empty">Не удалось получить список (update_list)</div></div>`
      : `<div class="panel"><div class="panelHead"><h2>Можно обновить</h2><span class="muted">${updItems.length}</span></div><p class="muted" style="margin-top:0">Модифицированные contributed-модули, для которых доступны обновления (<span class="mono">update_list</span>).</p><div class="tableWrap"><table><tbody>${updItems.map(m=>`<tr><td class="mono">${esc(m)}</td></tr>`).join('')||'<tr><td class="empty">Нет модулей, требующих обновления</td></tr>'}</tbody></table></div></div>`;
    $content.innerHTML=`<div class="pageHead"><div><h1>Модули</h1><p>` + '`modules_installed`' + ` + ` + '`modules_available`' + `. Read-only; не устанавливаем contributed modules.</p></div></div><div class="cards">${card('Installed',installed.length,'contributed installed')}${card('Available',available.length,'contributed available')}</div><div class="grid2"><div class="panel"><div class="panelHead"><h2>Installed</h2></div><div class="tableWrap"><table><tbody>${installed.map(m=>`<tr><td class="mono">${esc(m)}</td></tr>`).join('')||'<tr><td class="empty">Нет contributed modules</td></tr>'}</tbody></table></div></div><div class="panel"><div class="panelHead"><h2>Available</h2></div><div class="tableWrap"><table><tbody>${available.map(m=>`<tr><td class="mono">${esc(m)}</td></tr>`).join('')||'<tr><td class="empty">Нет available modules</td></tr>'}</tbody></table></div></div>${updPanel}${builtinPanel}</div>`;
  }

  async function renderCertificates(){
    if(!$content) return;
    renderLoading('Сертификаты'); let d={items:[]};
    try { d=await apiFetch('/api/certificates'); } catch(e){ pageError('Сертификаты',e); return; }
    const items=d.items||[];
    const daysPill=(c)=>{
      if(c.daysLeft===null || c.daysLeft===undefined) return pill('—');
      if(c.daysLeft<0) return pill('истёк '+Math.abs(c.daysLeft)+' дн. назад','pillRed');
      if(c.daysLeft<14) return pill('осталось '+c.daysLeft+' дн.','pillRed');
      if(c.daysLeft<30) return pill('осталось '+c.daysLeft+' дн.','pillAmber');
      return pill('осталось '+c.daysLeft+' дн.','pillGreen');
    };
    $content.innerHTML=`
      <div class="pageHead"><div><h1>Сертификаты</h1><p>TLS-сертификаты ejabberd из конфига контейнера (${esc('server.pem / cacert.pem')}). Автовыпуск (ACME) на сервере не включён — сертификаты обновляются вручную.</p></div><div class="rowActions"><button class="btn" id="certsRefresh">Обновить</button></div></div>
      <div class="cards">${card('Сертификаты', items.length, 'файлов в конфиге')}${card('Скоро истекают', items.filter(c=>c.daysLeft!==null&&c.daysLeft!==undefined&&c.daysLeft<30).length, 'меньше 30 дней')}</div>
      <div class="panel"><div class="tableWrap"><table><thead><tr><th>Файл</th><th>Субъект</th><th>Издатель</th><th>Имена (SAN)</th><th>Действует до</th><th>Срок</th></tr></thead><tbody>
      ${items.length?items.map(c=>`<tr><td class="mono">${esc(c.file||'—')}</td><td class="mono" style="font-size:12px">${esc(c.subject||'—')}</td><td class="mono" style="font-size:12px">${esc(c.issuer||'—')}</td><td>${(c.sans||[]).length?(c.sans.map(s=>`<span class="pill pillBlue" style="margin:2px 4px 2px 0">${esc(s)}</span>`).join('')):'<span class="muted">—</span>'}</td><td class="muted">${esc(c.notAfter||'—')}</td><td>${daysPill(c)}</td></tr>`).join(''):'<tr><td colspan="6" class="empty">Сертификаты не найдены</td></tr>'}
      </tbody></table></div></div>`;
    document.getElementById('certsRefresh')?.addEventListener('click', renderCertificates);
  }

  let logsState = { q:'', level:'', file:'ejabberd.log', lines:200, auto:false };
  let logsTimer = null;
  function stopLogsTimer(){ if(logsTimer){ clearInterval(logsTimer); logsTimer=null; } }

  async function renderLogs(){
    if(!$content) return;
    if(currentPage !== 'logs') { stopLogsTimer(); return; }
    const params = new URLSearchParams({ lines:String(logsState.lines||200), file:logsState.file||'ejabberd.log' });
    if(logsState.q) params.set('q', logsState.q);
    if(logsState.level) params.set('level', logsState.level);
    let d={};
    try { d=await apiFetch('/api/logs?'+params.toString()); } catch(e){ pageError('Логи',e); return; }
    const lines = d.lines || [];
    const levelOpts = ['','debug','info','notice','warning','error','critical'].map(l=>`<option value="${l}">${l?l:'Все уровни'}</option>`).join('');
    const fileOpts = (d.files||['ejabberd.log','error.log']).map(f=>`<option value="${esc(f)}">${esc(f)}</option>`).join('');
    const downloadQs = new URLSearchParams(params); downloadQs.set('format','text');
    $content.innerHTML=`<div class="pageHead"><div><h1>Логи</h1><p>Tail логов ejabberd (только для админа). Фильтр, скачивание, уровень логирования.</p></div>
      <div class="rowActions">
        <a class="btn" href="/api/logs?${downloadQs.toString()}">Скачать</a>
        <button class="btn" id="rotateLogs">Rotate</button>
        <button class="btn" id="reopenLogs">Reopen</button>
        <button class="btn" id="refreshLogs">Обновить</button>
      </div></div>
      <div class="cards">${card('Log level',d.loglevel||d.level||'—','current')}${card('Строк', lines.length, d.file||logsState.file)}${card('Фильтр', logsState.level || logsState.q || 'нет', 'level / поиск')}</div>
      <div class="panel">
        <div class="toolbar">
          <select id="logFile">${fileOpts}</select>
          <select id="logLevel">${levelOpts}</select>
          <select id="logLines"><option value="100">100 строк</option><option value="200">200 строк</option><option value="500">500 строк</option><option value="1000">1000 строк</option></select>
          <input id="logQ" placeholder="Поиск по тексту" value="${esc(logsState.q)}"/>
          <button class="btn btnPrimary" id="logsApply">Применить</button>
          <label class="muted" style="display:flex;align-items:center;gap:6px"><input type="checkbox" id="logsAuto" ${logsState.auto?'checked':''}/> автообновление</label>
        </div>
        <div class="toolbar" style="padding-top:0">
          <span class="muted">Уровень ejabberd:</span>
          <select id="setLogLevel"><option value="">выбрать…</option><option>debug</option><option>info</option><option>notice</option><option>warning</option><option>error</option><option>critical</option></select>
          <button class="btn" id="applyLogLevel">Установить</button>
        </div>
        <pre id="logOutput" style="white-space:pre-wrap; overflow:auto; max-height:60vh; margin:0; padding:12px; font-size:12px; line-height:1.45; background:rgba(0,0,0,.2); border-radius:10px">${esc(lines.join('\n') || 'Нет строк (или всё отфильтровано).')}</pre>
      </div>`;
    const f=document.getElementById('logFile'); if(f) f.value=logsState.file;
    const l=document.getElementById('logLevel'); if(l) l.value=logsState.level;
    const n=document.getElementById('logLines'); if(n) n.value=String(logsState.lines);
    const auto=document.getElementById('logsAuto'); if(auto) auto.checked=!!logsState.auto;
    const apply=()=>{ logsState.file=document.getElementById('logFile')?.value||'ejabberd.log'; logsState.level=document.getElementById('logLevel')?.value||''; logsState.lines=parseInt(document.getElementById('logLines')?.value||'200',10)||200; logsState.q=(document.getElementById('logQ')?.value||'').trim(); renderLogs(); };
    document.getElementById('logsApply')?.addEventListener('click', apply);
    document.getElementById('logQ')?.addEventListener('keydown', e=>{ if(e.key==='Enter'){ e.preventDefault(); apply(); } });
    document.getElementById('refreshLogs')?.addEventListener('click', ()=>renderLogs());
    document.getElementById('logsAuto')?.addEventListener('change', (e)=>{ logsState.auto=!!e.target.checked; stopLogsTimer(); if(logsState.auto) logsTimer=setInterval(()=>{ if(currentPage==='logs' && !document.hidden) renderLogs(); else stopLogsTimer(); }, 10000); });
    async function logAction(action,label){
      if(!confirm(label)) return;
      try { const result=await apiFetch('/api/logs/'+action,{method:'POST',headers:{'Content-Type':'application/json'},body:'{}'}); if(!result.ok) throw new Error(result.error||'failed'); renderLogs(); } catch(e){ alert('Не удалось выполнить '+action+': '+(e?.message||e)); }
    }
    document.getElementById('rotateLogs')?.addEventListener('click',()=>logAction('rotate','Ротация логов?'));
    document.getElementById('reopenLogs')?.addEventListener('click',()=>logAction('reopen','Переоткрыть логи?'));
    document.getElementById('applyLogLevel')?.addEventListener('click', async()=>{
      const level=document.getElementById('setLogLevel')?.value; if(!level) return;
      if(!confirm('Установить уровень логов: '+level+'?')) return;
      await apiFetch('/api/logs/level',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({level})});
      renderLogs();
    });
    if(logsState.auto && !logsTimer) logsTimer=setInterval(()=>{ if(currentPage==='logs' && !document.hidden) renderLogs(); else stopLogsTimer(); }, 10000);
  }

  async function renderDocs(){
    if(!$content) return;
    const card = (title, body) => `<div class="panel"><div class="panelHead"><h2>${esc(title)}</h2></div><div style="line-height:1.75;color:#cbd5e1;font-size:14px">${body}</div></div>`;
    const pre = (s) => `<pre style="white-space:pre-wrap;background:#0f172a;border:1px solid #263248;padding:12px;border-radius:10px;overflow:auto;color:#dbe4f0;margin:10px 0">${esc(s)}</pre>`;
    $content.innerHTML = `
      <div class="pageHead"><div><h1>Документация</h1><p>Справка по админ-панели, ботам и API. Публичная документация: <a href="https://hydrachat.online/docs/ru/" target="_blank" rel="noopener">RU</a> · <a href="https://hydrachat.online/docs/en/" target="_blank" rel="noopener">EN</a>.</p></div></div>
      <div class="grid2">
        ${card('Публичная документация', `
          <p>На сайте <span class="mono">hydrachat.online</span> опубликована пользовательская и developer-документация (RU/EN): регистрация, вход, чаты, E2EE, стикеры, deep links, витрины, боты, BotFather, Bot API.</p>
          <p><a class="btn btnSm" href="https://hydrachat.online/docs/ru/" target="_blank" rel="noopener">Открыть RU</a> <a class="btn btnSm" href="https://hydrachat.online/docs/en/" target="_blank" rel="noopener" style="margin-left:8px">Open EN</a></p>
        `)}
        ${card('Админ-панель: быстрые действия', `
          <ul style="margin:0 0 0 18px;padding:0">
            <li><b>Пользователи</b> — поиск, фильтры, карточка, бан/разбан, force-logout, сброс пароля, bulk-операции, CSV.</li>
            <li><b>Комнаты</b> — детали, опции, affiliations/occupants, бан участника (outcast), удаление с бэкапом JSON.</li>
            <li><b>Логи</b> — tail ejabberd/error/crash, фильтр уровня/текста, автообновление, set_loglevel.</li>
            <li><b>Настройки / обслуживание</b> — backup ejabberd, экспорт users/rooms/ACL/snapshot, dry-run purge MAM/offline, отзыв admin-сессий.</li>
            <li><b>Журнал</b> — audit действий админки (login/fail/action) с фильтрами и CSV.</li>
          </ul>
        `)}
      </div>
      ${card('Боты: как устроено', `
        <p><b>BotFather</b> (<span class="mono">botfather_bot@localhost</span>, сервис <span class="mono">hg-botfather</span>) — создаёт XMPP-аккаунт бота и выдаёт токен. Токен = пароль XMPP-аккаунта бота.</p>
        <p><b>Bot API</b> (<span class="mono">hg-bot-api</span>, <span class="mono">172.17.0.1:8789</span>, наружу через Caddy: <span class="mono">https://panel.hydrachat.online/bot&lt;TOKEN&gt;/&lt;METHOD&gt;</span>) — Telegram-style HTTP шлюз, держит XMPP-подключение бота и доставляет сообщения.</p>
        <p>Реестр ботов: <span class="mono">/opt/botfather/bots.json</span> (владелец, токен/hash, webhook, метаданные). Ключи E2EE: <span class="mono">/opt/botapi/keys.json</span>. Очередь updates: SQLite <span class="mono">/opt/botapi/updates.db</span>.</p>
      `)}
      ${card('BotFather: команды', `
        ${pre(`/newbot <name>              — создать бота (имя заканчивается на _bot), получить токен
/mybots                    — список ботов владельца
/token <name>              — перевыпустить токен (старый перестанет работать)
/setdescription <name> ... — описание (до 512)
/setabouttext <name> ...   — короткий about (до 120)
/setcommands <name>        — затем строки "/cmd описание" (пусто = очистить)
/setname <name> ...        — display name
/setphoto <name> <base64>  — фото (JPEG/PNG, до 64KB)
/revoke <name>             — удалить бота
/deletebot <name>          — удалить бота`)}
        <p class="muted">Управление ограничено BOTFATHER_OWNERS (по умолчанию alice@localhost).</p>
      `)}
      ${card('Bot API: основные методы', `
        ${pre(`POST/GET https://panel.hydrachat.online/bot<TOKEN>/getMe
POST     .../sendMessage        {"chat_id":"admin@localhost","text":"Привет"}
POST     .../sendPhoto|sendDocument
POST     .../getUpdates         {"offset":0,"limit":100}
POST     .../setWebhook         {"url":"https://...","secret_token":"..."}
POST     .../deleteWebhook
POST     .../getWebhookInfo
POST     .../answerCallbackQuery
POST     .../deleteMessage|forwardMessage|editMessageText
POST     .../sendChatAction     {"chat_id":"...","action":"typing"}`)}
        <p><b>Пример:</b></p>
        ${pre(`curl -X POST "https://panel.hydrachat.online/bot<TOKEN>/sendMessage" \\
  -H "Content-Type: application/json" \\
  -d '{"chat_id":"admin@localhost","text":"Hello from bot"}'`)}
        <p class="muted">chat_id — JID получателя (например <span class="mono">admin@localhost</span>). Ответ Telegram-style: <span class="mono">{ok:true,result:{...}}</span>.</p>
      `)}
      ${card('E2EE протокол ботов (HGKEY1/HGENC1)', `
        <p>Совместимо с клиентом Hydra:</p>
        ${pre(`HGKEY1:<base64 SPKI DER P-256 pubkey>        — анонс ключа
HGENC1:<base64(iv12 + AES-256-GCM ciphertext+tag)> — зашифрованное сообщение
Ключ = SHA-256(ECDH(shared_secret))`)}
        <p>Если peer-ключ известен — шлюз шифрует. Если нет — может отправить plain и запросить/анонсировать ключ. Callback кнопки: <span class="mono">HGCB1:&lt;message_id&gt;:&lt;data&gt;</span>.</p>
      `)}
      ${card('Алерты мониторинга (env)', `
        <p>Бот присылает проблемы и восстановления доступности, новые аккаунты и боты, новые чат-комнаты, важные действия в панели, всплеск неудачных входов и результат проверок. Важно: получатель должен быть тем аккаунтом, который открыт в мессенджере; сообщения аккаунту, который не заходил в приложение, останутся в офлайн-очереди.</p>
        ${pre(`ADMIN_ALERT_BOT_NAME=hgmonitor_bot
ADMIN_ALERT_CHAT_ID=admin@localhost
ADMIN_ALERT_CHAT_IDS=admin@localhost,alice@localhost
ADMIN_ALERT_BOT_API=http://172.17.0.1:8789
ADMIN_ALERT_COOLDOWN=300
# опционально:
ADMIN_ALERT_WEBHOOK_URL=https://...
ADMIN_ALERT_TELEGRAM_TOKEN=...
ADMIN_ALERT_TELEGRAM_CHAT_ID=...`)}
        <p class="muted">Конфиг на проде: <span class="mono">/etc/systemd/system/hg-server-admin-api.service.d/alerts.conf</span>. После изменения: <span class="mono">systemctl daemon-reload && systemctl restart hg-server-admin-api</span>.</p>
      `)}
    `;
  }

  async function renderSiteMetrics(){
    if(!$content) return;
    renderLoading('Метрики сайта');
    let d=null;
    try {
      const r = await apiFetch('/api/site-metrics');
      if(r && !r.error) d = r;
    } catch(e){}
    if(!d){
      $content.innerHTML = '<div class="pageHead"><div><h1>Метрики сайта</h1></div></div><div class="empty">Нет данных. Проверьте API.</div>'; return;
    }
    const seo = d.seo || {};
    const perf = d.performance || {};
    const status = d.status || {};
    const card = (title, body) => `<div class="panel"><div class="panelHead"><h2>${esc(title)}</h2></div><div style="line-height:1.75;color:#cbd5e1;font-size:14px">${body}</div></div>`;
    const kv = (k,v) => `<div style="display:flex;justify-content:space-between;padding:6px 0;border-bottom:1px solid #263248"><span class="muted">${esc(k)}</span><span class="mono">${esc(v||'—')}</span></div>`;
    $content.innerHTML = `
      <div class="pageHead"><div><h1>Метрики сайта hydrachat.online</h1><p>SEO, производительность и доступность</p></div></div>
      <div class="grid2">
        ${card('SEO метаданные', `
          ${kv('Title', seo.title)}
          ${kv('Description', seo.description)}
          ${kv('Keywords', seo.keywords)}
          ${kv('Canonical', seo.canonical)}
          ${kv('OG Title', seo.ogTitle)}
          ${kv('OG Description', seo.ogDescription)}
          ${kv('OG Image', seo.ogImage)}
          ${kv('Robots', seo.robots)}
          ${kv('Lang', seo.lang)}
        `)}
        ${card('Производительность', `
          ${kv('Время ответа (мс)', perf.responseTime)}
          ${kv('Размер страницы (КБ)', perf.pageSize)}
          ${kv('Код ответа', status.code)}
          ${kv('SSL сертификат', status.ssl)}
        `)}
        ${card('Заголовки безопасности', `
          ${kv('HSTS', status.hsts)}
          ${kv('X-Frame-Options', status.xFrameOptions)}
          ${kv('CSP', status.csp)}
          ${kv('X-Content-Type-Options', status.xContentType)}
        `)}
        ${card('Информация', `
          <p>Данные обновляются при каждом запросе. Для детального SEO-анализа используйте Google Search Console, Lighthouse и PageSpeed Insights.</p>
          <p><a class="btn btnSm" href="https://pagespeed.web.dev/analysis?url=https://hydrachat.online" target="_blank" rel="noopener">PageSpeed Insights</a>
          <a class="btn btnSm" href="https://search.google.com/search-console" target="_blank" rel="noopener" style="margin-left:8px">Search Console</a></p>
        `)}
      </div>
    `;
  }

  async function renderMail(){
    renderLoading('Почта');
    let st, mb;
    try {
      [st, mb] = await Promise.all([apiFetch('/api/mail/status'), apiFetch('/api/mail/mailboxes')]);
    } catch(e){ pageError('Почта', e); return; }
    const boxes = (mb && mb.mailboxes) || [];
    const domain = (st && st.domain) || (mb && mb.domain) || 'hydrachat.online';
    const webmail = (st && st.webmailUrl) || '';
    const errText = (code) => ({
      bad_localpart: 'Некорректный адрес ящика (латиница, цифры, точка, дефис, подчёркивание)',
      bad_email: 'Некорректный адрес ящика',
      weak_password: 'Слишком простой пароль: минимум 8 символов, буквы и цифры',
      exists: 'Такой ящик уже существует',
      not_found: 'Ящик не найден',
      rate_limited: 'Слишком много запросов, попробуйте позже'
    }[code] || ('Ошибка: ' + code));
    $content.innerHTML = `
      <div class="pageHead"><div><h1>Почта</h1><p>Ящики домена ${esc(domain)} и веб-почта.</p></div>
        <div class="rowActions">
          ${webmail ? `<a class="btn btnPrimary" href="${esc(webmail)}" target="_blank" rel="noopener">Открыть веб-почту</a>` : ''}
          <button class="btn" id="mailRefresh">Обновить</button>
        </div></div>
      <div class="cards">
        ${card('Почтовый сервер (SMTP)', st && st.postfix ? 'Работает' : 'Остановлен', st && st.postfix ? 'исходящая доставка' : 'проверьте сервис postfix')}
        ${card('Хранилище (IMAP)', st && st.dovecot ? 'Работает' : 'Остановлен', st && st.dovecot ? 'приём и хранение ящиков' : 'проверьте сервис dovecot')}
        ${card('Ящиков', st && st.mailboxCount != null ? st.mailboxCount : boxes.length, 'домен ' + domain)}
      </div>
      <div class="panel">
        <div class="panelHead"><h2>Новый ящик</h2><span class="muted">@${esc(domain)}</span></div>
        <div class="form" style="max-width:640px">
          <label>Адрес
            <div style="display:flex;gap:8px;align-items:center">
              <input id="mailNewLocal" placeholder="name" autocomplete="off" spellcheck="false" style="flex:1"/>
              <span class="muted">@${esc(domain)}</span>
            </div>
          </label>
          <label>Пароль
            <div style="display:flex;gap:8px">
              <input id="mailNewPass" type="text" autocomplete="off" spellcheck="false" style="flex:1"/>
              <button class="btn" type="button" id="mailGenPass">Сгенерировать</button>
            </div>
          </label>
          <div class="rowActions"><button class="btn btnPrimary" id="mailCreate">Создать ящик</button></div>
        </div>
      </div>
      <div class="panel">
        <div class="panelHead"><h2>Ящики</h2>${pill(boxes.length + ' шт.', 'pillBlue')}</div>
        <div class="tableWrap"><table><thead><tr><th>Адрес</th><th>Действия</th></tr></thead><tbody>
          ${boxes.length ? boxes.map(b=>`<tr><td class="mono">${esc(b.email || b)}</td><td><div class="rowActions">
            <button class="btn btnSm" data-mail-pass="${esc(b.email || b)}">Сменить пароль</button>
            <button class="btn btnSm btnDanger" data-mail-del="${esc(b.email || b)}">Удалить</button>
          </div></td></tr>`).join('') : '<tr><td colspan="2" class="empty">Ящиков пока нет</td></tr>'}
        </tbody></table></div>
      </div>`;
    document.getElementById('mailRefresh')?.addEventListener('click', ()=>renderMail());
    document.getElementById('mailGenPass')?.addEventListener('click', ()=>{
      const inp = document.getElementById('mailNewPass');
      if(inp) inp.value = genPassword(16);
    });
    document.getElementById('mailCreate')?.addEventListener('click', async ()=>{
      const local = (document.getElementById('mailNewLocal')?.value || '').trim().toLowerCase();
      const pass = document.getElementById('mailNewPass')?.value || '';
      if(!local || !pass) return;
      try {
        const r = await apiFetch('/api/mail/mailboxes', {method:'POST', body: JSON.stringify({localpart: local, password: pass})});
        const email = r.email || (local + '@' + domain);
        showModal('Ящик создан', `<div class="form">
          <p class="muted">Сохраните данные доступа — пароль больше не будет показан.</p>
          <label>Адрес <input type="text" readonly value="${esc(email)}" onclick="this.select()"/></label>
          <label>Пароль <input type="text" readonly value="${esc(pass)}" onclick="this.select()"/></label>
          <div class="rowActions"><button class="btn" id="mailCopyCreds">Скопировать данные</button></div>
        </div>`, `<button class="btn btnPrimary" id="mailCredsDone">Готово</button>`);
        document.getElementById('mailCopyCreds')?.addEventListener('click', async ()=>{
          const ok = await copyText(email + '\n' + pass);
          const b = document.getElementById('mailCopyCreds'); if(b) b.textContent = ok ? 'Скопировано' : 'Не удалось скопировать';
        });
        document.getElementById('mailCredsDone')?.addEventListener('click', ()=>{ closeModal(); renderMail(); });
      } catch(ex) { alert(errText(ex?.message || String(ex))); }
    });
    $content.querySelectorAll('[data-mail-pass]').forEach(btn=>btn.addEventListener('click', ()=>{
      const email = btn.getAttribute('data-mail-pass') || '';
      showModal('Новый пароль для ' + email, `<div class="form">
        <label>Новый пароль
          <div style="display:flex;gap:8px">
            <input id="mailResetPass" type="text" autocomplete="off" spellcheck="false" style="flex:1"/>
            <button class="btn" type="button" id="mailResetGen">Сгенерировать</button>
          </div>
        </label>
        <p class="muted">Минимум 8 символов, буквы и цифры. Старый пароль перестанет действовать.</p>
      </div>`, `<button class="btn" id="mailResetCancel">Отмена</button><button class="btn btnPrimary" id="mailResetSave">Сохранить</button>`);
      document.getElementById('mailResetCancel')?.addEventListener('click', closeModal);
      document.getElementById('mailResetGen')?.addEventListener('click', ()=>{ const i=document.getElementById('mailResetPass'); if(i) i.value=genPassword(16); });
      document.getElementById('mailResetSave')?.addEventListener('click', async ()=>{
        const pass = document.getElementById('mailResetPass')?.value || '';
        if(!pass) return;
        try {
          await apiFetch('/api/mail/password', {method:'POST', body: JSON.stringify({email, password: pass})});
          showModal('Пароль изменён', `<div class="form"><p class="muted">Новый пароль для ${esc(email)}:</p><label>Пароль <input type="text" readonly value="${esc(pass)}" onclick="this.select()"/></label><div class="rowActions"><button class="btn" id="mailCopyPass">Скопировать пароль</button></div></div>`, `<button class="btn btnPrimary" id="mailPassDone">Готово</button>`);
          document.getElementById('mailCopyPass')?.addEventListener('click', async ()=>{ const ok=await copyText(pass); const b=document.getElementById('mailCopyPass'); if(b) b.textContent=ok?'Скопировано':'Не удалось скопировать'; });
          document.getElementById('mailPassDone')?.addEventListener('click', ()=>{ closeModal(); renderMail(); });
        } catch(ex) { alert(errText(ex?.message || String(ex))); }
      });
    }));
    $content.querySelectorAll('[data-mail-del]').forEach(btn=>btn.addEventListener('click', async ()=>{
      const email = btn.getAttribute('data-mail-del') || '';
      if(!confirm('Удалить ящик ' + email + ' и всю его почту? Действие необратимо.')) return;
      try {
        await apiFetch('/api/mail/delete', {method:'POST', body: JSON.stringify({email})});
        renderMail();
      } catch(ex) { alert(errText(ex?.message || String(ex))); }
    }));
  }

  async function renderSettings(){
    if(!$content) return;
    renderLoading('Настройки'); let d={}, backups={items:[]}, adminSess={items:[]}, alerts={}, accounts={items:[]}, motd=null, alertHist={items:[]};
    try { const [a,b,c,e,f,g,h]=await Promise.allSettled([apiFetch('/api/settings'), apiFetch('/api/backups'), apiFetch('/api/admin/sessions'), apiFetch('/api/alerts/status'), apiFetch('/api/admin/accounts'), apiFetch('/api/announce/motd'), apiFetch('/api/alerts/history?limit=50')]);
      if(a.status==='fulfilled') d=a.value; if(b.status==='fulfilled') backups=b.value; if(c.status==='fulfilled') adminSess=c.value; if(e.status==='fulfilled') alerts=e.value; if(f.status==='fulfilled') accounts=f.value; if(g.status==='fulfilled') motd=g.value; if(h.status==='fulfilled') alertHist=h.value;
    } catch(e){ pageError('Настройки',e); return; }
    const entries=Object.entries(d||{}).map(([k,v])=>`<tr><td class="mono">${esc(k)}</td><td class="mono">${esc(Array.isArray(v)?v.join(', '):(typeof v==='object'?JSON.stringify(v):String(v)))}</td></tr>`);
    const bitems = backups.items || [];
    const sitems = adminSess.items || [];
    const aitems = accounts.items || [];
    const alertRecipients = (alerts.recipients||[]).join(', ') || 'не настроены';
    const alertLast = alerts.lastDeliveryAt ? new Date(alerts.lastDeliveryAt*1000).toLocaleString('ru-RU') : 'ещё не было';
    const ahItems = alertHist.items || [];
    const chRu = {haligali_bot:'мессенджер', telegram:'Telegram', webhook:'вебхук'};
    const ahRows = ahItems.map(h=>{
      const det = Object.entries(h.details||{}).filter(([,v])=>v!==''&&v!=null).map(([k,v])=>esc(k)+': '+esc(v)).join(' · ');
      const chans = (h.channels||[]).map(c=>chRu[c]||c).join(', ');
      const delivery = h.delivered ? pill('доставлено'+(chans?' · '+chans:''),'pillGreen') : pill('не доставлено','pillAmber')+(h.error?` <span class="mono muted">${esc(h.error)}</span>`:'');
      return `<tr><td class="muted">${h.ts?new Date(h.ts).toLocaleString('ru-RU'):'—'}</td><td>${pill(h.status||'—', h.ok?'pillGreen':'pillAmber')}</td><td><b>${esc(h.label||'')}</b> ${esc(h.title||'')}${det?`<div class="muted" style="font-size:12px">${det}</div>`:''}</td><td>${delivery}</td></tr>`;
    }).join('');
    $content.innerHTML=`<div class="pageHead"><div><h1>Настройки / обслуживание</h1><p>Runtime summary, бэкапы, экспорт, обслуживание, активные сессии админки.</p></div>
      <div class="rowActions"><button class="btn" id="doBackup">Backup ejabberd</button><button class="btn" id="doExport">Экспорт snapshot</button></div></div>
      <div class="panel"><div class="panelHead"><h2>Runtime</h2></div><div class="tableWrap"><table><thead><tr><th>Key</th><th>Value</th></tr></thead><tbody>${entries.join('') || '<tr><td colspan="2" class="empty">Нет данных</td></tr>'}</tbody></table></div></div>
      <div class="grid2">
        <div class="panel"><div class="panelHead"><h2>Бэкапы / экспорт</h2><span class="muted">${bitems.length}</span><span class="muted" style="margin-left:8px">ежедневный автобэкап в 04:00, хранятся последние 14</span></div>
          <div class="rowActions" style="padding:0 0 10px 0;flex-wrap:wrap">
            <a class="btn btnSm" href="/api/export/users?format=json">Экспорт users JSON</a>
            <a class="btn btnSm" href="/api/export/users?format=csv">Экспорт users CSV</a>
            <a class="btn btnSm" href="/api/export/rooms">Экспорт rooms</a>
            <a class="btn btnSm" href="/api/export/acl">Экспорт ACL</a>
          </div>
          <div class="tableWrap"><table><thead><tr><th>Файл</th><th>Размер</th><th>Дата</th><th></th></tr></thead><tbody>
            ${bitems.length?bitems.slice(0,20).map(b=>`<tr><td class="mono" style="font-size:12px">${esc(b.name)}</td><td class="muted">${fmtBytes(b.size||0)}</td><td class="muted">${b.mtime?new Date(b.mtime).toLocaleString('ru-RU'):'—'}</td><td><a class="btn btnSm" href="/api/backups/download?name=${encodeURIComponent(b.name)}">Скачать</a>${b.name.startsWith('ejabberd-')&&b.name.endsWith('.backup')?` <button class="btn btnSm btnDanger" data-restore-backup="${esc(b.name)}">Восстановить</button>`:''}</td></tr>`).join(''):'<tr><td colspan="4" class="empty">Бэкапов нет</td></tr>'}
          </tbody></table></div></div>
        <div class="panel"><div class="panelHead"><h2>Обслуживание</h2></div>
          <div style="display:flex;flex-direction:column;gap:10px">
            <div class="muted">MAM / Offline purge выполняются только после dry-run предпросмотра.</div>
            <div class="rowActions" style="flex-wrap:wrap">
              <button class="btn" id="mamPreview">MAM preview (30д)</button>
              <button class="btn btnDanger" id="mamPurge">MAM purge (30д)</button>
            </div>
            <div class="rowActions" style="flex-wrap:wrap">
              <button class="btn" id="offlinePreview">Offline preview</button>
              <button class="btn btnDanger" id="offlinePurge">Offline purge expired</button>
            </div>
            <div class="rowActions" style="flex-wrap:wrap">
              <button class="btn" id="reloadConfig">Перечитать конфиг ejabberd</button>
              <span class="muted">Применяет правки конфига без перезапуска сервера</span>
            </div>
            <pre id="maintOut" class="muted" style="white-space:pre-wrap;margin:0"></pre>
          </div>
        </div>
      </div>
      <div class="panel"><div class="panelHead"><h2>Оповещения в мессенджер</h2>${pill(alerts.enabled?'включены':'выключены', alerts.enabled?'pillGreen':'pillYellow')}</div>
        <div class="tableWrap"><table><tbody>
          <tr><th style="width:220px">Бот</th><td class="mono">${esc(alerts.botName||'не настроен')}</td></tr>
          <tr><th>Получатели</th><td class="mono">${esc(alertRecipients)}</td></tr>
          <tr><th>Последняя доставка</th><td>${esc(alertLast)} · успешно: ${esc(alerts.deliveriesOk||0)} · ошибок: ${esc(alerts.deliveriesFailed||0)}</td></tr>
          ${alerts.lastDeliveryError?`<tr><th>Последняя ошибка</th><td class="mono">${esc(alerts.lastDeliveryError)}</td></tr>`:''}
          <tr><th>События</th><td>Доступность, новые аккаунты и боты, новые чат-комнаты, важные действия панели, неудачные входы, backup и обслуживание</td></tr>
        </tbody></table></div>
        <div class="rowActions" style="margin-top:10px"><button class="btn btnSm" id="sendAlertTest">Отправить тестовое сообщение</button></div>
        <pre id="alertTestOut" class="muted" style="white-space:pre-wrap;margin:10px 0 0"></pre>
      </div>
      <div class="panel"><div class="panelHead"><h2>История оповещений</h2><span class="muted">${esc(alertHist.total||0)} всего · хранятся последние 1000</span></div>
        <div class="tableWrap"><table><thead><tr><th>Время</th><th>Тип</th><th>Событие</th><th>Доставка</th></tr></thead><tbody>
          ${ahRows||'<tr><td colspan="4" class="empty">Оповещений пока не было</td></tr>'}
        </tbody></table></div>
      </div>
      <div class="panel"><div class="panelHead"><h2>Объявление пользователям</h2>${pill('только admin','pillAmber')}</div>
        <p class="muted" style="margin-top:0">Отправка от имени сервера: всем пользователям, только онлайн или как MOTD (сообщение дня при входе). Доступно только полному администратору.</p>
        <div class="formGrid">
          <label>Заголовок<input id="announceSubject" value="Объявление Hydra"/></label>
          <label>Кому<select id="announceMode"><option value="all">Всем пользователям</option><option value="online">Только онлайн</option><option value="motd">MOTD + онлайн</option></select></label>
          <label class="wide">Текст<textarea id="announceText" placeholder="Текст объявления (до 2000 символов, переносы строк поддерживаются)"></textarea></label>
        </div>
        <div class="rowActions" style="margin-top:10px"><button class="btn btnPrimary" id="announceSend">Отправить</button><button class="btn btnSm btnDanger" id="announceDeleteMotd">Удалить MOTD</button></div>
        <pre id="announceOut" class="muted" style="white-space:pre-wrap;margin:10px 0 0"></pre>
        <div class="muted" style="font-size:12px;margin-top:6px">Текущий MOTD: <span class="mono">${esc(motd?.ok?(motd.raw||'— пусто —').slice(0,300):'недоступен')}</span></div>
      </div>
      <div class="panel"><div class="panelHead"><h2>Активные сессии админки</h2><span class="muted">${sitems.length}</span></div>
        <div class="rowActions" style="padding:0 0 10px 0"><button class="btn btnDanger" id="revokeOtherSessions">Завершить другие сессии</button></div>
        <div class="tableWrap"><table><thead><tr><th>Пользователь</th><th>IP</th><th>Создана</th><th>Истекает</th><th>User-Agent</th><th></th></tr></thead><tbody>
          ${sitems.length?sitems.map(s=>`<tr><td>${esc(s.user||'')} <span class="muted">${esc(s.role||'admin')}</span>${s.current?' '+pill('current','pillGreen'):''}</td><td class="mono muted">${esc(s.ip||'—')}</td><td class="muted">${s.created?new Date(s.created).toLocaleString('ru-RU'):'—'}</td><td class="muted">${s.expires?new Date(s.expires).toLocaleString('ru-RU'):'—'}</td><td class="muted" style="max-width:260px;overflow:hidden;text-overflow:ellipsis">${esc(s.ua||'—')}</td><td>${s.current?'':`<button class="btn btnSm btnDanger" data-revoke-sid="${esc(s.sid)}">Отозвать</button>`}</td></tr>`).join(''):'<tr><td colspan="6" class="empty">Нет сессий</td></tr>'}
        </tbody></table></div>
        <div class="muted" style="margin-top:8px;font-size:12px">Пароль основного админа можно вынести из systemd в root-only файл через <span class="mono">ADMIN_PASSWORD_FILE</span>.</div>
      </div>
      <div class="panel"><div class="panelHead"><h2>Аккаунты админки и роли</h2><span class="muted">${aitems.length}</span></div>
        <div class="muted" style="font-size:12px">Роли: <b>viewer</b> — только чтение (без экспортов/бэкапов), <b>operator</b> — операции без удалений и смены паролей, <b>admin</b> — всё. Встроенный <span class="mono">admin</span> неудалим и всегда admin. TOTP включается настройкой ниже.</div>
        <div class="rowActions" style="padding:10px 0"><button class="btn btnPrimary" id="newAdminAccount">+ Аккаунт админки</button></div>
        <div class="tableWrap"><table><thead><tr><th>Пользователь</th><th>Роль</th><th>TOTP</th><th>Действия</th></tr></thead><tbody>
          ${aitems.length?aitems.map(u=>`<tr><td class="mono">${esc(u.user||'')}${u.builtin?' '+pill('встроенный','pillYellow'):''}</td><td>${pill(u.role||'viewer', u.role==='admin'?'pillGreen':(u.role==='operator'?'pillBlue':'pillAmber'))}</td><td>${u.totpEnabled?pill('вкл','pillGreen'):pill('выкл','pillYellow')}</td><td class="actions">${u.builtin?'':`<button class="btn btnSm" data-acct-password="${esc(u.user)}">Пароль</button> <button class="btn btnSm btnDanger" data-acct-delete="${esc(u.user)}">Удалить</button> `}${u.totpEnabled?`<button class="btn btnSm" data-acct-totp-disable="${esc(u.user)}">TOTP выкл</button>`:`<button class="btn btnSm" data-acct-totp-setup="${esc(u.user)}">TOTP настройка</button>`}</td></tr>`).join(''):'<tr><td colspan="4" class="empty">Нет аккаунтов</td></tr>'}
        </tbody></table></div>
        <pre id="acctOut" class="muted" style="white-space:pre-wrap;margin:10px 0 0"></pre>
      </div>`;
    const out = (v)=>{ const el=document.getElementById('maintOut'); if(el) el.textContent = typeof v==='string'?v:JSON.stringify(v,null,2); };
    document.getElementById('sendAlertTest')?.addEventListener('click', async()=>{ const el=document.getElementById('alertTestOut'); if(el) el.textContent='Отправляю...'; try{ const r=await apiFetch('/api/alerts/test',{method:'POST',headers:{'Content-Type':'application/json'},body:'{}'}); if(el) el.textContent=JSON.stringify(r,null,2); renderSettings(); }catch(e){ if(el) el.textContent='Ошибка: '+(e.message||e); } });
    document.getElementById('announceSend')?.addEventListener('click', async()=>{
      const outEl=document.getElementById('announceOut');
      const text=(document.getElementById('announceText')?.value||'').trim();
      const subject=(document.getElementById('announceSubject')?.value||'').trim()||'Объявление Hydra';
      const mode=document.getElementById('announceMode')?.value||'all';
      if(!text){ if(outEl) outEl.textContent='Введите текст объявления'; return; }
      const destLabel = mode==='all'?'всем пользователям':(mode==='online'?'только онлайн':'MOTD + онлайн');
      if(!confirm('Отправить объявление ('+destLabel+')?')) return;
      if(outEl) outEl.textContent='Отправляю...';
      try{ const r=await apiFetch('/api/announce',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({mode,subject,text})}); if(outEl) outEl.textContent='Готово: '+JSON.stringify(r); renderSettings(); }
      catch(e){ if(outEl) outEl.textContent='Ошибка: '+(e?.message||e); }
    });
    document.getElementById('announceDeleteMotd')?.addEventListener('click', async()=>{
      if(!confirm('Удалить текущий MOTD?')) return;
      const outEl=document.getElementById('announceOut');
      try{ const r=await apiFetch('/api/announce',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({mode:'motd_delete'})}); if(outEl) outEl.textContent='Готово: '+JSON.stringify(r); renderSettings(); }
      catch(e){ if(outEl) outEl.textContent='Ошибка: '+(e?.message||e); }
    });
    document.querySelectorAll('[data-restore-backup]').forEach(btn=>btn.addEventListener('click', async()=>{
      const name=btn.dataset.restoreBackup;
      const typed=prompt('Восстановить backup '+name+'? Это немедленно восстановит Mnesia-базу из файла (тем же механизмом, которым бэкап был создан). Введите RESTORE для подтверждения:','');
      if(typed!=='RESTORE') return;
      try{ const r=await apiFetch('/api/backup/restore',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({name,confirm:'RESTORE'})}); alert('Восстановление выполнено: '+JSON.stringify(r)); renderSettings(); }
      catch(e){ alert('Ошибка восстановления: '+(e?.message||e)); }
    }));
    document.getElementById('reloadConfig')?.addEventListener('click', async()=>{ out('Перечитываю конфиг ejabberd...'); try{ const r=await apiFetch('/api/ejabberd/reload-config',{method:'POST',headers:{'Content-Type':'application/json'},body:'{}'}); out('Готово: '+JSON.stringify(r)); }catch(e){ out('Ошибка: '+(e.message||e)); } });
    document.getElementById('doBackup')?.addEventListener('click', async()=>{ out('Создаю бэкап...'); try{ out(await apiFetch('/api/backup',{method:'POST',headers:{'Content-Type':'application/json'},body:'{}'})); renderSettings(); }catch(e){ out('Ошибка: '+(e.message||e)); } });
    document.getElementById('doExport')?.addEventListener('click', async()=>{ out('Экспорт...'); try{ out(await apiFetch('/api/export/snapshot',{method:'POST',headers:{'Content-Type':'application/json'},body:'{}'})); renderSettings(); }catch(e){ out('Ошибка: '+(e.message||e)); } });
    document.getElementById('mamPreview')?.addEventListener('click', async()=>{ try{ out(await apiFetch('/api/maintenance/mam/purge',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({dryRun:true,type:'all',days:30})})); }catch(e){ out('Ошибка: '+(e.message||e)); } });
    document.getElementById('mamPurge')?.addEventListener('click', async()=>{ const t=prompt('Удалить MAM старше 30 дней (all). Введите PURGE для подтверждения:',''); if(t!=='PURGE') return; try{ out(await apiFetch('/api/maintenance/mam/purge',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({dryRun:false,type:'all',days:30})})); }catch(e){ out('Ошибка: '+(e.message||e)); } });
    document.getElementById('offlinePreview')?.addEventListener('click', async()=>{ try{ out(await apiFetch('/api/maintenance/offline/purge',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({dryRun:true})})); }catch(e){ out('Ошибка: '+(e.message||e)); } });
    document.getElementById('offlinePurge')?.addEventListener('click', async()=>{ const t=prompt('Удалить expired offline messages. Введите PURGE для подтверждения:',''); if(t!=='PURGE') return; try{ out(await apiFetch('/api/maintenance/offline/purge',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({dryRun:false})})); }catch(e){ out('Ошибка: '+(e.message||e)); } });
    document.getElementById('revokeOtherSessions')?.addEventListener('click', async()=>{ if(!confirm('Завершить все другие сессии админки?')) return; await apiFetch('/api/admin/sessions/revoke',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({all_except_current:true})}); renderSettings(); });
    document.querySelectorAll('[data-revoke-sid]').forEach(btn=>btn.addEventListener('click', async()=>{ await apiFetch('/api/admin/sessions/revoke',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({sid:btn.getAttribute('data-revoke-sid')})}); renderSettings(); }));
    const acctOut=(v)=>{ const el=document.getElementById('acctOut'); if(el) el.textContent=typeof v==='string'?v:JSON.stringify(v,null,2); };
    document.getElementById('newAdminAccount')?.addEventListener('click', async()=>{
      const username=prompt('Имя аккаунта админки (3–32 символа: a-z, 0-9, _ . -)'); if(!username) return;
      const password=prompt('Пароль (минимум 8 символов)'); if(!password) return;
      const role=prompt('Роль: viewer / operator / admin','viewer'); if(!role) return;
      try{ acctOut(await apiFetch('/api/admin/accounts',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({username:username.trim().toLowerCase(),password,role:role.trim().toLowerCase()})})); renderSettings(); }catch(e){ acctOut('Ошибка: '+(e.message||e)); }
    });
    document.querySelectorAll('[data-acct-password]').forEach(btn=>btn.addEventListener('click', async()=>{
      const user=btn.getAttribute('data-acct-password');
      const password=prompt('Новый пароль для '+user+' (минимум 8 символов)'); if(!password) return;
      try{ acctOut(await apiFetch('/api/admin/accounts/'+encodeURIComponent(user)+'/password',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({password})})); }catch(e){ acctOut('Ошибка: '+(e.message||e)); }
    }));
    document.querySelectorAll('[data-acct-delete]').forEach(btn=>btn.addEventListener('click', async()=>{
      const user=btn.getAttribute('data-acct-delete');
      if(!confirm('Удалить аккаунт админки '+user+'? Его сессии будут отозваны.')) return;
      try{ acctOut(await apiFetch('/api/admin/accounts/'+encodeURIComponent(user),{method:'DELETE'})); renderSettings(); }catch(e){ acctOut('Ошибка: '+(e.message||e)); }
    }));
    document.querySelectorAll('[data-acct-totp-setup]').forEach(btn=>btn.addEventListener('click', async()=>{
      const user=btn.getAttribute('data-acct-totp-setup');
      try{
        const r=await apiFetch('/api/admin/accounts/'+encodeURIComponent(user)+'/totp/setup',{method:'POST',headers:{'Content-Type':'application/json'},body:'{}'});
        acctOut('Секрет TOTP для '+user+': '+r.secret+'\nURL: '+r.otpauthUrl+'\nДобавьте секрет в приложение-аутентификатор и введите код ниже.');
        const code=prompt('Код из аутентификатора для '+user+':'); if(!code) return;
        acctOut(await apiFetch('/api/admin/accounts/'+encodeURIComponent(user)+'/totp/verify',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({code:code.trim()})}));
        renderSettings();
      }catch(e){ acctOut('Ошибка: '+(e.message||e)); }
    }));
    document.querySelectorAll('[data-acct-totp-disable]').forEach(btn=>btn.addEventListener('click', async()=>{
      const user=btn.getAttribute('data-acct-totp-disable');
      const code=prompt('Текущий TOTP-код для отключения '+user+':'); if(!code) return;
      try{ acctOut(await apiFetch('/api/admin/accounts/'+encodeURIComponent(user)+'/totp/disable',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({code:code.trim()})})); renderSettings(); }catch(e){ acctOut('Ошибка: '+(e.message||e)); }
    }));
  }

  function jsonPanel(title,value){
    return `<div class="panel"><div class="panelHead"><h2>${esc(title)}</h2></div><pre style="white-space:pre-wrap; overflow:auto; max-height:420px">${esc(JSON.stringify(value ?? [],null,2))}</pre></div>`;
  }

  async function renderAcl(){
    if(!$content) return;
    renderLoading('ACL / права'); let d={};
    try { d=await fetchAdminJson('/api/acl'); } catch(e){ pageError('ACL / права',e); return; }
    const valText=(v)=> Array.isArray(v) ? v.join(', ') : (v && typeof v==='object' ? JSON.stringify(v) : String(v ?? ''));
    const aclObj=(d.acl && typeof d.acl==='object' && !Array.isArray(d.acl)) ? d.acl : {};
    const aclRows=Object.entries(aclObj).flatMap(([name,def])=>{
      const entries=(def && typeof def==='object' && !Array.isArray(def)) ? Object.entries(def) : [['значение', def]];
      return entries.map(([type,val])=>`<tr><td class="mono"><strong>${esc(name)}</strong></td><td class="mono">${esc(type)}</td><td class="mono" style="font-size:12px">${esc(valText(val)||'—')}</td></tr>`);
    }).join('');
    const arObj=(d.access_rules && typeof d.access_rules==='object' && !Array.isArray(d.access_rules)) ? d.access_rules : {};
    const arRows=Object.entries(arObj).flatMap(([rule,def])=>{
      const entries=(def && typeof def==='object' && !Array.isArray(def)) ? Object.entries(def) : [['', def]];
      return entries.map(([act,acl])=>`<tr><td class="mono"><strong>${esc(rule)}</strong></td><td>${act==='deny'?pill('deny','pillRed'):act==='allow'?pill('allow','pillGreen'):esc(act)}</td><td class="mono">${esc(valText(acl))}</td></tr>`);
    }).join('');
    const apObj=(d.api_permissions && typeof d.api_permissions==='object' && !Array.isArray(d.api_permissions)) ? d.api_permissions : {};
    const apRows=Object.entries(apObj).map(([group,def])=>{
      const o=(def && typeof def==='object' && !Array.isArray(def)) ? def : {};
      return `<tr><td class="mono">${esc(group)}</td><td class="mono">${esc(valText(o.from)||'—')}</td><td>${esc(valText(o.who)||'—')}</td><td class="mono" style="font-size:12px">${esc(valText(o.what)||'—')}</td></tr>`;
    }).join('');
    $content.innerHTML=`
      <div class="pageHead"><div><h1>ACL / права</h1><p>Списки доступа (ACL), правила доступа и разрешения API из конфига ejabberd. Только чтение, секреты вычищаются.</p></div><div class="rowActions"><button class="btn" id="aclRefresh">Обновить</button></div></div>
      <div class="panel"><div class="panelHead"><h2>ACL — списки доступа</h2><span class="muted">${Object.keys(aclObj).length}</span></div>
        <div class="tableWrap"><table><thead><tr><th>Имя</th><th>Тип</th><th>Значение</th></tr></thead><tbody>${aclRows||'<tr><td colspan="3" class="empty">Нет записей ACL</td></tr>'}</tbody></table></div></div>
      <div class="panel"><div class="panelHead"><h2>Правила доступа (access_rules)</h2><span class="muted">${Object.keys(arObj).length}</span></div>
        <div class="tableWrap"><table><thead><tr><th>Правило</th><th>Действие</th><th>ACL</th></tr></thead><tbody>${arRows||'<tr><td colspan="3" class="empty">Нет правил доступа</td></tr>'}</tbody></table></div></div>
      <div class="panel"><div class="panelHead"><h2>Разрешения API (api_permissions)</h2><span class="muted">${Object.keys(apObj).length}</span></div>
        <div class="tableWrap"><table><thead><tr><th>Группа команд</th><th>Откуда</th><th>Кто</th><th>Что</th></tr></thead><tbody>${apRows||'<tr><td colspan="4" class="empty">Нет разрешений API</td></tr>'}</tbody></table></div></div>`;
    document.getElementById('aclRefresh')?.addEventListener('click', renderAcl);
  }

  async function renderSessions(){
    if(!$content) return;
    renderLoading('Сессии');
    let sessions=[]; let loadError='';
    try {
      const data=await apiFetch('/api/sessions');
      sessions=Array.isArray(data) ? data : [];
    } catch(e){ loadError=e?.message || String(e); }
    if(loadError){
      $content.innerHTML=`<div class="pageHead"><div><h1>Сессии</h1><p>Активные XMPP-сессии ejabberd.</p></div></div><div class="empty">Не удалось загрузить сессии: ${esc(loadError)}</div>`;
      return;
    }
    const rows=sessions.map(s=>{
      const jid=s.jid || (s.fullJid||'').split('/')[0] || '';
      const resource=s.resource || (s.fullJid||'').split('/').slice(1).join('/') || '';
      const fullJid=s.fullJid || (jid + (resource?'/'+resource:''));
      return {s,jid,resource,fullJid,user:s.user||jid.split('@')[0]||'',host:s.host||(jid.split('@')[1]||'')||''};
    });
    $content.innerHTML=`
      <div class="pageHead"><div><h1>Сессии</h1><p>Активные подключения: JID, resource, IP, presence, uptime, node. Содержимое сообщений не показывается.</p></div><button class="btn" id="refreshSessions">Обновить</button></div>
      <div class="panel">
        <div class="toolbar"><input id="sessionFilter" placeholder="Фильтр по JID, resource, IP, node"/><button class="btn" id="applySessionFilter">Применить</button>${pill(sessions.length+' session(s)','pillGreen')}</div>
        <div class="tableWrap"><table>
          <thead><tr><th>JID</th><th>Resource</th><th>IP</th><th class="right">Port</th><th class="right">Priority</th><th>Show</th><th>Status</th><th>Uptime</th><th>Node</th><th>Connection</th><th class="right">Действия</th></tr></thead>
          <tbody id="sessionRows">
          ${rows.length?rows.map(({s,jid,resource,fullJid,user,host})=>`<tr data-jid="${esc(jid)}" data-user="${esc(user)}" data-host="${esc(host)}" data-resource="${esc(resource)}" data-full-jid="${esc(fullJid)}">
            <td class="mono"><strong>${esc(jid||'—')}</strong><div class="sub">${esc(fullJid)}</div></td>
            <td>${esc(resource||'—')}</td>
            <td class="mono">${esc(s.ip||'—')}</td>
            <td class="right mono">${esc(s.port ?? '—')}</td>
            <td class="right mono">${esc(s.priority ?? '—')}</td>
            <td>${s.show?pill(s.show,'pillBlue'):'—'}</td>
            <td>${esc(s.status||'')}</td>
            <td>${s.uptime == null ? '—' : fmtUptime(s.uptime)}</td>
            <td class="mono muted">${esc(s.node||'—')}</td>
            <td>${esc(s.connection||'—')}</td>
            <td class="actions"><button class="btn btnSm" data-act="kick_session">Отключить сессию</button> <button class="btn btnSm btnDanger" data-act="kick_user">Отключить пользователя</button></td>
          </tr>`).join(''):'<tr><td colspan="11" class="empty">Нет активных сессий</td></tr>'}
          </tbody></table></div></div>`;
    document.getElementById('refreshSessions')?.addEventListener('click', renderSessions);
    document.getElementById('applySessionFilter')?.addEventListener('click',()=>{
      const q=(document.getElementById('sessionFilter')?.value||'').toLowerCase();
      document.querySelectorAll('#sessionRows tr[data-jid]').forEach(r=>{ r.style.display=r.textContent.toLowerCase().includes(q)?'':'none'; });
    });
    document.querySelectorAll('#sessionRows [data-act]').forEach(b=>b.addEventListener('click',async()=>{
      const row=b.closest('tr'); if(!row) return; const act=b.dataset.act;
      const jid=row.dataset.jid||''; const user=row.dataset.user||jid.split('@')[0]||''; const host=row.dataset.host||(jid.split('@')[1]||'')||''; const resource=row.dataset.resource||'';
      const fullJid=row.dataset.fullJid||(jid + (resource?'/'+resource:''));
      async function postSession(action,payload){
        try {
          const result=await apiFetch('/api/sessions/'+action,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(payload)});
          if(!result.ok){ alert('Не удалось выполнить '+action+': '+(result.error||'failed')); return false; }
          return true;
        } catch(e){ alert('Не удалось выполнить '+action+': '+(e?.message||e)); return false; }
      }
      if(act==='kick_user'){
        if(!jid || !user) return; if(!confirm('Отключить пользователя '+jid+'? Будут закрыты все сессии.')) return;
        if(await postSession('kick_user',{jid,user,host})) renderSessions(); return;
      }
      if(act==='kick_session'){
        if(!jid || !user || !resource) return; if(!confirm('Отключить сессию '+fullJid+'?')) return;
        const reason=prompt('Причина отключения')||'admin panel';
        if(await postSession('kick_session',{jid,user,host,resource,reason})) renderSessions();
      }
    }));
  }

  let pdnsState = { zone: '', q: '', type: '', offset: 0, limit: 50 };

  async function renderPowerdns(){
    if(!$content) return;
    renderLoading('DNS / PowerDNS');
    let status=null, zones=[], health=null, loadError='';
    try { status=await apiFetch('/api/powerdns/status'); } catch(e){ loadError=e?.message||String(e); }
    try { const d=await apiFetch('/api/powerdns/zones'); zones=d.items||[]; } catch(e){ if(!loadError) loadError=e?.message||String(e); }
    try { health=await apiFetch('/api/powerdns/health'); } catch(e){ if(!loadError) loadError=e?.message||String(e); }
    if(health && Array.isArray(health.items) && health.items.length && !zones.length) zones=health.items;
    const healthByName={};
    (health?.items||[]).forEach(h=>{ if(h && h.name) healthByName[h.name]=h; });
    zones=zones.map(z=>Object.assign({}, z, healthByName[z.name] ? {rrsetsCount: healthByName[z.name].rrsets, delegated: healthByName[z.name].delegated, delegation: healthByName[z.name].delegation, expectedRecords: healthByName[z.name].expectedRecords, parent: healthByName[z.name].parent} : {}));
    if(!pdnsState.zone && zones.length) pdnsState.zone=zones[0].name;
    let zoneData=null;
    if(pdnsState.zone){
      const zq=new URLSearchParams();
      if(pdnsState.q) zq.set('q', pdnsState.q);
      if(pdnsState.type) zq.set('type', pdnsState.type);
      zq.set('offset', String(pdnsState.offset||0));
      zq.set('limit', String(pdnsState.limit||50));
      try { zoneData=await apiFetch('/api/powerdns/zones/'+encodeURIComponent(pdnsState.zone)+(zq.toString()?('?'+zq.toString()):'')); pdnsState.zone=zoneData.name||pdnsState.zone; }
      catch(e){ if(!loadError) loadError=e?.message||String(e); }
    }
    const rrsets=zoneData?.rrsets||[];
    const zoneName=(zoneData?.name||pdnsState.zone||'').replace(/\.$/,'');
    const relName=(fqdn)=>{ const n=(fqdn||'').replace(/\.$/,''); if(!n||n===zoneName) return '@'; if(zoneName && n.endsWith('.'+zoneName)) return n.slice(0,-zoneName.length-1); return n; };
    const stPill = status && status.ok ? pill('online · PowerDNS '+(status.version||''),'pillGreen') : pill('offline','pillRed');
    const totalRrsets = zoneData?.totalRrsets ?? rrsets.length;
    const totalAllRrsets = zoneData?.totalAllRrsets ?? totalRrsets;
    const typeCounts = zoneData?.typeCounts || {};
    const watcher = health?.watcher || null;
    const watcherZones = watcher?.zones || {};
    const notDelegated = (health?.items||[]).filter(h=>h.delegated===false);
    const delegationPill = (z)=> z.delegated===true ? pill('делегирована','pillGreen') : (z.delegated===false ? pill('нет NS в родителе','pillAmber') : pill('у регистратора','pillBlue'));
    const watcherRow = (kind, label) => { const w=watcherZones[kind]||{}; const when=w.lastSyncAt?new Date(w.lastSyncAt).toLocaleString('ru-RU'):'ещё не было'; const st=w.lastStatus?pill(w.lastStatus, w.lastStatus==='ok'||w.lastStatus==='empty'?'pillGreen':'pillRed'):'—'; return `<tr><td><strong>${esc(label)}</strong><div class="sub mono muted">${esc(w.zone||'')}</div></td><td>${esc(when)}</td><td>${esc(w.lastAction||'—')} · ${esc(w.lastCount??0)} зап.</td><td>${st}${w.lastError?`<div class="sub mono" style="color:var(--red,#e05c5c)">${esc(w.lastError)}</div>`:''}</td></tr>`; };
    async function pdnsPost(action, payload){
      try {
        const r=await apiFetch(action,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(payload||{})});
        return r;
      } catch(e){ alert('Ошибка: '+(e?.message||e)); return null; }
    }
    $content.innerHTML=`
      <div class="pageHead"><div><h1>DNS / PowerDNS</h1><p>Authoritative-сервер на этом хосте (порт 53). Зоны: <span class="mono">hydrachat.online</span> (основной домен; панель — <span class="mono">panel.hydrachat.online</span>), внешние ссылки <span class="mono">&lt;имя&gt;.channel.hydrachat.online</span>, <span class="mono">&lt;пользователь&gt;.member.hydrachat.online</span>, <span class="mono">&lt;бот&gt;.bot.hydrachat.online</span>, <span class="mono">&lt;приложение&gt;.app.hydrachat.online</span> (A-записи создаются автоматически), <span class="mono">panel.h2onetwork.pro</span>, <span class="mono">cluster.h2onetwork.pro</span>, <span class="mono">12o4.space</span> — NS <span class="mono">ns1/ns2.h2onetwork.pro</span> уже указывают сюда. Изменения записей применяются сразу; делегирование делается в родительской зоне/у регистратора.</p></div>
        <div class="rowActions"><button class="btn" id="pdnsRefresh">Обновить</button><button class="btn" id="pdnsReload">Reload всех зон (notify)</button></div></div>
      ${loadError?`<div class="empty">Ошибка загрузки: ${esc(loadError)}</div>`:''}
      <div class="panel"><div class="toolbar">${stPill}<span class="mono muted">API: ${esc(status?.apiUrl||'—')}</span><span class="muted">ключ: ${status?.configured?'настроен':'не настроен'}</span></div></div>
      <div class="panel">
        <h2 style="margin:0 0 8px">Делегирование и DNSSEC</h2>
        ${health?`<p class="muted" style="margin:0 0 10px">Зон: ${esc(health.total??'—')} · делегировано в родительской зоне: ${esc(health.delegatedCount??0)} · без делегирования: ${esc((health.notDelegated||[]).length)} · DNSSEC включён: ${esc((health.dnssecOn||[]).length?health.dnssecOn.join(', '):'нигде')}.</p>
        ${notDelegated.length?notDelegated.map(h=>`<div style="margin-bottom:12px"><div><strong class="mono">${esc(h.name)}</strong> <span class="muted">— добавить NS-записи в родительскую зону <span class="mono">${esc(h.parent||'')}</span>:</span></div><pre style="white-space:pre-wrap;background:rgba(0,0,0,.18);padding:10px 12px;border-radius:10px;overflow:auto;font-size:12px">${esc((h.expectedRecords||[]).join('\n'))}</pre><button class="btn btnSm" data-copy-ns="${esc(h.name)}">Копировать NS-записи</button></div>`).join(''):'<p class="muted" style="margin:0">Все подзоны, чья родительская зона хостится здесь, делегированы ✓. Для корневых зон NS указываются у регистратора.</p>'}`:'<p class="muted" style="margin:0">Данные о делегировании недоступны.</p>'}
      </div>
      <div class="panel">
        <div class="panelHead"><h2>Авто-синхронизация внешних ссылок (watcher)</h2><button class="btn btnSm" id="pdnsResync">Синхронизировать сейчас</button></div>
        <p class="muted" style="margin:0 0 10px">Watchers создаёт A-записи <span class="mono">&lt;пользователь&gt;.member…</span>, <span class="mono">&lt;комната&gt;.channel…</span> и <span class="mono">&lt;бот&gt;.bot…</span> сам, при появлении сущностей в любом клиенте. Зона <span class="mono">app.…</span> статична.</p>
        <div class="tableWrap"><table><thead><tr><th>Тип ссылок</th><th>Последняя синхронизация</th><th>Действие</th><th>Статус</th></tr></thead><tbody>
        ${watcherRow('member','Пользователи')}${watcherRow('channel','Комнаты')}${watcherRow('bot','Боты')}
        </tbody></table></div>
      </div>
      <div class="panel">
        <h2 style="margin:0 0 8px">Зоны</h2>
        <div class="tableWrap"><table>
          <thead><tr><th>Зона</th><th>Тип</th><th class="right">Serial</th><th class="right">Записей</th><th>Делегирование</th><th>DNSSEC</th><th class="right">Действия</th></tr></thead>
          <tbody>${zones.length?zones.map(z=>`<tr>
            <td class="mono"><strong>${esc(z.name||'—')}</strong></td><td>${esc(z.kind||'—')}</td>
            <td class="right mono">${esc(z.serial ?? '—')}</td><td class="right mono">${esc(z.rrsetsCount ?? '—')}</td><td>${delegationPill(z)}</td><td>${z.dnssec?pill('on','pillGreen'):pill('off')}</td>
            <td class="actions"><button class="btn btnSm" data-zone-act="open" data-zone="${esc(z.name)}">Записи</button> <button class="btn btnSm" data-zone-act="notify" data-zone="${esc(z.name)}">Notify</button> <button class="btn btnSm btnDanger" data-zone-act="delete" data-zone="${esc(z.name)}">Удалить зону</button></td>
          </tr>`).join(''):'<tr><td colspan="7" class="empty">Зон нет</td></tr>'}
          </tbody></table></div>
        <div class="formGrid" style="margin-top:12px">
          <label>Новая зона<input id="pdnsNewZone" placeholder="example.space"/></label>
          <label>Nameservers (через запятую)<input id="pdnsNewNs" value="ns1.h2onetwork.pro., ns2.h2onetwork.pro."/></label>
          <label>Шаблон<select id="pdnsNewTemplate"><option value="">Обычная зона</option><option value="external-link">Внешние ссылки (wildcard A, SOA min 600)</option></select></label>
        </div>
        <div style="margin-top:10px"><button class="btn btnPrimary" id="pdnsCreateZone">Создать зону</button></div>
      </div>
      <div class="panel">
        <h2 style="margin:0 0 8px">Записи ${zoneName?`— <span class="mono">${esc(zoneName)}</span>`:''}</h2>
        <div class="toolbar" style="flex-wrap:wrap">
          <select id="pdnsZoneSelect">${zones.map(z=>`<option value="${esc(z.name)}" ${z.name===pdnsState.zone?'selected':''}>${esc(z.name)}</option>`).join('')}</select>
          <input id="pdnsRecQ" placeholder="Поиск по имени, типу, значению" value="${esc(pdnsState.q||'')}" style="flex:1;min-width:180px"/>
          <select id="pdnsRecTypeFilter"><option value="" ${!pdnsState.type?'selected':''}>Все типы</option>${[...new Set([...Object.keys(typeCounts), pdnsState.type].filter(Boolean))].sort().map(t=>`<option value="${esc(t)}" ${t===(pdnsState.type||'')?'selected':''}>${esc(t)} (${esc(typeCounts[t]??0)})</option>`).join('')}</select>
          <select id="pdnsRecLimit">${[50,100,250].map(n=>`<option value="${n}" ${n===(pdnsState.limit||50)?'selected':''}>${n} / стр.</option>`).join('')}</select>
          <button class="btn btnSm btnPrimary" id="pdnsRecApply">Применить</button>
          ${(pdnsState.q||pdnsState.type)?'<button class="btn btnSm" id="pdnsRecReset">Сбросить фильтр</button>':''}
          ${zoneData?pill('serial '+(zoneData.serial??'—'),'pillBlue'):''}${zoneData?`<a class="btn btnSm" href="/api/powerdns/zones/${encodeURIComponent(pdnsState.zone)}/bind">Скачать зону (BIND)</a>`:''}
        </div>
        <p class="muted" style="margin:0 0 8px;font-size:12px">Показано ${rrsets.length?(pdnsState.offset+1):0}–${pdnsState.offset+rrsets.length} из ${totalRrsets} совпадений · всего RRset в зоне: ${totalAllRrsets}</p>
        <div class="tableWrap"><table>
          <thead><tr><th>Имя</th><th>Тип</th><th class="right">TTL</th><th>Значения</th><th class="right">Действия</th></tr></thead>
          <tbody>${rrsets.length?rrsets.map((rr,i)=>`<tr>
            <td class="mono">${esc(relName(rr.name))}<div class="sub mono muted">${esc(rr.name||'')}</div></td>
            <td>${pill(esc(rr.type||'—'),'pillBlue')}</td>
            <td class="right mono">${esc(rr.ttl ?? '—')}</td>
            <td class="mono">${(rr.records||[]).map(r=>esc(r.content||'')).join('<br>')}</td>
            <td class="actions">${rr.type==='SOA'
              ? '<span class="muted">SOA защищена</span>'
              : `<button class="btn btnSm" data-rr-act="edit" data-rr-idx="${i}">Изменить</button> <button class="btn btnSm btnDanger" data-rr-act="delete" data-rr-idx="${i}">Удалить</button>`}
            </td>
          </tr>`).join(''):`<tr><td colspan="5" class="empty">${(pdnsState.q||pdnsState.type)?'Нет записей по текущему фильтру':'Нет записей в зоне (выберите зону сверху)'}</td></tr>`}
          </tbody></table></div>
        <div class="toolbar" style="padding-top:10px">
          <button class="btn btnSm" id="pdnsRecPrev" ${pdnsState.offset<=0?'disabled':''}>‹ Назад</button>
          <button class="btn btnSm" id="pdnsRecNext" ${(pdnsState.offset+rrsets.length)>=totalRrsets?'disabled':''}>Вперёд ›</button>
          <span class="muted">Страница ${Math.floor((pdnsState.offset||0)/(pdnsState.limit||50))+1}</span>
        </div>
        <div class="formGrid" style="margin-top:12px">
          <label>Имя (@ = корень зоны)<input id="pdnsRecName" placeholder="www"/></label>
          <label>Тип записи<select id="pdnsRecType">${['A','AAAA','CNAME','MX','TXT','NS','SRV','CAA','PTR','DS','TLSA','SSHFP','NAPTR','SVCB','HTTPS'].map(t=>`<option>${t}</option>`).join('')}</select></label>
          <label>TTL (сек)<input id="pdnsRecTtl" type="number" value="3600" min="60" max="604800"/></label>
          <label class="wide">Значения — одно на строку (для MX: &quot;10 mail.example.space.&quot;)<textarea id="pdnsRecContents" placeholder="201.8.90.241"></textarea></label>
        </div>
        <div style="margin-top:10px;display:flex;gap:8px;flex-wrap:wrap">
          <button class="btn btnPrimary" id="pdnsSaveRec">Сохранить запись</button>
          <button class="btn btnDanger" id="pdnsDeleteRec">Удалить этот RRset</button>
        </div>
        <p class="muted" style="margin-top:10px;font-size:12px">Сохранить = заменить весь набор значений для пары «имя + тип». SOA редактировать нельзя. После правок для secondaries используйте Notify/Reload.</p>
        <div id="pdnsHistoryBox" style="margin-top:14px;border-top:1px solid var(--border);padding-top:10px">
          <div class="muted" style="margin-bottom:6px">История изменений зоны — снапшоты состояния перед правками записей и удалением зоны (последние 50)</div>
          <div id="pdnsHistoryList"><span class="muted">Загрузка…</span></div>
          <pre id="pdnsHistoryDiff" class="mono" style="white-space:pre-wrap;overflow:auto;max-height:260px;margin:8px 0 0;font-size:12px"></pre>
        </div>
      </div>`;
    (async()=>{
      const box=document.getElementById('pdnsHistoryList'); if(!box || !pdnsState.zone) return;
      const diffPre=document.getElementById('pdnsHistoryDiff');
      let hd={items:[]};
      try{ hd=await apiFetch('/api/powerdns/zones/'+encodeURIComponent(pdnsState.zone)+'/history'); }
      catch(e){ box.innerHTML='<span class="muted">Не удалось загрузить историю: '+esc(e?.message||e)+'</span>'; return; }
      const items=hd.items||[];
      if(!items.length){ box.innerHTML='<span class="muted">Снапшотов пока нет — появятся после первого изменения записей этой зоны через панель.</span>'; return; }
      box.innerHTML=`<div class="tableWrap"><table><thead><tr><th>Когда</th><th>Кто</th><th>Действие</th><th class="right">Записей</th><th class="right">Serial</th><th class="right">Действия</th></tr></thead><tbody>${items.map(h=>`<tr><td class="muted">${h.ts?new Date(h.ts).toLocaleString('ru-RU'):'—'}</td><td>${esc(h.actor||'—')}</td><td class="mono">${esc(h.action||'—')}</td><td class="right">${esc(h.rrsets??'—')}</td><td class="right mono">${esc(h.serial??'—')}</td><td class="right"><button class="btn btnSm" data-hist-diff="${esc(h.id)}">Diff</button> <button class="btn btnSm btnDanger" data-hist-roll="${esc(h.id)}">Откатить</button></td></tr>`).join('')}</tbody></table></div>`;
      box.querySelectorAll('[data-hist-diff]').forEach(b=>b.addEventListener('click', async()=>{
        if(!diffPre) return; diffPre.textContent='Загружаю diff…';
        try{
          const det=await apiFetch('/api/powerdns/zones/'+encodeURIComponent(pdnsState.zone)+'/history/'+encodeURIComponent(b.dataset.histDiff));
          const df=det.diff||{}; const out=[];
          if(!df.zoneExists) out.push('Зоны сейчас нет (откат пересоздаст её из снапшота).');
          out.push('Добавлено сейчас (нет в снапшоте): '+(df.addedCount??0));
          (df.added||[]).forEach(r=>out.push('  + '+r.name+' '+r.type+' → '+(r.contents||[]).join(', ')));
          out.push('Удалено сейчас (есть в снапшоте): '+(df.removedCount??0));
          (df.removed||[]).forEach(r=>out.push('  − '+r.name+' '+r.type+' → '+(r.contents||[]).join(', ')));
          out.push('Изменено: '+(df.changedCount??0));
          (df.changed||[]).forEach(r=>out.push('  ~ '+r.name+' '+r.type+': ['+(r.before||[]).join(', ')+'] → ['+(r.after||[]).join(', ')+']'));
          if(!(df.addedCount||df.removedCount||df.changedCount)) out.push('Отличий от снапшота нет.');
          diffPre.textContent=out.join('\n');
        }catch(e){ diffPre.textContent='Ошибка diff: '+(e?.message||e); }
      }));
      box.querySelectorAll('[data-hist-roll]').forEach(b=>b.addEventListener('click', async()=>{
        const typed=prompt('Откатить зону '+pdnsState.zone.replace(/\.$/,'')+' к выбранному снапшоту? Текущее состояние предварительно сохранится как pre-rollback. Введите ROLLBACK для подтверждения:','');
        if(typed!=='ROLLBACK') return;
        try{ const r=await apiFetch('/api/powerdns/zones/'+encodeURIComponent(pdnsState.zone)+'/history/'+encodeURIComponent(b.dataset.histRoll)+'/rollback',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({confirm:'ROLLBACK'})}); alert('Откат выполнен: '+JSON.stringify(r)); renderPowerdns(); }
        catch(e){ alert('Ошибка отката: '+(e?.message||e)); }
      }));
    })();
    document.getElementById('pdnsRefresh')?.addEventListener('click', renderPowerdns);
    document.getElementById('pdnsReload')?.addEventListener('click', async()=>{
      if(!confirm('Отправить notify по всем зонам?')) return;
      const r=await pdnsPost('/api/powerdns/reload',{});
      if(r) { alert('Notify отправлен: '+(r.notified||[]).length+' зон(ы)'+((r.failed||[]).length?(', ошибок: '+(r.failed||[]).join(', ')):'')); renderPowerdns(); }
    });
    document.getElementById('pdnsCreateZone')?.addEventListener('click', async()=>{
      const name=(document.getElementById('pdnsNewZone')?.value||'').trim();
      const ns=(document.getElementById('pdnsNewNs')?.value||'').split(',').map(s=>s.trim()).filter(Boolean);
      const template=(document.getElementById('pdnsNewTemplate')?.value||'').trim();
      if(!name) return;
      if(!confirm('Создать зону '+name+(template?' по шаблону «'+template+'»':'')+'?')) return;
      const r=await pdnsPost('/api/powerdns/zones',{name, nameservers: ns.length?ns:undefined, template: template||undefined});
      if(r){ pdnsState.zone=name; pdnsState.q=''; pdnsState.type=''; pdnsState.offset=0; renderPowerdns(); }
    });
    document.getElementById('pdnsZoneSelect')?.addEventListener('change', e=>{ pdnsState.zone=e.target.value; pdnsState.q=''; pdnsState.type=''; pdnsState.offset=0; renderPowerdns(); });
    const pdnsApplyFilters=(refocus)=>{
      pdnsState.q=(document.getElementById('pdnsRecQ')?.value||'').trim();
      pdnsState.type=(document.getElementById('pdnsRecTypeFilter')?.value||'').trim();
      pdnsState.limit=parseInt(document.getElementById('pdnsRecLimit')?.value||'50',10)||50;
      pdnsState.offset=0;
      if(refocus) window.__pdnsRefocusRecQ=true;
      renderPowerdns();
    };
    document.getElementById('pdnsRecApply')?.addEventListener('click', ()=>pdnsApplyFilters(false));
    document.getElementById('pdnsRecTypeFilter')?.addEventListener('change', ()=>pdnsApplyFilters(false));
    document.getElementById('pdnsRecLimit')?.addEventListener('change', ()=>pdnsApplyFilters(false));
    document.getElementById('pdnsRecReset')?.addEventListener('click', ()=>{ pdnsState.q=''; pdnsState.type=''; pdnsState.offset=0; renderPowerdns(); });
    document.getElementById('pdnsRecPrev')?.addEventListener('click', ()=>{ pdnsState.offset=Math.max(0,(pdnsState.offset||0)-(pdnsState.limit||50)); renderPowerdns(); });
    document.getElementById('pdnsRecNext')?.addEventListener('click', ()=>{ pdnsState.offset=(pdnsState.offset||0)+(pdnsState.limit||50); renderPowerdns(); });
    const pdnsRecQEl=document.getElementById('pdnsRecQ');
    pdnsRecQEl?.addEventListener('keydown', e=>{ if(e.key==='Enter'){ e.preventDefault(); pdnsApplyFilters(false); } });
    pdnsRecQEl?.addEventListener('input', ()=>{
      if(window.__pdnsSearchTimer) clearTimeout(window.__pdnsSearchTimer);
      window.__pdnsSearchTimer=setTimeout(()=>pdnsApplyFilters(true), 500);
    });
    document.getElementById('pdnsResync')?.addEventListener('click', async()=>{
      if(!confirm('Запустить полную синхронизацию внешних DNS-ссылок сейчас?')) return;
      const r=await pdnsPost('/api/powerdns/watcher/resync',{});
      if(r){ const c=r.counts||{}; alert('Синхронизация завершена: member='+ (c.member??'—') +', channel='+(c.channel??'—')+', bot='+(c.bot??'—')); renderPowerdns(); }
    });
    document.querySelectorAll('[data-copy-ns]').forEach(b=>b.addEventListener('click', async()=>{
      const h=(health?.items||[]).find(x=>x.name===b.dataset.copyNs);
      const text=h?((h.expectedRecords||[]).join('\n')):'';
      if(!text) return;
      const okCopy=await copyText(text);
      alert(okCopy?'NS-записи скопированы в буфер обмена':'Не удалось скопировать — выделите текст вручную');
    }));
    document.querySelectorAll('[data-zone-act]').forEach(b=>b.addEventListener('click', async()=>{
      const zone=b.dataset.zone, act=b.dataset.zoneAct;
      if(act==='open'){ pdnsState.zone=zone; pdnsState.q=''; pdnsState.type=''; pdnsState.offset=0; renderPowerdns(); return; }
      if(act==='notify'){ if(await pdnsPost('/api/powerdns/zones/'+encodeURIComponent(zone)+'/notify',{})) renderPowerdns(); return; }
      if(act==='delete'){
        if(!confirm('Удалить зону '+zone+' с этого сервера? Делегирование в родительской зоне нужно снять отдельно.')) return;
        try { await apiFetch('/api/powerdns/zones/'+encodeURIComponent(zone),{method:'DELETE'}); if(pdnsState.zone===zone){ pdnsState.zone=''; pdnsState.q=''; pdnsState.type=''; pdnsState.offset=0; } renderPowerdns(); }
        catch(e){ alert('Ошибка: '+(e?.message||e)); }
      }
    }));
    const rrsetUrl=()=>'/api/powerdns/zones/'+encodeURIComponent(pdnsState.zone)+'/rrset';
    const readForm=()=>({
      name:(document.getElementById('pdnsRecName')?.value||'').trim(),
      type:(document.getElementById('pdnsRecType')?.value||'A').trim(),
      ttl:parseInt(document.getElementById('pdnsRecTtl')?.value||'3600',10),
      contents:(document.getElementById('pdnsRecContents')?.value||'').split('\n').map(s=>s.trim()).filter(Boolean),
    });
    document.getElementById('pdnsSaveRec')?.addEventListener('click', async()=>{
      if(!pdnsState.zone) return;
      const f=readForm();
      if(!f.contents.length){ alert('Укажите хотя бы одно значение'); return; }
      if(await pdnsPost(rrsetUrl(),{action:'replace',...f})) renderPowerdns();
    });
    document.getElementById('pdnsDeleteRec')?.addEventListener('click', async()=>{
      if(!pdnsState.zone) return;
      const f=readForm();
      if(!confirm('Удалить RRset '+f.type+' для «'+(f.name||'@')+'» в зоне '+pdnsState.zone+'?')) return;
      if(await pdnsPost(rrsetUrl(),{action:'delete',name:f.name,type:f.type,ttl:f.ttl})) renderPowerdns();
    });
    document.querySelectorAll('[data-rr-act]').forEach(b=>b.addEventListener('click', async()=>{
      const rr=rrsets[Number(b.dataset.rrIdx)]; if(!rr) return;
      if(b.dataset.rrAct==='edit'){
        const set=(id,v)=>{ const el=document.getElementById(id); if(el) el.value=v; };
        set('pdnsRecName', relName(rr.name)); set('pdnsRecType', rr.type||'A'); set('pdnsRecTtl', rr.ttl||3600);
        set('pdnsRecContents', (rr.records||[]).map(r=>r.content||'').join('\n'));
        document.getElementById('pdnsRecName')?.focus();
        return;
      }
      if(b.dataset.rrAct==='delete'){
        if(!confirm('Удалить RRset '+rr.type+' «'+relName(rr.name)+'»?')) return;
        if(await pdnsPost(rrsetUrl(),{action:'delete',name:rr.name,type:rr.type,ttl:rr.ttl||3600})) renderPowerdns();
      }
    }));
    if(window.__pdnsRefocusRecQ){ window.__pdnsRefocusRecQ=false; const qi=document.getElementById('pdnsRecQ'); if(qi){ qi.focus(); try{ qi.setSelectionRange(qi.value.length, qi.value.length); }catch(e){} } }
  }

  const AUDIT_LABELS = {
    'mail.mailbox_create': 'Создан почтовый ящик',
    'mail.mailbox_password': 'Сменён пароль почтового ящика',
    'mail.mailbox_delete': 'Удалён почтовый ящик',
    'admin.login': 'Вход', 'admin.login_failed': 'Неудачный вход', 'admin.login_blocked': 'Вход заблокирован',
    'admin.logout': 'Выход',
    'user.create': 'Создан пользователь', 'user.ban': 'Бан', 'user.unban': 'Разбан',
    'user.password': 'Смена пароля', 'user.delete': 'Удаление пользователя', 'user.kick': 'Принудительный выход',
    'bot.create': 'Создан бот', 'bot.delete': 'Удалён бот', 'bot.token': 'Новый токен бота',
    'bot.webhook': 'Webhook бота', 'bot.webhook_clear': 'Webhook удалён',
    'room.create': 'Создана комната', 'room.destroy': 'Удалена комната', 'room.affiliation': 'Аффилиация', 'room.options': 'Опции комнаты',
    'session.kick_user': 'Кик пользователя', 'session.kick_session': 'Кик сессии',
    'logs.rotate': 'Ротация логов', 'logs.reopen': 'Переоткрытие логов', 'logs.set_level': 'Уровень логов',
    'powerdns.zone_create': 'Создана DNS-зона', 'powerdns.zone_delete': 'Удалена DNS-зона',
    'powerdns.rrset_replace': 'Изменены DNS-записи', 'powerdns.rrset_delete': 'Удалены DNS-записи',
    'powerdns.notify': 'DNS notify', 'powerdns.reload': 'DNS reload (notify all)',
    'powerdns.watcher_resync': 'DNS watcher resync',
    'backup.restore': 'Восстановление бэкапа', 'announce.send': 'Объявление пользователям', 'announce.motd_delete': 'Удалён MOTD',
    'room.destroy_empty': 'Удаление пустых комнат', 'room.destroy_unused': 'Удаление неиспользуемых комнат',
    'ejabberd.reload_config': 'Перечитан конфиг ejabberd',
    'powerdns.history_rollback': 'Откат DNS-зоны к снапшоту',
    'auth.csrf_failed': 'Отказ CSRF'
  };
  let auditState = { q: '', result: '', offset: 0, limit: 50 };

  async function renderAudit(){
    if(!$content) return;
    renderLoading('Журнал');
    const params = new URLSearchParams({ limit: String(auditState.limit), offset: String(auditState.offset) });
    if(auditState.q) params.set('q', auditState.q);
    if(auditState.result) params.set('result', auditState.result);
    let d;
    try { d = await apiFetch('/api/audit?' + params.toString()); }
    catch(e) { pageError('Журнал', e); return; }
    const rows = d.items || [];
    const total = Number(d.total || 0);
    const fmtTime = (ts) => ts ? new Date(ts).toLocaleString('ru-RU') : '—';
    const resultPill = (r) => r === 'ok' ? pill('ok', 'pillGreen') : (r === 'error' ? pill('error', 'pillRed') : (r === 'failed' ? pill('failed', 'pillAmber') : pill(r || '—')));
    const exportQs = new URLSearchParams({ format: 'csv', limit: '10000' });
    if(auditState.q) exportQs.set('q', auditState.q);
    if(auditState.result) exportQs.set('result', auditState.result);
    const from = total ? auditState.offset + 1 : 0;
    const to = auditState.offset + rows.length;
    $content.innerHTML = `
      <div class="pageHead"><div><h1>Журнал действий</h1><p>Входы и изменения в панели. Хранится в SQLite.</p></div>
        <div class="rowActions"><a class="btn" href="/api/audit?${exportQs.toString()}">Экспорт CSV</a><button class="btn" id="auditRefresh">Обновить</button></div></div>
      <div class="panel">
        <div class="toolbar">
          <input id="auditQ" placeholder="Поиск по действию, объекту, пользователю, IP" value="${esc(auditState.q)}"/>
          <select id="auditResult">
            <option value="">Все результаты</option>
            <option value="ok">ok</option>
            <option value="failed">failed</option>
            <option value="error">error</option>
          </select>
          <button class="btn btnPrimary" id="auditApply">Применить</button>
        </div>
        <div class="tableWrap"><table>
          <thead><tr><th>Время</th><th>Действие</th><th>Объект</th><th>Пользователь</th><th>IP</th><th>Результат</th></tr></thead>
          <tbody>${rows.length ? rows.map(r => `<tr>
            <td class="muted mono">${esc(fmtTime(r.ts))}</td>
            <td>${esc(AUDIT_LABELS[r.action] || r.action)}<div class="mono muted" style="font-size:11px">${esc(r.action)}</div></td>
            <td class="mono">${esc(r.target || '—')}</td>
            <td>${esc(r.user || '—')}</td>
            <td class="mono muted">${esc(r.ip || '—')}</td>
            <td>${resultPill(r.result)}</td>
          </tr>`).join('') : '<tr><td colspan="6" class="empty">Записей нет</td></tr>'}</tbody>
        </table></div>
        <div class="tableFooter"><span>Показано ${from}–${to} из ${total}</span>
          <div class="pagination">
            <button id="auditPrev" ${auditState.offset <= 0 ? 'disabled' : ''}>‹</button>
            <button id="auditNext" ${to >= total ? 'disabled' : ''}>›</button>
          </div></div>
      </div>`;
    const sel = document.getElementById('auditResult'); if(sel) sel.value = auditState.result;
    const apply = () => {
      auditState.q = (document.getElementById('auditQ')?.value || '').trim();
      auditState.result = document.getElementById('auditResult')?.value || '';
      auditState.offset = 0;
      renderAudit();
    };
    document.getElementById('auditApply')?.addEventListener('click', apply);
    document.getElementById('auditQ')?.addEventListener('keydown', e => { if(e.key === 'Enter'){ e.preventDefault(); apply(); } });
    document.getElementById('auditResult')?.addEventListener('change', apply);
    document.getElementById('auditRefresh')?.addEventListener('click', renderAudit);
    document.getElementById('auditPrev')?.addEventListener('click', () => { auditState.offset = Math.max(0, auditState.offset - auditState.limit); renderAudit(); });
    document.getElementById('auditNext')?.addEventListener('click', () => { auditState.offset += auditState.limit; renderAudit(); });
  }

  const VALID_PAGES=new Set(['mail','dashboard','users','bans','reports','rooms','channels','groups','sessions','messages','mam','reactions','offline','bots','moderation','moderation-bots','vhosts','acl','modules','logs','audit','docs','settings','powerdns','files','tickets']);
  function normalizePage(page){ return (page==='channels'||page==='groups') ? 'rooms' : (VALID_PAGES.has(page) ? page : 'dashboard'); }
  function pageFromHash(){ const h=(location.hash||'').replace(/^#/, '').split('?')[0]; return VALID_PAGES.has(h) ? h : null; }
  let currentPage=pageFromHash() || 'dashboard';
  function _fmtSize(bytes){
    const b = Number(bytes||0);
    if (b < 1024) return b + ' B';
    if (b < 1024*1024) return (b/1024).toFixed(1) + ' KB';
    if (b < 1024*1024*1024) return (b/1024/1024).toFixed(1) + ' MB';
    return (b/1024/1024/1024).toFixed(2) + ' GB';
  }

  async function renderFiles(){
    if(!$content) return;
    renderLoading('Файлы');
    let data={items:[], total:0, totalSize:0};
    try { data = await apiFetch('/api/files'); } catch(e){ pageError('Файлы', e); return; }
    const items = data.items || [];
    const origin = location.origin;
    const rows = items.map(f => {
      const url = origin + (f.url || ('/uploads/' + encodeURIComponent(f.name||'')));
      const name = f.name || '';
      const isImg = !!f.is_image;
      const preview = isImg
        ? `<a href="${esc(url)}" target="_blank" rel="noopener"><img src="${esc(url)}" alt="${esc(name)}" style="width:44px;height:44px;object-fit:cover;border-radius:8px;border:1px solid var(--line,#263248);background:#111827"/></a>`
        : `<div style="width:44px;height:44px;border-radius:8px;border:1px solid var(--line,#263248);display:flex;align-items:center;justify-content:center;font-size:11px;color:var(--muted,#8aa0b6)">${esc((f.ext||'file').toUpperCase().slice(0,4))}</div>`;
      const when = f.mtime ? new Date(f.mtime).toLocaleString('ru-RU') : '-';
      return `<tr>
        <td>${preview}</td>
        <td><div style="font-weight:600">${esc(name)}</div><div class="muted mono" style="font-size:12px;word-break:break-all">${esc(url)}</div></td>
        <td class="muted">${esc(_fmtSize(f.size))}</td>
        <td class="muted">${esc(when)}</td>
        <td>
          <div class="rowActions">
            <button class="btn btnSm" data-copy-url="${esc(url)}">Копировать</button>
            <a class="btn btnSm" href="${esc(url)}" target="_blank" rel="noopener">Открыть</a>
            <button class="btn btnSm btnDanger" data-del-file="${esc(name)}">Удалить</button>
          </div>
        </td>
      </tr>`;
    }).join('');

    $content.innerHTML = `
      <div class="pageHead"><div><h1>Файлы</h1><p>Загрузка файлов в папку <span class="mono">/opt/haligali-server-admin/uploads/</span>. Прямая ссылка: <span class="mono">${esc(origin)}/uploads/&lt;имя&gt;</span></p></div>
        <div class="rowActions"><button class="btn btnSm" id="filesRefresh">Обновить</button></div></div>
      <div class="cards">
        ${card('Файлов', data.total ?? items.length, 'в uploads/')}
        ${card('Размер', _fmtSize(data.totalSize||0), 'суммарно')}
        ${card('Папка', 'uploads/', 'не / (корень)')}
      </div>
      <div class="panel">
        <h3 style="margin-top:0">Загрузить файл</h3>
        <div id="dropZone" style="border:2px dashed var(--line,#2f3f57);border-radius:14px;padding:22px;text-align:center;background:var(--surface2,#111827);cursor:pointer">
          <div style="font-size:15px;font-weight:600;margin-bottom:6px">Перетащите файл сюда или нажмите для выбора</div>
          <div class="muted" style="font-size:12px">Изображения, PDF, TXT, ZIP, MP4, MP3 и др. До 25 МБ. Имя файла нормализуется автоматически.</div>
          <input id="fileInput" type="file" style="display:none" />
          <div style="margin-top:12px"><button class="btn" id="pickFileBtn" type="button">Выбрать файл</button></div>
        </div>
        <div id="uploadStatus" class="muted" style="margin-top:10px;font-size:13px"></div>
      </div>
      <div class="panel">
        <h3 style="margin-top:0">Загруженные файлы</h3>
        <div class="tableWrap"><table>
          <thead><tr><th>Превью</th><th>Файл / ссылка</th><th>Размер</th><th>Дата</th><th>Действия</th></tr></thead>
          <tbody>${rows || '<tr><td colspan="5" class="empty">Пока нет загруженных файлов</td></tr>'}</tbody>
        </table></div>
      </div>

      <div id="fileModal" style="display:none;position:fixed;inset:0;background:rgba(0,0,0,.55);z-index:9999;align-items:center;justify-content:center;padding:16px">
        <div style="background:var(--surface,#151c28);border:1px solid var(--line,#263248);border-radius:16px;max-width:720px;width:100%;padding:20px;box-shadow:0 20px 60px rgba(0,0,0,.35)">
          <div style="display:flex;justify-content:space-between;align-items:center;gap:12px;margin-bottom:12px">
            <h3 style="margin:0">Файл загружен</h3>
            <button class="btn btnSm" id="fileModalClose">Закрыть</button>
          </div>
          <div id="fileModalPreview" style="margin-bottom:12px"></div>
          <div class="muted" style="font-size:12px;margin-bottom:6px">Прямая ссылка</div>
          <input id="fileModalUrl" class="searchInput" style="width:100%" readonly />
          <div class="rowActions" style="margin-top:12px">
            <button class="btn" id="fileModalCopy">Копировать ссылку</button>
            <a class="btn btnSm" id="fileModalOpen" href="#" target="_blank" rel="noopener">Открыть</a>
          </div>
        </div>
      </div>`;

    const dropZone = document.getElementById('dropZone');
    const fileInput = document.getElementById('fileInput');
    const pickBtn = document.getElementById('pickFileBtn');
    const status = document.getElementById('uploadStatus');

    function showModal(url, name, isImage){
      const modal = document.getElementById('fileModal');
      const input = document.getElementById('fileModalUrl');
      const open = document.getElementById('fileModalOpen');
      const prev = document.getElementById('fileModalPreview');
      input.value = url;
      open.href = url;
      prev.innerHTML = isImage ? `<img src="${esc(url)}" alt="${esc(name)}" style="max-width:100%;max-height:280px;border-radius:10px;border:1px solid var(--line,#263248)"/>`
        : `<div class="muted">Файл: <span class="mono">${esc(name)}</span></div>`;
      modal.style.display = 'flex';
    }
    function hideModal(){ const m=document.getElementById('fileModal'); if(m) m.style.display='none'; }
    document.getElementById('fileModalClose')?.addEventListener('click', hideModal);
    document.getElementById('fileModal')?.addEventListener('click', (e)=>{ if(e.target && e.target.id==='fileModal') hideModal(); });
    document.getElementById('fileModalCopy')?.addEventListener('click', async ()=>{
      const url = document.getElementById('fileModalUrl')?.value || '';
      try { await navigator.clipboard.writeText(url); const b=document.getElementById('fileModalCopy'); if(b){ b.textContent='Скопировано'; setTimeout(()=>b.textContent='Копировать ссылку',1200);} }
      catch(e){ document.getElementById('fileModalUrl')?.select(); document.execCommand('copy'); }
    });

    async function uploadFile(file){
      if(!file) return;
      status.textContent = 'Загрузка: ' + file.name + ' (' + _fmtSize(file.size) + ')...';
      try {
        const r = await apiFetch('/api/files/upload?name=' + encodeURIComponent(file.name), {
          method: 'POST',
          headers: { 'Content-Type': 'application/octet-stream' },
          body: file
        });
        const url = location.origin + (r.url || ('/uploads/' + encodeURIComponent(r.name||'')));
        status.textContent = 'Готово: ' + (r.name || file.name);
        showModal(url, r.name || file.name, !!r.is_image);
        await renderFiles();
        showModal(url, r.name || file.name, !!r.is_image);
      } catch(e) {
        status.textContent = 'Ошибка загрузки: ' + (e && e.message ? e.message : e);
      }
    }

    pickBtn?.addEventListener('click', ()=> fileInput?.click());
    dropZone?.addEventListener('click', (e)=>{ if(e.target === pickBtn || e.target === fileInput) return; fileInput?.click(); });
    fileInput?.addEventListener('change', ()=>{ const f=fileInput.files && fileInput.files[0]; if(f) uploadFile(f); fileInput.value=''; });
    dropZone?.addEventListener('dragover', (e)=>{ e.preventDefault(); dropZone.style.borderColor = 'var(--accent,#6ea8ff)'; });
    dropZone?.addEventListener('dragleave', ()=>{ dropZone.style.borderColor = 'var(--line,#2f3f57)'; });
    dropZone?.addEventListener('drop', (e)=>{ e.preventDefault(); dropZone.style.borderColor='var(--line,#2f3f57)'; const f=e.dataTransfer && e.dataTransfer.files && e.dataTransfer.files[0]; if(f) uploadFile(f); });

    document.getElementById('filesRefresh')?.addEventListener('click', renderFiles);

    document.querySelectorAll('[data-copy-url]').forEach(btn => {
      btn.addEventListener('click', async () => {
        const url = btn.getAttribute('data-copy-url') || '';
        try { await navigator.clipboard.writeText(url); btn.textContent='Скопировано'; setTimeout(()=>btn.textContent='Копировать',1200); }
        catch(e) { const ta=document.createElement('textarea'); ta.value=url; document.body.appendChild(ta); ta.select(); document.execCommand('copy'); ta.remove(); btn.textContent='Скопировано'; setTimeout(()=>btn.textContent='Копировать',1200); }
      });
    });

    document.querySelectorAll('[data-del-file]').forEach(btn => {
      btn.addEventListener('click', async () => {
        const name = btn.getAttribute('data-del-file') || '';
        if(!name) return;
        if(!confirm('Удалить файл "' + name + '"?')) return;
        try {
          await apiFetch('/api/files/delete', { method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify({name}) });
          renderFiles();
        } catch(e) {
          alert('Ошибка удаления: ' + (e && e.message ? e.message : e));
        }
      });
    });
  }

  function renderPage(page){
    currentPage=normalizePage(page || 'dashboard');
    try {
      const qs=new URLSearchParams(location.search);
      if(currentPage==='users' && qs.get('user')) window.__usersPrefillQuery=qs.get('user');
      if(currentPage==='rooms' && qs.get('room')) window.__roomsPrefillQuery=qs.get('room');
      if(currentPage==='reports' && qs.get('report')) reportsState.reportId=qs.get('report');
      if(qs.get('user') || qs.get('room') || qs.get('report')) history.replaceState(null,'',location.pathname+'#'+currentPage);
      else if(location.hash !== '#'+currentPage) history.replaceState(null,'','#'+currentPage);
    } catch(e) {}
    document.querySelectorAll('.nav a').forEach(a=>a.classList.toggle('active', normalizePage(a.dataset.page||'')===currentPage));
    authenticated=true;
    document.body.classList.add('authed');
    document.body.classList.remove('not-authed');
    const loginRoot=document.getElementById('loginRoot'); if(loginRoot){ loginRoot.innerHTML=''; loginRoot.hidden=true; }
    const shell=document.querySelector('.shell'); if(shell) shell.hidden=false;
    if(currentPage==='dashboard') renderDashboard();
    else if(currentPage==='users') renderUsers();
    else if(currentPage==='bans') renderBans();
    else if(currentPage==='reports') renderReports();
    else if(currentPage==='rooms' || currentPage==='channels' || currentPage==='groups') renderRooms();
    else if(currentPage==='sessions') renderSessions();
    else if(currentPage==='messages') renderMessages();
    else if(currentPage==='mam') renderMAM();
    else if(currentPage==='reactions') renderReactions();
    else if(currentPage==='offline') renderOffline();
    else if(currentPage==='vhosts') renderVhosts();
    else if(currentPage==='acl') renderAcl();
    else if(currentPage==='modules') renderModules();
    else if(currentPage==='certificates') renderCertificates();
    else if(currentPage==='logs') renderLogs();
    else if(currentPage==='audit') renderAudit();
    else if(currentPage==='docs') renderDocs();
    else if(currentPage==='site-metrics') renderSiteMetrics();
    else if(currentPage==='bots') renderBots();
    else if(currentPage==='moderation') renderModeration();
    else if(currentPage==='moderation-bots') renderBotsModeration();
    else if(currentPage==='powerdns') renderPowerdns();
    else if(currentPage==='files') renderFiles();
    else if(currentPage==='mail') renderMail();
    else if(currentPage==='settings') renderSettings();
    updateReportsBadge().catch(()=>{});
    updateModerationBadge().catch(()=>{});
    updateBotsModBadge().catch(()=>{});
  }
  window.addEventListener('hashchange', ()=>{ if(authenticated) renderPage(pageFromHash() || 'dashboard'); });

  document.querySelectorAll('.nav a').forEach(a=>a.addEventListener('click',(e)=>{
    e.preventDefault(); document.querySelectorAll('.nav a').forEach(x=>x.classList.remove('active')); a.classList.add('active');
    renderPage(a.dataset.page || 'dashboard');
  }));
  // Theme toggle (P4 polish)
  const THEME_KEY = 'hg_admin_theme';
  function applyTheme(t){
    document.documentElement.dataset.theme = t;
    localStorage.setItem(THEME_KEY, t);
    const btn=document.getElementById('themeToggle'); if(btn) btn.textContent = t==='light' ? '☀' : '◐';
  }
  applyTheme(localStorage.getItem(THEME_KEY) || 'dark');
  document.getElementById('themeToggle')?.addEventListener('click', ()=> applyTheme((document.documentElement.dataset.theme==='light')?'dark':'light'));
  if(!document.getElementById('themeStyle')){
    const st=document.createElement('style'); st.id='themeStyle'; st.textContent=`
      :root[data-theme="light"]{--bg:#f5f7fb;--fg:#17212b;--muted:#5b6b7f;--surface:#ffffff;--surface-2:#f0f3f8;--surface-3:#e7ebf2;--line:#d7deea;}
      :root[data-theme="light"] body{background:var(--bg);color:var(--fg)}
      :root[data-theme="light"] .panel,:root[data-theme="light"] .card,:root[data-theme="light"] .sidebar,:root[data-theme="light"] .header{background:var(--surface);color:var(--fg)}
      :root[data-theme="light"] input,:root[data-theme="light"] select,:root[data-theme="light"] textarea{background:#fff;color:#17212b;border-color:#d7deea}
      :root[data-theme="light"] .btn{background:#f3f6fa;color:#17212b;border-color:#d7deea}
      :root[data-theme="light"] pre{background:#f3f6fa !important;color:#17212b !important}
      @media(max-width:900px){.shell{grid-template-columns:1fr}.sidebar{position:static;height:auto;display:block}.grid2{grid-template-columns:1fr}.header{padding:10px 12px;flex-wrap:wrap;height:auto;gap:10px}.header .searchInput{max-width:none !important;width:100%;order:3}.content{padding:12px}.pageHead{flex-direction:column;align-items:flex-start}.cards{grid-template-columns:1fr 1fr}}
      @media(max-width:560px){.cards{grid-template-columns:1fr}.panel{padding:14px}.tableWrap{overflow-x:auto;-webkit-overflow-scrolling:touch}pre{font-size:12px}}
    `; document.head.appendChild(st);
  }

  // Global search (P4 polish)
  const globalSearch = document.getElementById('globalSearch');
  globalSearch?.addEventListener('keydown', (e)=>{
    if(e.key==='Escape'){ globalSearch.value=''; globalSearch.blur(); return; }
    if(e.key!=='Enter') return;
    const q = globalSearch.value.trim();
    if(!q) return;
    if(currentPage==='users'){ usersState.q=q; usersState.page=1; renderUsers(); }
    else if(currentPage==='rooms'){ window.__roomsPrefillQuery=q; renderRooms(); }
    else if(currentPage==='bans'){ window.__bansPrefillQuery=q; renderBans(); }
    else if(currentPage==='logs'){ window.__logsPrefillQuery=q; renderLogs(); }
    else { window.__usersPrefillQuery = q; renderPage('users'); }
  });
  document.addEventListener('keydown', (e)=>{
    if(e.key==='/' && !e.ctrlKey && !e.metaKey && !e.altKey){
      const tag=(document.activeElement?.tagName||'').toLowerCase();
      if(tag==='input'||tag==='textarea'||tag==='select'||document.activeElement?.isContentEditable) return;
      e.preventDefault(); globalSearch?.focus();
    }
    if(e.key==='r' && !e.ctrlKey && !e.metaKey && !e.altKey){
      const tag=(document.activeElement?.tagName||'').toLowerCase();
      if(tag==='input'||tag==='textarea'||tag==='select'||document.activeElement?.isContentEditable) return;
      renderPage(currentPage);
    }
  });

  // Nav rewires currentPage already; just check session on load
  (async ()=>{
    try {
      const sess = await apiFetch('/api/session');
      if (sess && sess.authenticated) {
        authenticated=true; csrfToken = sess.csrfToken || '';
        renderPage(currentPage || 'dashboard');
      } else {
        renderLogin();
      }
    } catch(e) { renderLogin(); }
  })();
  window.addEventListener('unhandledrejection', (e)=>{ try{ if(authenticated) pageError(currentPage||'dashboard', e.reason); }catch(_){} });
  setInterval(()=>{ updateDashboardData().catch(()=>{}); }, 10000);
  setInterval(()=>{ if(authenticated && !document.hidden) updateReportsBadge().catch(()=>{}); }, 30000);
  setInterval(()=>{ if(authenticated && !document.hidden) updateModerationBadge().catch(()=>{}); }, 30000);
})();
