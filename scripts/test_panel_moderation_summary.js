'use strict';
// Self-test для сводки модерации на дашборде панели (server-admin/app.js).
// app.js — IIFE, который на загрузке трогает DOM, поэтому целиком в Node не
// грузится. Вырезаем чистую функцию moderationDashPanel и гоняем её с
// минимальными зависимостями (esc/card/fmtDurationSec/fmtDateTime).

const fs = require('fs');
const path = require('path');

const SRC = fs.readFileSync(path.join(__dirname, '..', 'server-admin', 'app.js'), 'utf8');

function extractFunction(src, name){
  const start = src.indexOf('function ' + name + '(');
  if (start < 0) throw new Error('function ' + name + ' не найдена');
  let i = src.indexOf('{', start);
  let depth = 0;
  for (; i < src.length; i++){
    const ch = src[i];
    if (ch === '{') depth++;
    else if (ch === '}'){ depth--; if (depth === 0) return src.slice(start, i + 1); }
  }
  throw new Error('не найден конец функции ' + name);
}

const FN = extractFunction(SRC, 'moderationDashPanel');

const esc = (s) => String(s ?? '').replace(/[&<>'"]/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;',"'":'&#39;','"':'&quot;'}[c]));
const card = (title, kpi, sub) => `<div class="card"><h3>${esc(title)}</h3><div class="kpi">${esc(kpi)}</div><div class="sub">${esc(sub||'')}</div></div>`;
function fmtDurationSec(sec){
  if (sec === null || sec === undefined || sec === '') return '—';
  sec = Number(sec);
  if (!isFinite(sec) || sec < 0) return '—';
  if (sec < 60) return Math.round(sec) + ' с';
  const m = Math.floor(sec / 60);
  if (m < 60) return m + ' мин';
  const h = Math.floor(m / 60); const rm = m % 60;
  if (h < 48) return h + ' ч ' + rm + ' мин';
  const d = Math.floor(h / 24); const rh = h % 24;
  return d + ' д ' + rh + ' ч';
}
const fmtDateTime = (v) => String(v || '');

// Собираем функцию в песочнице с теми же именами зависимостей.
const factory = new Function('esc', 'card', 'fmtDurationSec', 'fmtDateTime',
  FN + '; return moderationDashPanel;');
const moderationDashPanel = factory(esc, card, fmtDurationSec, fmtDateTime);

let checks = 0;
function assert(cond, msg){
  checks++;
  if (!cond){ console.error('FAIL: ' + msg); process.exit(1); }
}

// 1. Пустые/битые данные не роняют дашборд и не рисуют блок.
assert(moderationDashPanel(null) === '', 'null -> пустая строка');
assert(moderationDashPanel(undefined) === '', 'undefined -> пустая строка');
assert(moderationDashPanel({}) .indexOf('Модерация · сводка') >= 0, 'пустой объект -> блок с нулями');

// 2. Нормальные счётчики попадают в разметку.
const full = moderationDashPanel({
  queue_pending: 4,
  submissions: { total: 7, approved: 3, rejected: 2, reject_rate_pct: 40,
    by_status: { pending: 2 }, avg_review_sec: 3600, median_review_sec: 1800 },
  items: { total: 5, by_status: { published: 3 } },
  appeals: { by_status: { open: 1 } },
  comments: { by_status: { pending: 1 } },
  recent: [{ ts: '2026-12-20T10:00:00Z', actor: 'admin', action: 'approve', item_id: 'app1', note: 'ok' }],
});
assert(full.indexOf('Модерация · сводка') >= 0, 'заголовок');
assert(full.indexOf('Очередь ждёт') >= 0, 'карточка очереди');
assert(full.indexOf('40%') >= 0, 'доля отказов');
assert(full.indexOf('1 ч 0 мин') >= 0, 'среднее время ревью форматируется');
assert(full.indexOf('approve') >= 0, 'последние действия');
assert(full.indexOf('dashModOpen') >= 0, 'кнопка перехода в метрики');

// 3. Пользовательский ввод экранируется (note/actor).
const evil = moderationDashPanel({
  submissions: {}, items: {}, appeals: {}, comments: {},
  recent: [{ ts: 'x', actor: '<b>a</b>', action: 'approve', item_id: 'i', note: '<script>alert(1)</script>' }],
});
assert(evil.indexOf('<script>alert(1)</script>') < 0, 'note экранируется');
assert(evil.indexOf('&lt;script&gt;') >= 0, 'note экранирован в HTML');
assert(evil.indexOf('&lt;b&gt;a&lt;/b&gt;') >= 0, 'actor экранируется');

// 4. Без recent таблица не рисуется (компактный вид).
const compact = moderationDashPanel({ submissions: {}, items: {}, appeals: {}, comments: {} });
assert(compact.indexOf('<table') < 0, 'без recent нет таблицы');

console.log('passed checks: ' + checks + '\nRESULT: OK');
