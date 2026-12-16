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

  function renderLogin(message){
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
        <p class="muted">Без регистрации. Введите логин и пароль администратора.</p>
        ${message ? `<div class="empty err">${esc(message)}</div>` : ''}
        <form id="loginForm" class="form">
          <label>Логин <input id="loginUser" name="username" autocomplete="username" required></label>
          <label>Пароль <input id="loginPass" name="password" type="password" autocomplete="current-password" required></label>
          <button class="btn btnPrimary" type="submit">Войти</button>
        </form>
      </div>`;
    const form=document.getElementById('loginForm');
    form?.addEventListener('submit', async (e)=>{
      e.preventDefault();
      const username = document.getElementById('loginUser')?.value || '';
      const password = document.getElementById('loginPass')?.value || '';
      try {
        const r = await apiFetch('/api/login',{method:'POST',body:JSON.stringify({username,password})});
        csrfToken = r.csrfToken || '';
        authenticated=true;
        renderPage(currentPage || 'dashboard');
      } catch(ex) {
        renderLogin(ex?.message==='invalid_credentials' ? 'Неверный логин или пароль' : (ex?.message || 'Ошибка входа'));
      }
    });
    document.getElementById('loginUser')?.focus();
  }

  // Determine $content reference used elsewhere in file
  const modal = document.getElementById('modal');
  const open = () => { if (modal) modal.hidden = false; };
  const close = () => { if (modal) modal.hidden = true; };
  const btn = document.getElementById('createChannel'); if (btn) btn.addEventListener('click', open);
  const closeBtn = document.getElementById('closeModal'); if (closeBtn) closeBtn.addEventListener('click', close);
  const cancel = document.getElementById('cancelModal'); if (cancel) cancel.addEventListener('click', close);
  modal?.addEventListener('click', (e) => { if (e.target === modal) close(); });
  document.addEventListener('keydown', (e) => { if (e.key === 'Escape') close(); });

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

  let dashboardLoading=false;
  async function renderDashboard(){
    if(!$content || dashboardLoading) return;
    dashboardLoading=true;
    try { await renderDashboardInner(); } finally { dashboardLoading=false; }
  }
  async function renderDashboardInner(){
    if(!$content) return;
    let d=null,h=[];
    try { d=await apiFetch('/api/dashboard'); h=await apiFetch('/api/dashboard/history'); } catch(e){}
    if(!d || d.error){
      $content.innerHTML = `<div class="pageHead"><div><h1>Дашборд ejabberd</h1></div></div><div class="empty">Нет данных API: ${esc(d?.error||'server unavailable')}</div>`; return;
    }
    const sys=d.system||{}; const mem=sys.memory||{}; const disk=sys.disk||{}; const cpu=sys.cpu||{}; const xmpp=d.xmpp||{};
    const cards=d.cards||{}; 
    const users=d.users||[]; const onlineSet=new Set((d.onlineSessions||[]).map(j=>j.split('/')[0]));
    const channels=d.channels||[];
    const serverMetric = (title,value,sub,pct,color,key)=>`<div class="card"><h3>${title}</h3><div style="display:flex;align-items:center;justify-content:space-between;gap:12px"><div><div class="kpi">${value}</div><div class="sub">${sub||''}</div></div>${donut(pct,color)}</div>${spark(h,key,color)}</div>`;
    $content.innerHTML = `
      <div class="pageHead"><div><h1>Дашборд ejabberd</h1><p>Live ejabberd + XMPP + серверные метрики.</p></div><div class="rowActions"><button class="btn" id="refresh">Обновить</button><button class="btn btnPrimary">+ Канал</button></div></div>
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
        ${card('Load 1 / 5 / 15',[(cpu.load||[])[0],(cpu.load||[])[1],(cpu.load||[])[2]].map(x=>Number(x||0).toFixed(2)).join(' / '),'CPU load') + ''}
      </div>
      <div class="grid2">
        <div class="panel"><div class="panelHead"><h2>Метрики CPU / Memory / Disk</h2></div><div class="card">${spark(h,'cpu','#7c5cff')}${spark(h,'memoryPercent','#4ad8ff')}${spark(h,'diskPercent','#ffb454')}</div></div>
        <div class="panel"><div class="panelHead"><h2>XMPP</h2></div><div class="card">MAM ${xmpp.mamCount||0} · Offline ${xmpp.offline||0} · Occupants ${xmpp.mucOccupants||0}${spark(h,'mamCount','#d4b7ff')}</div></div>
      </div>
      <div class="panel"><div class="panelHead"><h2>Каналы и MUC-комнаты</h2>${pill(channels.length+' total','pillPurple')}</div><div class="tableWrap"><table>
        <thead><tr><th>Канал</th><th>JID</th><th class="right">Occupants</th></tr></thead><tbody>
        ${channels.length?channels.map(r=>`<tr><td><div class="userCell"><span class="pill pillPurple">C</span>${esc(r.name)}</div></td><td class="mono muted">${esc(r.jid)}</td><td class="right">${esc(r.occupants ?? '—')}</td></tr>`).join(''):'<tr><td colspan="3" class="empty">Нет онлайн-комнат</td></tr>'}
      </tbody></table></div></div>
      <div class="panel"><div class="panelHead"><h2>Пользователи</h2>${pill(users.length+' registered','pillBlue')}</div><div class="tableWrap"><table>
        <thead><tr><th>Пользователь</th><th>JID</th><th>Presence</th></tr></thead><tbody>
        ${users.length?users.map(u=>{const bare=(u.jid||'').split('/')[0]; const photo=u.photo||u.avatarUrl||u.avatar; return `<tr><td><div class="userCell"><div class="avatar">${photo?`<img src="${esc(photo)}" alt="" style="width:100%;height:100%;object-fit:cover;border-radius:999px">`:esc((u.jid||'?').slice(0,2).toUpperCase())}</div><strong>${esc((u.jid||'').split('@')[0])}</strong></div></td><td class="mono muted">${esc(u.jid)}</td><td>${(u.online||onlineSet.has(bare))?pill('online','pillGreen'):pill('offline')}</td></tr>`;}).join(''):'<tr><td colspan="3" class="empty">Нет пользователей</td></tr>'}
      </tbody></table></div></div>`;
    document.getElementById('refresh')?.addEventListener('click', renderDashboard);
  }

  async function renderUsers(){
    if(!$content) return;
    let users=[];
    try { users=await apiFetch('/api/users'); } catch(e){ users=[]; }
    if(users.error) users=[];
    $content.innerHTML = `
      <div class="pageHead"><div><h1>Пользователи</h1><p>Аккаунты, presence, бан, роли, создание и удаление.</p></div><button class="btn btnPrimary" id="newUser">+ Пользователь</button></div>
      <div class="panel">
        <div class="toolbar"><input id="userFilter" placeholder="Фильтр по JID"/><button class="btn" id="applyFilter">Применить</button></div>
        <div class="tableWrap"><table><thead><tr><th>Пользователь</th><th>JID</th><th>Presence</th><th>Сессии</th><th>Статус</th><th class="right">Действия</th></tr></thead><tbody id="userRows">
        ${users.length?users.map(u=>`<tr data-jid="${esc(u.localpart)}">
          <td><div class="userCell"><div class="avatar">${u.photo||u.avatarUrl||u.avatar?`<img src="${esc(u.photo||u.avatarUrl||u.avatar)}" alt="" style="width:100%;height:100%;object-fit:cover;border-radius:999px">`:esc((u.localpart||'?').slice(0,2).toUpperCase())}</div><strong>${esc(u.localpart)}</strong></div></td>
          <td class="mono muted">${esc(u.jid)}</td><td>${u.online?pill('online','pillGreen'):pill('offline')}</td><td class="right">${esc(u.sessions||0)}</td><td>${u.banned?pill('banned','pillAmber'):pill(u.role||'user','pillBlue')}</td>
          <td class="actions"><button class="btn btnSm" data-act="password">Пароль</button> ${u.moderator?`<button class="btn btnSm" data-act="unmoderator">Снять модератора</button>`:`<button class="btn btnSm" data-act="moderator">Модератор</button>`} ${u.banned?`<button class="btn btnSm" data-act="unban">Разбан</button>`:`<button class="btn btnSm btnDanger" data-act="ban">Бан</button>`} <button class="btn btnSm btnDanger" data-act="delete">Удалить</button></td></tr>`).join(''):'<tr><td colspan="6" class="empty">Нет пользователей</td></tr>'}
        </tbody></table></div></div>`;
    document.getElementById('newUser')?.addEventListener('click', async()=>{
      const user=prompt('Имя пользователя (localpart)'); if(!user) return; const password=prompt('Пароль'); if(!password) return;
      await apiFetch('/api/users',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({user,password})}); renderUsers();
    });
    document.getElementById('applyFilter')?.addEventListener('click',()=>{ const q=(document.getElementById('userFilter')?.value||'').toLowerCase(); document.querySelectorAll('#userRows tr[data-jid]').forEach(r=>{ r.style.display=r.textContent.toLowerCase().includes(q)?'':'none'; }); });
    document.querySelectorAll('#userRows [data-act]').forEach(b=>b.addEventListener('click', async()=>{
      const row=b.closest('tr'); const user=row?.dataset.jid; const act=b.dataset.act; if(!user||!act) return;
      if(act==='password'){ const password=prompt('Новый пароль'); if(!password) return; await apiFetch('/api/users/'+encodeURIComponent(user)+'/password',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({password})}); return; }
      if(act==='moderator' || act==='unmoderator'){ const on=act==='moderator'; await apiFetch('/api/users/'+encodeURIComponent(user)+'/moderator',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({on})}); renderUsers(); return; }
      if(act==='ban'){ const reason=prompt('Причина бана')||''; if(!confirm('Заблокировать '+user+'?')) return; await apiFetch('/api/users/'+encodeURIComponent(user)+'/ban',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({reason})}); renderUsers(); return; }
      if(act==='unban'){ await apiFetch('/api/users/'+encodeURIComponent(user)+'/unban',{method:'POST'}); renderUsers(); return; }
      if(act==='delete'){ if(!confirm('Удалить пользователя '+user+'?')) return; await apiFetch('/api/users/'+encodeURIComponent(user),{method:'DELETE'}); renderUsers(); }
    }));
  }

  let reportsFilter='new';
  async function renderReports(){
    if(!$content) return;
    let d=null;
    try{ d=await apiFetch('/api/reports'); }catch(e){}
    const all=(d&&d.reports)||[];
    const badge=document.getElementById('reportsBadge');
    if(badge){ const n=(d&&d.counts&&d.counts.new)||0; badge.textContent=n?String(n):''; badge.style.display=n?'':'none'; }
    const rows=all.filter(r=>reportsFilter==='all' || r.status===reportsFilter);
    const reasonLabel={spam:'Спам',abuse:'Оскорбления',violence:'Насилие',adult:'18+',fraud:'Мошенничество',other:'Другое'};
    $content.innerHTML=`
      <div class="pageHead"><div><h1>Жалобы</h1><p>Сообщения из кнопки «Пожаловаться» в приложении. Действия записываются в аудит.</p></div>
      <div>
        <button class="btn ${reportsFilter==='new'?'btnPrimary':''}" data-rf="new">Новые (${(d&&d.counts&&d.counts.new)||0})</button>
        <button class="btn ${reportsFilter==='all'?'btnPrimary':''}" data-rf="all">Все</button>
        <button class="btn ${reportsFilter==='actioned'?'btnPrimary':''}" data-rf="actioned">Обработанные</button>
        <button class="btn" id="reportsRefresh">Обновить</button>
      </div></div>
      <div class="panel"><div class="tableWrap"><table>
        <thead><tr><th>Время</th><th>Заявитель</th><th>Цель</th><th>Комната</th><th>Сообщение</th><th>Причина</th><th>Статус</th><th class="right">Действия</th></tr></thead>
        <tbody>${rows.length?rows.map(r=>`<tr data-report="${esc(r.id)}">
          <td class="mono muted">${esc((r.ts||'').slice(0,16).replace('T',' '))}</td>
          <td class="mono">${esc(r.reporter||'')}</td>
          <td class="mono">${esc(r.targetJid||'')}</td>
          <td class="mono muted">${esc(r.roomJid||'—')}</td>
          <td>${esc(r.preview||'')}${r.comment?`<div class="muted">${esc(r.comment)}</div>`:''}</td>
          <td>${esc(reasonLabel[r.reason]||r.reason||'')}</td>
          <td>${r.status==='new'?pill('new','pillAmber'):r.status==='dismissed'?pill('dismissed','pillPurple'):pill(esc(r.status||''),'pillGreen')}</td>
          <td class="actions">
            ${r.roomJid?`<button class="btn btnSm btnDanger" data-act="ban_room">Бан в комнате</button>`:''}
            <button class="btn btnSm btnDanger" data-act="ban_global">Глобал. бан</button>
            ${r.roomJid?`<button class="btn btnSm" data-act="unban_room">Разбан в комнате</button>`:''}
            <button class="btn btnSm" data-act="unban_global">Разбан</button>
            <button class="btn btnSm" data-act="resolve">Решено</button>
            <button class="btn btnSm" data-act="dismiss">Отклонить</button>
          </td></tr>`).join(''):'<tr><td colspan="8" class="empty">Нет жалоб</td></tr>'}
        </tbody></table></div></div>`;
    document.querySelectorAll('[data-rf]').forEach(b=>b.addEventListener('click',()=>{ reportsFilter=b.dataset.rf; renderReports(); }));
    document.getElementById('reportsRefresh')?.addEventListener('click',()=>renderReports());
    document.querySelectorAll('tr[data-report] [data-act]').forEach(b=>b.addEventListener('click', async()=>{
      const id=b.closest('tr').dataset.report; const act=b.dataset.act;
      if(act.startsWith('ban') && !confirm('Выполнить действие '+act+' по жалобе '+id+'?')) return;
      await apiFetch('/api/reports/'+encodeURIComponent(id)+'/action',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({action:act})});
      renderReports();
    }));
  }

  async function renderBots(){
    if(!$content) return;
    let bots=[];
    try{ const d=await apiFetch('/api/bots'); bots=(d&&d.bots)||[]; }catch(e){ bots=[]; }
    $content.innerHTML=`
      <div class="pageHead"><div><h1>Боты</h1><p>Bot API-шлюз: https://xmpp.h2onetwork.pro/bot&lt;TOKEN&gt;/метод. Токен показывается один раз.</p></div><button class="btn btnPrimary" id="newBot">+ Бот</button></div>
      <div class="panel"><div class="tableWrap"><table>
        <thead><tr><th>Имя</th><th>JID</th><th>Владелец</th><th>Создан</th><th>Webhook</th><th>Токен</th><th class="right">Действия</th></tr></thead>
        <tbody id="botRows">${bots.length?bots.map(b=>`<tr data-bot="${esc(b.name)}"><td><strong>${esc(b.name)}</strong></td><td class="mono muted">${esc(b.jid||'')}</td><td>${esc(b.owner||'')}</td><td>${esc((b.created||'').slice(0,10))}</td><td class="mono muted">${b.webhook_url?esc(b.webhook_url):pill('нет')}</td><td>${b.has_token?pill('есть','muted'):pill('нет','danger')}</td><td class="actions"><button class="btn btnSm" data-act="token">Токен</button> <button class="btn btnSm" data-act="webhook">Webhook</button> <button class="btn btnSm btnDanger" data-act="delete">Удалить</button></td></tr>`).join(''):'<tr><td colspan="7" class="empty">Нет ботов</td></tr>'}</tbody>
      </table></div></div>`;
    const nb=document.getElementById('newBot');
    if(nb) nb.addEventListener('click', async()=>{
      const name=prompt('Имя бота (латиница с буквы, обязательно окончание _bot, напр. echo_bot)'); if(!name) return;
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

  async function renderServices(){
    if(!$content) return;
    let d=null;
    try{ d=await apiFetch('/api/services'); }catch(e){}
    const rows=(d&&d.services)||[];
    $content.innerHTML=`
      <div class="pageHead"><div><h1>Мониторинг</h1><p>Проверка сервисов основного сервера и backup-узла. Внешний мониторинг: Uptime Kuma на http://213.171.30.186:3001</p></div><button class="btn" id="svcRefresh">Обновить</button></div>
      <div class="panel"><div class="tableWrap"><table>
        <thead><tr><th>Сервис</th><th>Цель</th><th>Статус</th><th class="right">Отклик</th><th>Детали</th></tr></thead>
        <tbody>${rows.length?rows.map(s=>`<tr><td><strong>${esc(s.name)}</strong></td><td class="mono muted">${esc(s.target||'')}</td><td>${s.ok?pill('UP','pillGreen'):pill('DOWN','pillAmber')}</td><td class="right mono">${s.ms!=null?s.ms+' мс':''}</td><td class="mono muted">${esc(s.detail||'')}</td></tr>`).join(''):'<tr><td colspan="5" class="empty">Нет данных</td></tr>'}</tbody>
      </table></div></div>
      <p class="muted">Проверено: ${esc((d&&d.checkedAt)||'')}</p>`;
    const r=document.getElementById('svcRefresh');
    if(r) r.addEventListener('click',()=>renderServices());
  }

  async function renderRooms(){
    if(!$content) return; let rooms=[];
    try { rooms=await apiFetch('/api/rooms'); } catch(e){ rooms=[]; } if(rooms.error) rooms=[];
    $content.innerHTML=`
      <div class="pageHead"><div><h1>MUC-комнаты / Каналы</h1><p>MUC ` + '`XEP-0045`' + `, persistent/moderated/members-only/public, MAM, roles.</p></div><button class="btn btnPrimary" id="newRoom">+ Канал</button></div>
      <div class="panel"><div class="tableWrap"><table><thead><tr><th>Название</th><th>JID</th><th>Тип</th><th class="right">Occupants</th><th>Флаги</th><th class="right">Действия</th></tr></thead><tbody>
      ${rooms.length?rooms.map(r=>`<tr data-room="${esc(r.name)}"><td><strong>${esc(r.title||r.name)}</strong><div class="sub">${esc(r.description||'')}</div></td><td class="mono muted">${esc(r.jid)}</td><td>${r.membersOnly?pill('private','pillAmber'):pill('public','pillGreen')}</td><td class="right">${esc(r.occupants??'—')}</td><td>${r.moderated?pill('moderated','pillBlue'):''} ${r.persistent?pill('persistent','pillPurple'):''} ${r.mam?pill('MAM','pillGreen'):''}</td><td class="actions"><button class="btn btnSm" data-act="member">+ member</button> <button class="btn btnSm" data-act="admin">+ admin</button> <button class="btn btnSm btnDanger" data-act="destroy">Удалить</button></td></tr>`).join(''):'<tr><td colspan="6" class="empty">Нет онлайн-комнат</td></tr>'}
      </tbody></table></div></div>`;
    document.getElementById('newRoom')?.addEventListener('click', async()=>{
      const name=prompt('Имя комнаты'); if(!name) return; const title=prompt('Название')||name; const description=prompt('Описание')||'';
      const membersOnly=confirm('Приватный канал / members-only?'); const owner=prompt('Owner JID или localpart')||'';
      await apiFetch('/api/rooms',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({name,title,description,membersOnly,public:!membersOnly,persistent:true,moderated:true,mam:true,owner})}); renderRooms();
    });
    document.querySelectorAll('[data-act]').forEach(b=>b.addEventListener('click',async()=>{
      const room=b.closest('tr')?.dataset.room; const act=b.dataset.act; if(!room||!act) return;
      if(act==='destroy'){ if(!confirm('Удалить комнату '+room+'?')) return; await apiFetch('/api/rooms/'+encodeURIComponent(room),{method:'DELETE'}); renderRooms(); return; }
      const jid=prompt('JID или localpart'); if(!jid) return; const affiliation=act==='admin'?'admin':'member';
      await apiFetch('/api/rooms/'+encodeURIComponent(room)+'/affiliation',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({jid,affiliation})}); renderRooms();
    }));
  }

  async function fetchAdminJson(url){
    return apiFetch(url);
  }

  function pageError(title,error){ $content.innerHTML=`<div class="pageHead"><div><h1>${esc(title)}</h1></div></div><div class="empty">Не удалось загрузить данные: ${esc(error?.message||error||'server unavailable')}</div>`; }
  function card(title,kpi,sub){ return `<div class="card"><h3>${esc(title)}</h3><div class="kpi">${esc(kpi)}</div><div class="sub">${esc(sub||'')}</div></div>`; }

  async function renderMessages(){
    if(!$content) return; let d={};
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
    if(!$content) return; let rows=[];
    try { rows=await fetchAdminJson('/api/vhosts'); } catch(e){ pageError('Домены',e); return; }
    if(!Array.isArray(rows)) rows=[]; const registered=rows.reduce((a,r)=>a+(r.registered||0),0); const online=rows.reduce((a,r)=>a+(r.online||0),0);
    $content.innerHTML=`<div class="pageHead"><div><h1>Домены / Vhosts</h1><p>` + '`registered_vhosts`' + `, ` + '`registered_users`' + `, ` + '`connected_users_vhost`' + `.</p></div></div><div class="cards">${card('Vhosts',rows.length,'registered')}${card('Registered',registered,'users')}${card('Online',online,'sessions')}</div><div class="panel"><div class="tableWrap"><table><thead><tr><th>Vhost</th><th class="right">Registered</th><th class="right">Online</th><th class="right">Sessions</th></tr></thead><tbody>${rows.length?rows.map(v=>`<tr><td class="mono">${esc(v.vhost||v.host)}</td><td class="right">${esc(v.registered||0)}</td><td class="right">${esc(v.online||0)}</td><td class="right">${esc(v.onlineSessions||v.connected||0)}</td></tr>`).join(''):'<tr><td colspan="4" class="empty">Нет vhosts</td></tr>'}</tbody></table></div></div>`;
  }

  async function renderModules(){
    if(!$content) return; let d={};
    try { d=await fetchAdminJson('/api/modules'); } catch(e){ pageError('Модули',e); return; }
    const installed=d.installed||[]; const available=d.available||[];
    $content.innerHTML=`<div class="pageHead"><div><h1>Модули</h1><p>` + '`modules_installed`' + ` + ` + '`modules_available`' + `. Read-only; не устанавливаем contributed modules.</p></div></div><div class="cards">${card('Installed',installed.length,'contributed installed')}${card('Available',available.length,'contributed available')}</div><div class="grid2"><div class="panel"><div class="panelHead"><h2>Installed</h2></div><div class="tableWrap"><table><tbody>${installed.map(m=>`<tr><td class="mono">${esc(m)}</td></tr>`).join('')||'<tr><td class="empty">Нет contributed modules</td></tr>'}</tbody></table></div></div><div class="panel"><div class="panelHead"><h2>Available</h2></div><div class="tableWrap"><table><tbody>${available.map(m=>`<tr><td class="mono">${esc(m)}</td></tr>`).join('')||'<tr><td class="empty">Нет available modules</td></tr>'}</tbody></table></div></div></div>`;
  }

  async function renderLogs(){
    if(!$content) return; let d={};
    try { d=await fetchAdminJson('/api/logs'); } catch(e){ pageError('Логи',e); return; }
    $content.innerHTML=`<div class="pageHead"><div><h1>Логи</h1><p>Только ` + '`get_loglevel`' + `; содержимое логов не выдаётся, сообщения не показываются.</p></div><div class="rowActions"><button class="btn" id="refreshLogs">Обновить</button><button class="btn" id="rotateLogs">Rotate</button><button class="btn" id="reopenLogs">Reopen</button></div></div><div class="cards">${card('Log level',d.loglevel||d.level||'—','current')}</div><div class="panel"><p class="muted">` + '`rotate_log`' + ` + ` + '`reopen_log`' + `; ` + '`set_loglevel`' + ` в панель не вынесен.</p></div>`;
    document.getElementById('refreshLogs')?.addEventListener('click',renderLogs);
    async function logAction(action,label){
      if(!confirm(label)) return;
      try { const result=await apiFetch('/api/logs/'+action,{method:'POST',headers:{'Content-Type':'application/json'},body:'{}'}); if(!result.ok) throw new Error(result.error||'failed'); renderLogs(); } catch(e){ alert('Не удалось выполнить '+action+': '+(e?.message||e)); }
    }
    document.getElementById('rotateLogs')?.addEventListener('click',()=>logAction('rotate','Ротация логов?'));
    document.getElementById('reopenLogs')?.addEventListener('click',()=>logAction('reopen','Переоткрыть логи?'));
  }

  async function renderSettings(){
    if(!$content) return; let d={};
    try { d=await fetchAdminJson('/api/settings'); } catch(e){ pageError('Настройки',e); return; }
    const entries=Object.entries(d).map(([k,v])=>`<tr><td class="mono">${esc(k)}</td><td class="mono">${esc(Array.isArray(v)?v.join(', '):(typeof v==='object'?JSON.stringify(v):String(v)))}</td></tr>`);
    $content.innerHTML=`<div class="pageHead"><div><h1>Настройки</h1><p>Безопасный read-only runtime summary. ` + '`dump_config`' + ` не выдаётся, секреты не показываются, конфиг не меняется.</p></div></div><div class="panel"><div class="tableWrap"><table><thead><tr><th>Key</th><th>Value</th></tr></thead><tbody>${entries.join('')}</tbody></table></div></div>`;
  }

  let fmLoading=false;
  async function renderFileManager(){
    if(!$content || fmLoading) return;
    fmLoading=true;
    try { await renderFileManagerInner(); } finally { fmLoading=false; }
  }
  async function renderFileManagerInner(){
    if(!$content) return;
    let d={};
    try { d=await apiFetch('/api/files'); } catch(e){ pageError('Файловый менеджер',e); return; }
    if(d.error){ pageError('Файловый менеджер',d.error); return; }
    const files=(d.files||[]);
    const mediaDir=d.dir||'/srv/updates/assets/';
    $content.innerHTML=`
      <div class="pageHead"><div><h1>Файловый менеджер</h1><p>Медиа-файлы для постов релиза и обложек. Путь: <code>${esc(mediaDir)}</code>. Только эта папка — доступ к корню сервера закрыт.</p></div>
      <div>
        <form id="fmUploadForm" class="toolbar" style="gap:8px; align-items:center;">
          <input type="file" id="fmFileInput" accept="image/*,video/*,audio/*,.pdf,.zip,.apk" multiple>
          <button class="btn btnPrimary" type="submit">Загрузить</button>
        </div>
      </div></div>
      <div class="panel">
        <div class="tableWrap"><table>
          <thead><tr><th>Имя</th><th class="right">Размер</th><th>Дата</th><th class="right">Действия</th></tr></thead>
          <tbody id="fmRows">
          ${files.length?files.map(f=>`<tr data-name="${esc(f.name)}">
            <td class="mono"><strong>${esc(f.name)}</strong></td>
            <td class="right mono">${fmtBytes(f.size)}</td>
            <td class="mono muted">${new Date(f.mtime||0).toLocaleString('ru-RU')}</td>
            <td class="actions"><a class="btn btnSm" href="/api/files/download/${encodeURIComponent(f.name)}" target="_blank">Скачать</a> <button class="btn btnSm btnDanger" data-act="delete">Удалить</button></td>
          </tr>`).join(''):'<tr><td colspan="4" class="empty">Пусто — загрузите первый файл</td></tr>'}
          </tbody>
        </table></div>
      </div>`;
    const form=document.getElementById('fmUploadForm');
    if(form){
      form.addEventListener('submit', async(e)=>{
        e.preventDefault();
        const input=document.getElementById('fmFileInput');
        if(!input || !input.files || !input.files.length){ alert('Выберите файл'); return; }
        const fd=new FormData();
        for(let i=0;i<input.files.length;i++) fd.append('file', input.files[i]);
        try {
          const resp=await fetch('/api/files/upload',{method:'POST',body:fd,headers:{'X-CSRF-Token':csrfToken}});
          if(resp.status===401){ renderLogin('Сессия истекла'); return; }
          if(!resp.ok){ const err=await resp.json().catch(()=>({})); alert('Ошибка загрузки: '+(err.error||resp.status)); return; }
          input.value='';
          renderFileManager();
        } catch(ex){ alert('Ошибка загрузки: '+(ex?.message||ex)); }
      });
    }
    document.querySelectorAll('#fmRows [data-act="delete"]').forEach(b=>b.addEventListener('click',async()=>{
      const name=b.closest('tr')?.dataset.name; if(!name) return;
      if(!confirm('Удалить файл '+name+'?')) return;
      try {
        const resp=await apiFetch('/api/files/'+encodeURIComponent(name),{method:'DELETE'});
        renderFileManager();
      } catch(ex){ alert('Не удалось удалить: '+(ex?.message||ex)); }
    }));
  }

  function jsonPanel(title,value){
    return `<div class="panel"><div class="panelHead"><h2>${esc(title)}</h2></div><pre style="white-space:pre-wrap; overflow:auto; max-height:420px">${esc(JSON.stringify(value ?? [],null,2))}</pre></div>`;
  }

  async function renderAcl(){
    if(!$content) return; let d={};
    try { d=await fetchAdminJson('/api/acl'); } catch(e){ pageError('ACL / права',e); return; }
    $content.innerHTML=`<div class="pageHead"><div><h1>ACL / права</h1><p>Read-only ` + '`acl`' + `, ` + '`access_rules`' + `, ` + '`api_permissions`' + `. Секреты вычищаются; ` + '`api_permissions`' + `/` + '`acl`' + ` не изменяются.</p></div></div>${jsonPanel('acl',d.acl)}${jsonPanel('access_rules',d.access_rules)}${jsonPanel('api_permissions',d.api_permissions)}`;
  }

  async function renderSessions(){
    if(!$content) return;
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

  let currentPage='dashboard';
  function renderPage(page){
    currentPage=page || 'dashboard';
    authenticated=true;
    document.body.classList.add('authed');
    document.body.classList.remove('not-authed');
    const loginRoot=document.getElementById('loginRoot'); if(loginRoot){ loginRoot.innerHTML=''; loginRoot.hidden=true; }
    const shell=document.querySelector('.shell'); if(shell) shell.hidden=false;
    if(currentPage==='dashboard') renderDashboard();
    else if(currentPage==='users') renderUsers();
    else if(currentPage==='rooms' || currentPage==='channels' || currentPage==='groups') renderRooms();
    else if(currentPage==='sessions') renderSessions();
    else if(currentPage==='messages') renderMessages();
    else if(currentPage==='mam') renderMAM();
    else if(currentPage==='reactions') renderReactions();
    else if(currentPage==='offline') renderOffline();
    else if(currentPage==='vhosts') renderVhosts();
    else if(currentPage==='acl') renderAcl();
    else if(currentPage==='modules') renderModules();
    else if(currentPage==='logs') renderLogs();
    else if(currentPage==='bots') renderBots();
    else if(currentPage==='reports') renderReports();
    else if(currentPage==='services') renderServices();
    else if(currentPage==='settings') renderSettings();
    else if(currentPage==='files') renderFileManager();
  }

  document.querySelectorAll('.nav a').forEach(a=>a.addEventListener('click',(e)=>{
    e.preventDefault(); document.querySelectorAll('.nav a').forEach(x=>x.classList.remove('active')); a.classList.add('active');
    renderPage(a.dataset.page || 'dashboard');
  }));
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
  setInterval(()=>{ if(authenticated && !document.hidden){ if(currentPage==='dashboard') renderDashboard().catch(()=>{}); else if(currentPage==='services') renderServices().catch(()=>{}); } },15000);
})();
