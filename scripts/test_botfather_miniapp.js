'use strict';
// Self-test для landing/miniapps/botfather_app/index.html.
// Гоняем inline <script> под Node с минимальной DOM-заглушкой и мок-fetch.
// Без браузера: только логика рендера/запросов.

const fs = require('fs');
const path = require('path');
const vm = require('vm');

const HTML_PATH = path.join(__dirname, '..', 'landing', 'miniapps', 'botfather_app', 'index.html');
const HTML = fs.readFileSync(HTML_PATH, 'utf8');
const m = HTML.match(/<script>([\s\S]*?)<\/script>/);
if (!m) { console.error('FAIL: inline <script> не найден'); process.exit(1); }
const CODE = m[1];

// ---- Минимальная DOM-заглушка -------------------------------------------
class ClassList {
  constructor(){ this.set = new Set(); }
  add(...c){ c.forEach(x => this.set.add(x)); }
  remove(...c){ c.forEach(x => this.set.delete(x)); }
  contains(c){ return this.set.has(c); }
  toggle(c, force){
    const on = force === undefined ? !this.set.has(c) : !!force;
    if (on) this.set.add(c); else this.set.delete(c);
    return on;
  }
}
class El {
  constructor(tag, id){
    this.tagName = (tag || 'div').toUpperCase();
    this.id = id || '';
    this.children = [];
    this.parentNode = null;
    this.style = { setProperty(){} };
    this.dataset = {};
    this.attrs = {};
    this.listeners = {};
    this.value = '';
    this._text = '';
    this._html = '';
    this.classList = new ClassList();
  }
  get textContent(){ return this._text; }
  set textContent(v){ this._text = String(v); this._html = ''; }
  get innerHTML(){ return this._html; }
  set innerHTML(v){ this._html = String(v); this._text = ''; }
  appendChild(c){ this.children.push(c); c.parentNode = this; return c; }
  removeChild(c){ const i = this.children.indexOf(c); if (i >= 0){ this.children.splice(i,1); c.parentNode = null; } return c; }
  setAttribute(k,v){ this.attrs[k] = String(v); }
  getAttribute(k){ return Object.prototype.hasOwnProperty.call(this.attrs,k) ? this.attrs[k] : null; }
  addEventListener(t,fn){ (this.listeners[t] = this.listeners[t] || []).push(fn); }
  removeEventListener(){}
  select(){}
  dispatch(type, ev){
    ev = Object.assign({ type, target:this, currentTarget:this, preventDefault(){}, stopPropagation(){} }, ev || {});
    (this.listeners[type] || []).forEach(fn => fn.call(this, ev));
  }
}

const byId = new Map();
function getEl(id){ if (!byId.has(id)) byId.set(id, new El('div', id)); return byId.get(id); }
const documentStub = {
  documentElement: new El('html'),
  body: new El('body'),
  getElementById: getEl,
  createElement: t => new El(t),
  execCommand: () => true
};

// ---- Мок-мост Hydra и сети ------------------------------------------------
const INIT = 'user=alice@localhost&auth_date=1700000000&query_id=q1&hash=deadbeef';
const haptics = { selection: 0, notify: [] };
const Hydra = {
  initData: () => INIT,
  themeParams: () => JSON.stringify({}),
  hapticSelection: () => { haptics.selection++; },
  hapticNotification: t => { haptics.notify.push(t); }
};

const calls = [];
let responder = () => json({}, 200);
function json(obj, status){
  const code = status === undefined ? 200 : status;
  return { ok: code < 400, status: code, text: () => Promise.resolve(JSON.stringify(obj)) };
}
function mockFetch(url, opts){
  opts = opts || {};
  calls.push({ url: String(url), method: opts.method || 'GET', body: opts.body || null });
  return Promise.resolve(responder(String(url), opts));
}

const sandbox = {
  window: null,
  document: documentStub,
  navigator: { clipboard: { writeText: () => Promise.resolve() } },
  fetch: mockFetch,
  setTimeout: () => 0,
  clearTimeout: () => {},
  console,
  confirm: () => true
};
sandbox.window = sandbox;
sandbox.Hydra = Hydra;
sandbox.window.Hydra = Hydra;

vm.runInNewContext(CODE, sandbox, { filename: 'botfather-index.inline.js' });

const BF = sandbox.BF;
if (!BF) { console.error('FAIL: window.BF не выставлен'); process.exit(1); }

// ---- Проверки -------------------------------------------------------------
let passed = 0;
function assert(cond, msg){ if (!cond) throw new Error('assert: ' + msg); passed++; }

async function main(){
  // 1) Вкладка «Боты» рендерит список и уходит GET с initData в query.
  calls.length = 0;
  responder = (url) => {
    if (url.startsWith('/api/v1/botfather/bots')) {
      return json({ bots: [{
        name: 'helper_bot', jid: 'helper_bot@localhost', display_name: 'Helper',
        public: true, has_token: true, token_masked: '•••abcd', description: 'Делает X'
      }] });
    }
    return json({}, 404);
  };
  await BF.loadBots();
  const botsHtml = getEl('bots-list').innerHTML;
  assert(botsHtml.includes('@helper_bot'), 'рендер: имя бота');
  assert(botsHtml.includes('Публичный'), 'рендер: статус public');
  assert(botsHtml.includes('•••abcd'), 'рендер: маскированный токен');
  assert(botsHtml.includes('data-act="toggle"'), 'рендер: кнопки действий');
  const botsCall = calls.find(c => c.url.startsWith('/api/v1/botfather/bots'));
  assert(botsCall && botsCall.method === 'GET', 'GET /botfather/bots');
  assert(botsCall.url.includes('initData=' + encodeURIComponent(INIT)), 'GET: initData в query');

  // 2) Создание бота: POST с initData и показ токена в модалке.
  calls.length = 0;
  getEl('newbot-name').value = 'new_helper_bot';
  getEl('newbot-desc').value = 'Описание';
  responder = (url, opts) => {
    if (url === '/api/v1/botfather/bots' && opts.method === 'POST') {
      return json({ ok: true, name: 'new_helper_bot', token: '123456:AA-SecretToken' });
    }
    if (url.startsWith('/api/v1/botfather/bots')) return json({ bots: [] });
    return json({}, 404);
  };
  await BF.createBot();
  assert(getEl('modal').classList.contains('show'), 'модалка токена открыта');
  assert(getEl('modal-token').textContent.includes('123456:AA-SecretToken'), 'токен показан один раз');
  assert(getEl('modal-warn').textContent.length > 20, 'предупреждение «токен-пароль»');
  const createCall = calls.find(c => c.method === 'POST' && c.url === '/api/v1/botfather/bots');
  assert(createCall, 'POST на создание бота');
  const createBody = JSON.parse(createCall.body);
  assert(createBody.initData === INIT, 'POST create: initData в теле');
  assert(createBody.name === 'new_helper_bot', 'POST create: имя');

  // 3) Публикация: POST /botfather/apps с initData и разобранными тегами.
  calls.length = 0;
  getEl('pub-title').value = 'Моё приложение';
  getEl('pub-url').value = 'https://example.com/app';
  getEl('pub-tags').value = 'бот, утилита';
  responder = (url) => {
    if (url === '/api/v1/botfather/apps') return json({ ok: true, id: 'x', status: 'pending' });
    if (url.startsWith('/api/v1/miniapps/mine')) return json({ items: [] });
    return json({}, 404);
  };
  await BF.submitApp();
  const pubCall = calls.find(c => c.url === '/api/v1/botfather/apps');
  assert(pubCall && pubCall.method === 'POST', 'POST /botfather/apps');
  const pubBody = JSON.parse(pubCall.body);
  assert(pubBody.initData === INIT, 'POST apps: initData в теле');
  assert(pubBody.url === 'https://example.com/app', 'POST apps: url');
  assert(Array.isArray(pubBody.tags) && pubBody.tags.indexOf('бот') >= 0, 'POST apps: теги разобраны');

  // 4) «Мои публикации» рендерит статусы и правильные действия.
  calls.length = 0;
  responder = (url) => {
    if (url.startsWith('/api/v1/miniapps/mine')) {
      return json({ items: [
        { id: 'a', title: 'Черновик', status: 'draft' },
        { id: 'b', title: 'Ждёт', status: 'pending' },
        { id: 'c', title: 'Живёт', status: 'published' },
        { id: 'd', title: 'Отклонён', status: 'rejected', review_note: 'мало данных' }
      ] });
    }
    return json({}, 404);
  };
  await BF.loadMine();
  const mineHtml = getEl('mine-list').innerHTML;
  assert(mineHtml.includes('Черновик') && mineHtml.includes('На модерации'), 'статусы: draft/pending');
  assert(mineHtml.includes('Опубликовано') && mineHtml.includes('Отклонено'), 'статусы: published/rejected');
  assert(mineHtml.includes('Замечание: мало данных'), 'review_note показан');
  assert(mineHtml.includes('data-mact="withdraw"'), 'pending → отозвать');
  assert(mineHtml.includes('data-mact="appeal"'), 'rejected → оспорить');
  const mineCall = calls.find(c => c.url.startsWith('/api/v1/miniapps/mine'));
  assert(mineCall.url.includes('initData=' + encodeURIComponent(INIT)), 'GET mine: initData в query');

  // 5) Подмаппинг ошибок и экранирование.
  assert(BF.errorText('bad_signature', 403).includes('Hydra'), 'bad_signature → подсказка про приложение');
  assert(BF.errorText('quota_exceeded', 429).length > 5, 'quota_exceeded → человеческий текст');
  assert(BF.esc('<img src=x onerror=1>').indexOf('<') < 0, 'esc экранирует <');

  // 5b) Подписанный initData из window.__HYDRA_INIT_DATA приоритетнее моста,
  // а гейт умеет прятаться по кнопке «Повторить» (регрессия 24.12: подпись
  // приходила позже загрузки, страница навсегда оставалась на гейте).
  const PUSHED = 'user=alice@localhost&auth_date=1700000001&query_id=q2&hash=cafe';
  sandbox.window.__HYDRA_INIT_DATA = PUSHED;
  assert(BF.initData() === PUSHED, 'initData: __HYDRA_INIT_DATA в приоритете');
  assert(BF.hasSignedInitData() === true, 'hasSignedInitData: hash= есть');
  delete sandbox.window.__HYDRA_INIT_DATA;
  assert(BF.initData() === INIT, 'initData: после очистки снова мост');
  BF.showGate();
  assert(getEl('gate').classList.contains('show'), 'гейт показан');
  responder = (url) => url.startsWith('/api/v1/botfather/bots') ? json({ bots: [] }) : json({}, 404);
  getEl('gate-retry').dispatch('click');
  await new Promise(r => setTimeout(r, 20));
  assert(!getEl('gate').classList.contains('show'), 'гейт спрятался по «Повторить»');

  // 6) Без window.Hydra: экран «откройте из приложения» и ноль запросов.
  calls.length = 0;
  const noHydra = {
    window: null, document: documentStub,
    navigator: { clipboard: { writeText: () => Promise.resolve() } },
    fetch: mockFetch, setTimeout: () => 0, clearTimeout: () => {},
    console, confirm: () => true
  };
  noHydra.window = noHydra; // Hydra намеренно не выставляем
  vm.runInNewContext(CODE, noHydra, { filename: 'botfather-no-hydra.js' });
  assert(getEl('gate').classList.contains('show'), 'без Hydra: экран-подсказка');
  assert(calls.length === 0, 'без Hydra: запросов не делаем');

  console.log('passed checks:', passed);
  console.log('RESULT: OK');
}

main().catch(e => { console.error('FAIL:', e && e.stack || e); process.exit(1); });
