/* Hydra Web (PWA) — реальный вход/регистрация + XMPP over WebSocket (RFC 7395).
   В веб-версии реализовано E2E-шифрование Hydra (ECDH P-256 + HKDF-SHA256 +
   AES-256-GCM), совместимое с Android-клиентом: HGKEY1/HGENC1. */
(() => {
  'use strict';

  // ---------- Константы ----------
  const XMPP_DOMAIN = 'localhost';
  const CONF_DOMAIN = 'conference.localhost';
  const WS_PATH = '/websocket';
  const AUTH_BASE = ''; // same-origin, Caddy проксирует /api/auth/* в server-admin
  const RESOURCE = 'hydra-web';
  const NS = {
    framing: 'urn:ietf:params:xml:ns:xmpp-framing',
    sasl: 'urn:ietf:params:xml:ns:xmpp-sasl',
    bind: 'urn:ietf:params:xml:ns:xmpp-bind',
    session: 'urn:ietf:params:xml:ns:xmpp-session',
    roster: 'jabber:iq:roster',
    client: 'jabber:client',
    mam: 'urn:xmpp:mam:2',
    forward: 'urn:xmpp:forward:0',
    delay: 'urn:xmpp:delay',
    rsm: 'http://jabber.org/protocol/rsm',
    carbons: 'urn:xmpp:carbons:2',
    private: 'jabber:iq:private',
    bookmarks: 'storage:bookmarks',
    muc: 'http://jabber.org/protocol/muc',
    mucOwner: 'http://jabber.org/protocol/muc#owner',
    data: 'jabber:x:data',
    reply: 'urn:xmpp:reply:0',
    hgReply: 'urn:haligali:reply:0',
    retract: 'urn:xmpp:message-retract:1',
    receipts: 'urn:xmpp:receipts',
    chatMarkers: 'urn:xmpp:chat-markers:0',
    vcard: 'vcard-temp',
  };
  const MSG_PRIVACY_FIELD = 'X-HYDRA-MSG-PRIVACY';
  const PRIVACY_CACHE_MS = 60000;
  const STORAGE_KEY = 'hydra-web-session';
  const THEME_KEY = 'hydra-theme';
  const INSTALL_SNOOZE_KEY = 'hydra-install-snooze-v2';
  const INSTALL_SNOOZE_MS = 3 * 24 * 60 * 60 * 1000;

  // ---------- Утилиты ----------
  const $ = (sel, root = document) => root.querySelector(sel);
  const $$ = (sel, root = document) => Array.from(root.querySelectorAll(sel));
  const esc = (s) => String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
  const uid = (p) => (p || 'id') + '-' + Math.random().toString(36).slice(2, 10) + Date.now().toString(36).slice(-4);
  const bare = (jid) => String(jid || '').split('/')[0].trim().toLowerCase();
  const local = (jid) => bare(jid).split('@')[0];
  const resource = (jid) => { const s = String(jid || ''); const i = s.indexOf('/'); return i >= 0 ? s.slice(i + 1) : ''; };
  const isMucJid = (jid) => bare(jid).endsWith('@' + CONF_DOMAIN);

  function avatarColor(name) {
    const colors = ['var(--avatar-1)', 'var(--avatar-2)', 'var(--avatar-3)', 'var(--avatar-4)', 'var(--avatar-5)', 'var(--avatar-6)', 'var(--avatar-7)'];
    let h = 0; const s = String(name || 'x');
    for (let i = 0; i < s.length; i++) h = ((h << 5) - h) + s.charCodeAt(i);
    return colors[Math.abs(h) % colors.length];
  }
  function initials(name) {
    const s = String(name || '?').replace(/^@/, '').trim();
    if (!s) return '?';
    const parts = s.split(/[\s._-]+/).filter(Boolean);
    if (parts.length >= 2) return (parts[0][0] + parts[1][0]).toUpperCase();
    return s.slice(0, 2).toUpperCase();
  }
  // ---------- Аватары (vCard PHOTO, кроп в круге, GIF, история) ----------
  const AVATAR_HISTORY_PREFIX = 'hydra-avatar-history:';
  const avatarCache = new Map();   // bare jid -> {url, dataUrl, mime, at}
  const avatarTried = new Map();   // bare jid -> timestamp последней попытки
  const avatarLoading = new Set();
  function bytesToB64(bytes) {
    const u8 = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
    let bin = '';
    const chunk = 0x8000;
    for (let i = 0; i < u8.length; i += chunk) {
      bin += String.fromCharCode.apply(null, u8.subarray(i, i + chunk));
    }
    return btoa(bin);
  }
  function isGifBytes(bytes) {
    return bytes && bytes.length >= 6 && bytes[0] === 0x47 && bytes[1] === 0x49 && bytes[2] === 0x46
      && bytes[3] === 0x38 && (bytes[4] === 0x37 || bytes[4] === 0x39) && bytes[5] === 0x61;
  }
  function avatarUrlFor(jid) {
    const a = avatarCache.get(bare(jid));
    return a && a.url ? a.url : '';
  }
  function setAvatarCache(jid, bytes, mime) {
    const j = bare(jid);
    if (!j || !bytes || !bytes.length) return null;
    const old = avatarCache.get(j);
    if (old && old.url && old.url.startsWith('blob:') && old.mime !== 'image/gif-history') {
      try { URL.revokeObjectURL(old.url); } catch (_) {}
    }
    const type = mime || 'image/jpeg';
    let url;
    try {
      url = URL.createObjectURL(new Blob([bytes], { type }));
    } catch (_) {
      url = 'data:' + type + ';base64,' + bytesToB64(bytes);
    }
    let dataUrl = old && old.dataUrl ? old.dataUrl : '';
    if (j === bare(myJid())) {
      try { dataUrl = 'data:' + type + ';base64,' + bytesToB64(bytes); } catch (_) {}
    }
    const item = { url, dataUrl, mime: type, at: Date.now() };
    avatarCache.set(j, item);
    return item;
  }
  function avatarHtml(jid, name, extraClass = '') {
    const url = avatarUrlFor(jid);
    const label = name || (jid ? local(jid) : '?');
    if (url) return `<span class="avatar ${extraClass}"><img src="${esc(url)}" alt=""></span>`;
    return `<span class="avatar ${extraClass}" style="--avatar:${esc(avatarColor(label || jid || '?'))}">${esc(initials(label))}</span>`;
  }
  function avatarHistoryKey() { return AVATAR_HISTORY_PREFIX + local(myJid() || 'anon'); }
  function loadAvatarHistory() {
    try {
      const raw = localStorage.getItem(avatarHistoryKey());
      const arr = raw ? JSON.parse(raw) : [];
      return Array.isArray(arr) ? arr.filter((x) => x && typeof x.url === 'string') : [];
    } catch (_) { return []; }
  }
  function saveAvatarHistory(list) {
    try {
      localStorage.setItem(avatarHistoryKey(), JSON.stringify(list.slice(0, 30)));
      return true;
    } catch (_) {
      // Квота localStorage: выкидываем самые старые записи и пробуем снова.
      if (list.length > 1) {
        try { localStorage.setItem(avatarHistoryKey(), JSON.stringify(list.slice(0, Math.max(1, Math.floor(list.length / 2))))); return true; } catch (_) {}
      }
      return false;
    }
  }
  function recordOwnAvatarHistory(bytes, mime) {
    try {
      if (!bytes || !bytes.length || bytes.length > 2500 * 1024) return;
      const url = 'data:' + (mime || 'image/jpeg') + ';base64,' + bytesToB64(bytes);
      const list = loadAvatarHistory().filter((x) => x.url !== url);
      list.unshift({ url, ts: Date.now(), mime: mime || 'image/jpeg' });
      saveAvatarHistory(list);
    } catch (_) {}
  }
  async function fetchAvatarFor(jid, force = false) {
    const j = bare(jid);
    if (!j) return;
    if (!force && (avatarCache.has(j) || avatarLoading.has(j) || xmpp.status !== 'online')) return;
    const tried = avatarTried.get(j) || 0;
    if (!force && Date.now() - tried < 5 * 60 * 1000) return;
    if (avatarLoading.has(j)) return;
    avatarTried.set(j, Date.now());
    avatarLoading.add(j);
    try {
      const photo = await xmpp.fetchAvatarPhoto(j, 8000);
      if (photo && photo.bytes && photo.bytes.length) {
        const item = setAvatarCache(j, photo.bytes, photo.mime);
        if (j === bare(myJid()) && item) {
          // Первый вход в веб-версию: сохраняем текущий серверный аватар
          // (в т.ч. дефолтный) в историю, чтобы он был виден в галерее.
          const hist = loadAvatarHistory();
          if (!hist.length && item.dataUrl) {
            saveAvatarHistory([{ url: item.dataUrl, ts: Date.now(), mime: item.mime }]);
          }
        }
      } else {
        const old = avatarCache.get(j);
        if (old && old.url && old.url.startsWith('blob:')) { try { URL.revokeObjectURL(old.url); } catch (_) {} }
        avatarCache.delete(j);
      }
    } catch (_) {
      // Профиль недоступен — остаётся аватар по инициалам.
    } finally {
      avatarLoading.delete(j);
      onAvatarUpdated(j);
    }
  }
  function onAvatarUpdated(jid) {
    try { renderProfile(); } catch (_) {}
    try { renderChats(); } catch (_) {}
    try { if (state.chatId) renderMessages(); } catch (_) {}
    try { renderFriendRequests(); } catch (_) {}
  }
  function fmtTime(ts) {
    if (!ts) return '';
    const d = new Date(ts);
    if (Number.isNaN(d.getTime())) return '';
    const now = new Date();
    const sameDay = d.getFullYear() === now.getFullYear() && d.getMonth() === now.getMonth() && d.getDate() === now.getDate();
    const pad = (n) => String(n).padStart(2, '0');
    if (sameDay) return pad(d.getHours()) + ':' + pad(d.getMinutes());
    const yesterday = new Date(now); yesterday.setDate(now.getDate() - 1);
    if (d.getFullYear() === yesterday.getFullYear() && d.getMonth() === yesterday.getMonth() && d.getDate() === yesterday.getDate()) return 'вчера';
    return pad(d.getDate()) + '.' + pad(d.getMonth() + 1);
  }
  function fmtDay(ts) {
    const d = new Date(ts);
    if (Number.isNaN(d.getTime())) return '';
    const now = new Date();
    const same = d.getFullYear() === now.getFullYear() && d.getMonth() === now.getMonth() && d.getDate() === now.getDate();
    if (same) return 'Сегодня';
    const y = new Date(now); y.setDate(now.getDate() - 1);
    if (d.getFullYear() === y.getFullYear() && d.getMonth() === y.getMonth() && d.getDate() === y.getDate()) return 'Вчера';
    const months = ['января','февраля','марта','апреля','мая','июня','июля','августа','сентября','октября','ноября','декабря'];
    return d.getDate() + ' ' + months[d.getMonth()];
  }
  function xmlEscape(s) {
    return String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&apos;');
  }
  function b64utf8(s) {
    const bytes = new TextEncoder().encode(String(s));
    let bin = '';
    for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
    return btoa(bin);
  }
  function parseXml(s) {
    return new DOMParser().parseFromString(s, 'application/xml');
  }
  function isXmlError(doc) {
    return !doc || doc.getElementsByTagName('parsererror').length > 0;
  }
  function localName(el) { return el.localName || el.nodeName || ''; }
  function byNs(parent, ns, name) {
    const all = parent.getElementsByTagNameNS ? parent.getElementsByTagNameNS(ns, name) : [];
    return all && all.length ? all[0] : null;
  }
  function allByNs(parent, ns, name) {
    const all = parent.getElementsByTagNameNS ? parent.getElementsByTagNameNS(ns, name) : [];
    return Array.from(all || []);
  }
  function directChild(parent, name) {
    for (const n of Array.from(parent.children || [])) if (localName(n) === name) return n;
    return null;
  }
  function directChildren(parent, name) {
    return Array.from(parent.children || []).filter((n) => localName(n) === name);
  }
  function textOf(el) { return el ? (el.textContent || '').trim() : ''; }

  function isHiddenBody(body) {
    const t = String(body || '').trim();
    if (!t) return true;
    // HGMEDIA1 и HGBTN1 — видимые полезные нагрузки, остальные HG*-сервисные
    // сообщения (ключи, реакции, конфиги комнат, голосования и т.п.) скрываем.
    if (/^HG(MEDIA1|BTN1):/i.test(t)) return false;
    // HGENC1 — зашифрованное сообщение Android-клиента: показываем как
    // placeholder (см. displayBody), а не прячем. Служебные ON/OFF скрываем.
    if (/^HGENC1:/i.test(t)) return /^HGENC1:(ON|OFF)$/i.test(t);
    if (/^HG[A-Z0-9_]+1[:\n\r]/i.test(t)) return true;
    if (/^HGKEY\d*:/i.test(t)) return true;
    return false;
  }
  function parseMediaBody(body) {
    const raw = String(body || '');
    if (!raw.startsWith('HGMEDIA1:')) return null;
    try {
      const o = JSON.parse(raw.slice('HGMEDIA1:'.length));
      const kind = String(o.kind || 'file');
      let items = [];
      if (Array.isArray(o.items) && o.items.length) {
        items = o.items.map((it) => ({
          kind: String(it.kind || kind),
          url: String(it.url || ''),
          key: String(it.key || ''),
          mime: String(it.mime || ''),
          name: String(it.name || ''),
        }));
      } else {
        items = [{ kind, url: String(o.url || ''), key: String(o.key || ''), mime: String(o.mime || ''), name: String(o.name || '') }];
      }
      return {
        kind,
        url: String(o.url || items[0].url || ''),
        key: String(o.key || items[0].key || ''),
        mime: String(o.mime || items[0].mime || ''),
        name: String(o.name || ''),
        dur: Number(o.dur || 0),
        w: Number(o.w || 0),
        h: Number(o.h || 0),
        wave: String(o.wave || ''),
        caption: String(o.caption || ''),
        orig: !!o.orig,
        reply: String(o.reply || ''),
        replyPreview: String(o.replyPreview || ''),
        items,
      };
    } catch (_) { return null; }
  }
  function mediaLabel(media) {
    if (!media) return '';
    if (media.kind === 'image') return '📷 Фото';
    if (media.kind === 'video') return '🎬 Видео';
    if (media.kind === 'voice') return '🎤 Голосовое';
    if (media.kind === 'audio') return '🎵 Аудио';
    if (media.kind === 'sticker') return 'Стикер';
    return '📎 ' + (media.name || 'Файл');
  }
  function displayBody(body) {
    const t = String(body || '').trim();
    if (t.startsWith('HGENC1:') && !/^HGENC1:(ON|OFF)$/i.test(t)) {
      return '[Зашифрованное сообщение] Ожидаем ключ шифрования…';
    }
    if (t.startsWith('HGBTN1:')) {
      try {
        const payload = JSON.parse(t.slice('HGBTN1:'.length));
        return payload.text || '[Кнопки бота]';
      } catch (_) { return '[Кнопки бота]'; }
    }
    if (t.startsWith('HGMEDIA1:')) {
      const media = parseMediaBody(t);
      return (media && media.caption) || mediaLabel(media) || '📎 Файл';
    }
    return t;
  }

  function normalizeUser(input) {
    let s = String(input || '').trim().toLowerCase();
    if (!s) return '';
    // убрать домен/ресурс/префиксы
    s = s.replace(/^xmpp:/, '').replace(/^@/, '');
    s = s.split('/')[0];
    if (s.includes('@')) s = s.split('@')[0];
    return s;
  }
  function validateUsername(u) {
    if (!/^[a-z][a-z0-9_]{2,29}$/.test(u)) return 'Логин: 3–30 символов, латиница/цифры/_ , начинается с буквы.';
    if (u.endsWith('_bot')) return 'Имя не может заканчиваться на _bot.';
    const reserved = new Set(['admin','administrator','botfather','botfather_bot','support','system','root','owner','xmpp','server','official','help','test','null','webmaster','postmaster','hydra','haligali','moderator','mod','api','users','user','channels','channel','groups','group','chat','chats','search','catalog','settings','profile','news','info','about','login','register','home','welcome','security','abuse','service','staff','team','mail','press','office']);
    if (reserved.has(u)) return 'Это имя зарезервировано.';
    return null;
  }
  function userJid(u) { return normalizeUser(u) + '@' + XMPP_DOMAIN; }

  // Правила адресов комнат Hydra: _group для групп, _channel для каналов.
  function transliterateRu(input) {
    const map = {
      а:'a', б:'b', в:'v', г:'g', д:'d', е:'e', ё:'e', ж:'zh', з:'z', и:'i', й:'y',
      к:'k', л:'l', м:'m', н:'n', о:'o', п:'p', р:'r', с:'s', т:'t', у:'u', ф:'f',
      х:'h', ц:'c', ч:'ch', ш:'sh', щ:'sch', ъ:'', ы:'y', ь:'', э:'e', ю:'yu', я:'ya'
    };
    return String(input || '').toLowerCase().split('').map((ch) => (ch in map ? map[ch] : ch)).join('');
  }
  function roomHandle(raw, isGroup) {
    const suffix = isGroup ? '_group' : '_channel';
    let base = transliterateRu(raw).toLowerCase().replace(/[^a-z0-9_]/g, '');
    base = base.replace(/_(group|channel)$/, '');
    base = base.replace(/^_+/, '').replace(/_+$/g, '');
    if (!base) base = 'chat' + String(Date.now()).slice(-6);
    if (!/^[a-z]/.test(base)) base = 'r' + base;
    const maxBase = 30 - suffix.length;
    if (base.length > maxBase) base = base.slice(0, maxBase);
    while (base.length < 2) base += 'x';
    return base + suffix;
  }

  // ---------- Хранилище сессии ----------
  function loadSession() {
    try { return JSON.parse(localStorage.getItem(STORAGE_KEY) || 'null'); } catch (_) { return null; }
  }
  function saveSession(s) {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(s));
  }
  function clearSession() {
    localStorage.removeItem(STORAGE_KEY);
  }

  // ---------- E2E-шифрование (совместимо с Android Crypto.java) ----------
  // Android использует ECDH P-256 + HKDF-SHA256 + AES-256-GCM и формат
  // HGKEY1:<SPKI> / HGENC1:<base64(iv||ciphertext||tag)>. Здесь повторяем
  // тот же протокол на WebCrypto, чтобы веб и Android читали друг друга.
  const E2E_STORAGE_PREFIX = 'hydra-web-e2e-v1:';
  const E2E_SPKI_PREFIX = new Uint8Array([
    0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x02, 0x01,
    0x06, 0x08, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00
  ]);
  const E2E_SALT = new TextEncoder().encode('Hydra/ECDH-HKDF/v1');
  const E2E_INFO = new TextEncoder().encode('Hydra/ECDH/fallback');

  function bytesEqual(a, b) {
    if (!a || !b || a.length !== b.length) return false;
    for (let i = 0; i < a.length; i++) if (a[i] !== b[i]) return false;
    return true;
  }

  function parseP256Spki(pubB64) {
    const clean = String(pubB64 || '').replace(/\s+/g, '');
    if (!clean || !/^[A-Za-z0-9+/]+=*$/.test(clean)) throw new Error('bad_key');
    const raw = b64ToBytes(clean);
    // SPKI P-256: 26 байт ASN.1-заголовка + 65 байт несжатой точки (0x04 || X || Y).
    if (raw.length !== 91 || raw[26] !== 0x04) throw new Error('bad_key');
    for (let i = 0; i < E2E_SPKI_PREFIX.length; i++) {
      if (raw[i] !== E2E_SPKI_PREFIX[i]) throw new Error('bad_key');
    }
    return { raw, clean };
  }

  async function importP256Public(pubB64) {
    const { raw } = parseP256Spki(pubB64);
    return crypto.subtle.importKey('spki', raw, { name: 'ECDH', namedCurve: 'P-256' }, false, []);
  }

  async function hmacSha256(keyBytes, dataBytes) {
    const key = await crypto.subtle.importKey('raw', keyBytes, { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']);
    return new Uint8Array(await crypto.subtle.sign('HMAC', key, dataBytes));
  }

  async function deriveE2EKeys(privKey, peerPubB64) {
    const pubKey = await importP256Public(peerPubB64);
    const secret = new Uint8Array(await crypto.subtle.deriveBits({ name: 'ECDH', public: pubKey }, privKey, 256));
    // HKDF-SHA256 (одна итерация — 32 байта): PRK=HMAC(salt, secret), OKM=HMAC(PRK, info||0x01).
    const prk = await hmacSha256(E2E_SALT, secret);
    const infoPlus = new Uint8Array(E2E_INFO.length + 1);
    infoPlus.set(E2E_INFO, 0);
    infoPlus[E2E_INFO.length] = 0x01;
    const hkdf = await hmacSha256(prk, infoPlus);
    // Старый Android-клиент мог шифровать на SHA-256(ECDH secret) — оставляем fallback.
    const legacy = new Uint8Array(await crypto.subtle.digest('SHA-256', secret));
    return [hkdf, legacy];
  }

  class HydraE2E {
    constructor() {
      this.username = '';
      this.storageKey = '';
      this.privKey = null;
      this.privB64 = '';
      this.pubB64 = '';
      this.peers = {};
    }

    async init(username) {
      this.username = String(username || '').toLowerCase();
      this.storageKey = E2E_STORAGE_PREFIX + this.username;
      if (!window.crypto || !crypto.subtle) throw new Error('WebCrypto недоступен');
      let stored = null;
      try { stored = JSON.parse(localStorage.getItem(this.storageKey) || 'null'); } catch (_) {}
      if (stored && stored.v === 1 && stored.priv && stored.pub && stored.peers && typeof stored.peers === 'object') {
        try {
          parseP256Spki(stored.pub);
          const privKey = await crypto.subtle.importKey(
            'pkcs8', b64ToBytes(stored.priv), { name: 'ECDH', namedCurve: 'P-256' }, false, ['deriveBits']
          );
          this.privKey = privKey;
          this.privB64 = stored.priv;
          this.pubB64 = stored.pub;
          this.peers = {};
          for (const [peer, rec] of Object.entries(stored.peers)) {
            if (!rec || typeof rec !== 'object') continue;
            const history = Array.isArray(rec.history)
              ? rec.history.filter((x) => typeof x === 'string' && x).slice(0, 3)
              : [];
            this.peers[peer] = {
              current: typeof rec.current === 'string' ? rec.current : '',
              history,
              ts: Number(rec.ts) || 0,
              updatedAt: Number(rec.updatedAt) || 0,
            };
          }
          return this;
        } catch (e) {
          console.warn('Hydra E2E: не удалось загрузить ключ, создаём новый', e);
        }
      }
      const pair = await crypto.subtle.generateKey({ name: 'ECDH', namedCurve: 'P-256' }, true, ['deriveBits']);
      const privRaw = new Uint8Array(await crypto.subtle.exportKey('pkcs8', pair.privateKey));
      const pubRaw = new Uint8Array(await crypto.subtle.exportKey('spki', pair.publicKey));
      this.privB64 = bytesToB64(privRaw);
      this.pubB64 = bytesToB64(pubRaw);
      this.privKey = await crypto.subtle.importKey(
        'pkcs8', privRaw, { name: 'ECDH', namedCurve: 'P-256' }, false, ['deriveBits']
      );
      this.peers = {};
      this._save();
      return this;
    }

    _save() {
      if (!this.storageKey) return;
      try {
        localStorage.setItem(this.storageKey, JSON.stringify({
          v: 1, priv: this.privB64, pub: this.pubB64, peers: this.peers
        }));
      } catch (_) { /* приватный режим/переполнение — ключ живёт до перезагрузки */ }
    }

    hasKey(peer) {
      const rec = this.peers[bare(peer)];
      return !!(rec && rec.current);
    }

    getPeerKey(peer) {
      const rec = this.peers[bare(peer)];
      return rec ? rec.current || '' : '';
    }

    /** Сохраняет ключ собеседника. archived-ключи не перетирают более свежий. */
    storePeerKey(peer, pubB64, ts, archived = false) {
      const p = bare(peer);
      if (!p || !pubB64) return { changed: false };
      let rec = this.peers[p];
      if (!rec) rec = { current: '', history: [], ts: 0, updatedAt: 0 };
      if (archived && rec.current) {
        if (pubB64 === rec.current) {
          if (ts && ts > (rec.ts || 0)) { rec.ts = ts; this._save(); }
          return { changed: false };
        }
        if (!ts || ts <= (rec.ts || 0)) return { changed: false };
      }
      if (rec.current === pubB64) {
        if (ts && ts > (rec.ts || 0)) { rec.ts = ts; this._save(); }
        return { changed: false };
      }
      if (rec.current && rec.current !== pubB64) {
        rec.history = [rec.current, ...(rec.history || []).filter((x) => x !== rec.current && x !== pubB64)].slice(0, 3);
      }
      rec.current = pubB64;
      rec.ts = ts || Date.now();
      rec.updatedAt = Date.now();
      this.peers[p] = rec;
      this._save();
      return { changed: true };
    }

    /** Убирает текущий ключ (при ошибке расшифровки), сохраняя историю для старых сообщений. */
    removeCurrentKey(peer) {
      const p = bare(peer);
      const rec = this.peers[p];
      if (!rec || !rec.current) return;
      rec.history = [rec.current, ...(rec.history || []).filter((x) => x !== rec.current)].slice(0, 3);
      rec.current = '';
      rec.updatedAt = Date.now();
      this._save();
    }

    async encrypt(peer, plaintext) {
      const rec = this.peers[bare(peer)];
      if (!rec || !rec.current) throw new Error('no_key');
      const keys = await deriveE2EKeys(this.privKey, rec.current);
      const key = await crypto.subtle.importKey('raw', keys[0], { name: 'AES-GCM' }, false, ['encrypt']);
      const iv = crypto.getRandomValues(new Uint8Array(12));
      const cipher = new Uint8Array(await crypto.subtle.encrypt(
        { name: 'AES-GCM', iv, tagLength: 128 }, key, new TextEncoder().encode(String(plaintext))
      ));
      const wire = new Uint8Array(iv.length + cipher.length);
      wire.set(iv, 0);
      wire.set(cipher, iv.length);
      return 'HGENC1:' + bytesToB64(wire);
    }

    async decrypt(peer, body) {
      const raw = String(body || '').trim();
      if (!/^HGENC1:/i.test(raw)) throw new Error('bad_format');
      const wire = b64ToBytes(raw.slice('HGENC1:'.length));
      if (wire.length < 12 + 16) throw new Error('bad_format');
      const iv = wire.slice(0, 12);
      const cipher = wire.slice(12);
      const rec = this.peers[bare(peer)];
      if (!rec) throw new Error('no_key');
      const candidates = [];
      if (rec.current) candidates.push(rec.current);
      for (const h of rec.history || []) if (h && !candidates.includes(h)) candidates.push(h);
      if (!candidates.length) throw new Error('no_key');
      for (const pub of candidates) {
        let keys;
        try { keys = await deriveE2EKeys(this.privKey, pub); } catch (_) { continue; }
        for (const rawKey of keys) {
          try {
            const key = await crypto.subtle.importKey('raw', rawKey, { name: 'AES-GCM' }, false, ['decrypt']);
            const plain = await crypto.subtle.decrypt({ name: 'AES-GCM', iv, tagLength: 128 }, key, cipher);
            return new TextDecoder().decode(plain);
          } catch (_) { /* пробуем следующий ключ/fallback */ }
        }
      }
      throw new Error('decrypt_failed');
    }
  }

  // ---------- XMPP клиент (WebSocket + XMPP framing) ----------
  class XmppClient {
    constructor() {
      this.ws = null;
      this.jid = '';
      this.pass = '';
      this.status = 'offline'; // offline|connecting|online|error
      this.onStatus = () => {};
      this.onMessage = () => {}; // {from,to,body,ts,id,type,fromSelf}
      this.onRoster = () => {};  // [{jid,name}]
      this.onPresence = () => {};
      this._queue = [];
      this._pending = new Map(); // id -> {resolve,reject,timeout}
      this._afterAuthOpen = false;
      this._bound = false;
      this._manualClose = false;
      this._connectPromise = null;
      this._connectSeq = 0;
      this._reconnectTimer = null;
      this._reconnectDelay = 1500;
      this._e2e = null;
      this._e2eReady = Promise.resolve(null);
      this._e2eChain = Promise.resolve();
      this._pendingEncrypted = new Map(); // peer -> [{...message}]
      this._lastForceAt = new Map();
      this._lastReplyAt = new Map();
      this._lastProactiveAt = new Map();
      this._lastWasReply = new Map();
    }

    connect({ jid, password }) {
      const nextJid = bare(jid);
      // Same in-flight attempt (e.g. watchdog reconnect) can share the promise.
      if (this._connectPromise && this.jid === nextJid && this.pass === password) {
        return this._connectPromise;
      }
      // Account switched / logout+register: never hand back the previous
      // account's in-flight connect promise or socket.
      if (this._connectPromise) this._abortConnect('Отменено');
      const seq = ++this._connectSeq;
      this.jid = nextJid;
      this.pass = password;
      this._manualClose = false;
      // Ключи E2E поднимаем до bind/presence, чтобы первые же сообщения могли шифроваться.
      this._pendingEncrypted.clear();
      this._e2eChain = Promise.resolve();
      this._lastForceAt.clear();
      this._lastReplyAt.clear();
      this._lastProactiveAt.clear();
      this._lastWasReply.clear();
      this._e2e = new HydraE2E();
      this._e2eReady = this._e2e.init(local(this.jid)).catch((e) => {
        console.warn('Hydra E2E: инициализация недоступна', e);
        this._e2e = null;
        return null;
      });
      this._connectPromise = new Promise((resolve, reject) => {
        this._connectResolve = resolve;
        this._connectReject = reject;
        this._doConnect();
      }).finally(() => {
        if (this._connectSeq === seq) this._connectPromise = null;
      });
      return this._connectPromise;
    }

    _abortConnect(msg) {
      const rej = this._connectReject;
      this._connectResolve = null;
      this._connectReject = null;
      this._connectSeq++;
      this._connectPromise = null;
      this._cleanupSocket();
      this._rejectAllPending(msg);
      this._bound = false;
      this._afterAuthOpen = false;
      if (rej) rej(new Error(msg));
    }

    _setStatus(s, detail) {
      this.status = s;
      this.onStatus(s, detail || '');
    }

    _doConnect() {
      this._cleanupSocket();
      this._bound = false;
      this._afterAuthOpen = false;
      this._setStatus('connecting');
      const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
      const url = proto + '//' + location.host + WS_PATH;
      let ws;
      try {
        ws = new WebSocket(url, 'xmpp');
      } catch (e) {
        this._failConnect(e.message || 'WebSocket error');
        return;
      }
      this.ws = ws;
      ws.onopen = () => {
        if (this.ws !== ws) return;
        this._sendRaw(`<open xmlns='${NS.framing}' to='${xmlEscape(XMPP_DOMAIN)}' version='1.0' xml:lang='ru'/>`);
      };
      ws.onerror = () => { /* onclose обработает */ };
      ws.onclose = () => {
        if (this.ws !== ws) return;
        const wasManual = this._manualClose;
        const wasBound = this._bound;
        this.ws = null;
        this._rejectAllPending('Соединение закрыто');
        if (!wasManual && this._connectReject) {
          this._failConnect('Не удалось подключиться к серверу');
        }
        if (wasBound && !wasManual) {
          this._setStatus('offline', 'Соединение потеряно');
          this._scheduleReconnect();
        } else if (!wasManual && !wasBound) {
          this._setStatus('error', 'Соединение закрыто');
        } else {
          this._setStatus('offline');
        }
      };
      ws.onmessage = (ev) => { if (this.ws === ws) this._onRaw(ev.data); };
    }

    _failConnect(msg) {
      const rej = this._connectReject;
      this._connectReject = null;
      this._connectResolve = null;
      this._setStatus('error', msg);
      if (rej) rej(new Error(msg));
    }

    _okConnect() {
      const res = this._connectResolve;
      this._connectResolve = null;
      this._connectReject = null;
      this._reconnectDelay = 1500;
      if (res) res();
    }

    _scheduleReconnect() {
      if (this._manualClose || this._reconnectTimer || !this.jid || !this.pass) return;
      const delay = this._reconnectDelay;
      this._reconnectDelay = Math.min(this._reconnectDelay * 1.8, 15000);
      this._reconnectTimer = setTimeout(() => {
        this._reconnectTimer = null;
        if (this._manualClose) return;
        this.connect({ jid: this.jid, password: this.pass }).catch(() => {});
      }, delay);
    }

    _cleanupSocket() {
      if (this._reconnectTimer) { clearTimeout(this._reconnectTimer); this._reconnectTimer = null; }
      if (this.ws) {
        try { this.ws.onopen = this.ws.onclose = this.ws.onerror = this.ws.onmessage = null; this.ws.close(); } catch (_) {}
        this.ws = null;
      }
    }

    disconnect() {
      this._manualClose = true;
      this._reconnectDelay = 1500;
      // Also settle an in-flight connect promise; leaving it pending kept
      // _connectPromise non-null forever and made the next login reuse it.
      this._abortConnect('Отключено');
      this._setStatus('offline');
    }

    _rejectAllPending(reason) {
      for (const [id, p] of this._pending) {
        clearTimeout(p.timeout);
        p.reject(new Error(reason));
      }
      this._pending.clear();
    }

    _sendRaw(xml) {
      if (!this.ws || this.ws.readyState !== WebSocket.OPEN) throw new Error('Нет соединения');
      this.ws.send(xml);
    }

    send(xml) {
      try { this._sendRaw(xml); return true; } catch (_) { return false; }
    }

    sendIq(xml, id, timeoutMs = 12000) {
      return new Promise((resolve, reject) => {
        const timeout = setTimeout(() => {
          this._pending.delete(id);
          reject(new Error('Таймаут запроса'));
        }, timeoutMs);
        this._pending.set(id, { resolve, reject, timeout });
        if (!this.send(xml)) {
          clearTimeout(timeout);
          this._pending.delete(id);
          reject(new Error('Нет соединения'));
        }
      });
    }

    _onRaw(data) {
      if (typeof data !== 'string') return;
      // framing использует <open/> и <close/> как отдельные stanza; могут приходить несколько элементов
      // Оборачиваем в корень для парсинга фрагментов.
      const wrapped = parseXml('<r>' + data + '</r>');
      if (isXmlError(wrapped)) {
        // иногда приходит одиночный <open .../> без закрытия в том же виде — попробуем как есть
        const single = parseXml(data);
        if (!isXmlError(single)) { this._handleStanza(single.documentElement); }
        return;
      }
      for (const node of Array.from(wrapped.documentElement.children || [])) {
        this._handleStanza(node);
      }
      // также текстовые/самозакрытые open/close могут быть корнем
      if (!wrapped.documentElement.children.length) {
        const single = parseXml(data);
        if (!isXmlError(single)) this._handleStanza(single.documentElement);
      }
    }

    _handleStanza(el) {
      const name = localName(el);
      const ns = el.namespaceURI || '';

      if (name === 'open' && ns === NS.framing) {
        // после auth-success мы отправили второй open и ждём features -> bind
        return;
      }
      if (name === 'close' && ns === NS.framing) {
        try { this.ws && this.ws.close(); } catch (_) {}
        return;
      }
      if (name === 'features') {
        this._handleFeatures(el);
        return;
      }
      if (name === 'success' && ns === NS.sasl) {
        this._afterAuthOpen = true;
        this._sendRaw(`<open xmlns='${NS.framing}' to='${xmlEscape(XMPP_DOMAIN)}' version='1.0' xml:lang='ru'/>`);
        return;
      }
      if (name === 'failure' && ns === NS.sasl) {
        const notAuth = el.getElementsByTagName('not-authorized').length > 0;
        this._manualClose = true;
        try { this._sendRaw(`<close xmlns='${NS.framing}'/>`); } catch (_) {}
        this._failConnect(notAuth ? 'Неверный логин или пароль' : 'Ошибка авторизации');
        try { this.ws && this.ws.close(); } catch (_) {}
        return;
      }
      if (name === 'challenge' && ns === NS.sasl) {
        // Мы используем только PLAIN; challenge не ожидается.
        this._manualClose = true;
        this._failConnect('Сервер требует неподдерживаемый механизм авторизации');
        try { this.ws && this.ws.close(); } catch (_) {}
        return;
      }
      if (name === 'iq') { this._handleIq(el); return; }
      if (name === 'message') { this._handleMessage(el); return; }
      if (name === 'presence') { this.onPresence(el); return; }
    }

    _handleFeatures(el) {
      const mechs = byNs(el, NS.sasl, 'mechanisms');
      if (mechs && !this._afterAuthOpen) {
        const plain = Array.from(mechs.getElementsByTagNameNS(NS.sasl, 'mechanism')).some((m) => (m.textContent || '').trim() === 'PLAIN');
        if (!plain) {
          this._manualClose = true;
          this._failConnect('Сервер не поддерживает PLAIN-авторизацию');
          try { this.ws && this.ws.close(); } catch (_) {}
          return;
        }
        const token = b64utf8('\0' + local(this.jid) + '\0' + this.pass);
        this._sendRaw(`<auth xmlns='${NS.sasl}' mechanism='PLAIN'>${token}</auth>`);
        return;
      }
      const bind = byNs(el, NS.bind, 'bind');
      if (bind && !this._bound) {
        const id = 'bind1';
        this.sendIq(`<iq type='set' id='${id}'><bind xmlns='${NS.bind}'><resource>${xmlEscape(RESOURCE)}</resource></bind></iq>`, id)
          .then(async (resIq) => {
            const bindEl = byNs(resIq, NS.bind, 'bind');
            const jidEl = bindEl ? directChild(bindEl, 'jid') || bindEl.getElementsByTagNameNS(NS.bind, 'jid')[0] : null;
            if (jidEl && textOf(jidEl)) this.jid = bare(textOf(jidEl));
            await this._e2eReady;
            if (!this.ws) return;
            this._bound = true;
            this._setStatus('online');
            // initial presence + enable carbons (best effort)
            this.send(`<presence/>`);
            this.send(`<iq type='set' id='${uid('carbons')}'><enable xmlns='${NS.carbons}'/></iq>`);
            this._okConnect();
            // initial sync
            this._afterBindSync();
          })
          .catch((e) => {
            this._manualClose = true;
            this._failConnect(e.message || 'Ошибка bind');
            try { this.ws && this.ws.close(); } catch (_) {}
          });
      }
    }

    async _afterBindSync() {
      try { await this.fetchRoster(); } catch (_) {}
      try { await this.fetchBookmarks(); } catch (_) {}
      try { await this.fetchMam(); } catch (_) {}
    }

    _handleIq(el) {
      const id = el.getAttribute('id') || '';
      const type = el.getAttribute('type') || '';
      if (id && this._pending.has(id) && (type === 'result' || type === 'error')) {
        const p = this._pending.get(id);
        this._pending.delete(id);
        clearTimeout(p.timeout);
        if (type === 'error') p.reject(new Error(this._iqErrorText(el)));
        else p.resolve(el);
      }
      // push roster
      if (type === 'set') {
        const q = byNs(el, NS.roster, 'query');
        if (q) this._emitRosterFromQuery(q);
      }
    }

    _iqErrorText(el) {
      const err = directChild(el, 'error') || el.getElementsByTagName('error')[0];
      if (!err) return 'Ошибка сервера';
      for (const child of Array.from(err.children || [])) {
        const n = localName(child);
        if (n && n !== 'text') return n;
      }
      return 'Ошибка сервера';
    }

    _handleMessage(el) {
      const type = el.getAttribute('type') || 'normal';
      const from = el.getAttribute('from') || '';
      const to = el.getAttribute('to') || '';
      // MAM result
      const result = byNs(el, NS.mam, 'result');
      if (result) {
        const forwarded = byNs(result, NS.forward, 'forwarded');
        if (forwarded) {
          const msg = byNs(forwarded, NS.client, 'message') || directChild(forwarded, 'message');
          const delay = byNs(forwarded, NS.delay, 'delay') || directChild(forwarded, 'delay');
          if (msg) {
            this._emitChatMessage(msg, delay ? delay.getAttribute('stamp') : null, true);
          }
        }
        return;
      }
      // carbon
      const carbonsNs = [NS.carbons, 'urn:xmpp:carbons:1'];
      for (const cns of carbonsNs) {
        const received = byNs(el, cns, 'received');
        const sent = byNs(el, cns, 'sent');
        const node = received || sent;
        if (node) {
          const forwarded = byNs(node, NS.forward, 'forwarded');
          if (forwarded) {
            const msg = byNs(forwarded, NS.client, 'message') || directChild(forwarded, 'message');
            const delay = byNs(forwarded, NS.delay, 'delay');
            if (msg) this._emitChatMessage(msg, delay ? delay.getAttribute('stamp') : null, false);
          }
          return;
        }
      }
      // обычное сообщение
      if (type === 'chat' || type === 'groupchat' || type === 'normal') {
        // XEP-0184 delivery receipts / XEP-0333 displayed markers have no body:
        // apply them to our outgoing bubbles before the empty-body guard below.
        if (type === 'chat' || type === 'normal') {
          const fromBare = bare(from);
          const selfBare = bare(this.jid);
          if (fromBare && fromBare !== selfBare) {
            const receivedEl = byNs(el, NS.receipts, 'received');
            if (receivedEl) {
              const rid = receivedEl.getAttribute('id') || '';
              if (rid) applyReceiptStatus(fromBare, rid, 1);
              return;
            }
            const displayedEl = byNs(el, NS.chatMarkers, 'displayed');
            if (displayedEl) {
              const rid = displayedEl.getAttribute('id') || '';
              if (rid) applyReceiptStatus(fromBare, rid, 2);
              return;
            }
          }
        }
        // сообщения без body обычно служебные (typing, receipts), но retract
        // приходит именно пустым body — его обязательно пропускаем
        const hasRetract = !!byNs(el, NS.retract, 'retract');
        if (!this._extractBody(el) && !hasRetract) return;
        this._emitChatMessage(el, null, false);
      }
    }

    _extractBody(msgEl) {
      // prefer plain body
      const bodies = Array.from(msgEl.getElementsByTagName('body'));
      for (const b of bodies) {
        if (!b.namespaceURI || b.namespaceURI === NS.client || b.namespaceURI === 'jabber:client') return b.textContent || '';
      }
      if (bodies.length) return bodies[0].textContent || '';
      return '';
    }

    _emitChatMessage(msgEl, stamp, archived) {
      const type = msgEl.getAttribute('type') || 'chat';
      const from = msgEl.getAttribute('from') || '';
      const to = msgEl.getAttribute('to') || '';
      const bodyRaw = this._extractBody(msgEl) || '';
      const retractEl = byNs(msgEl, NS.retract, 'retract');
      const retractedId = retractEl ? (retractEl.getAttribute('id') || '') : '';
      if (!bodyRaw && !retractedId) return;
      const id = msgEl.getAttribute('id') || uid('m');
      let ts = stamp ? Date.parse(stamp) : NaN;
      if (Number.isNaN(ts)) {
        // try delay inside message
        const delay = byNs(msgEl, NS.delay, 'delay') || msgEl.getElementsByTagName('delay')[0];
        if (delay && delay.getAttribute('stamp')) ts = Date.parse(delay.getAttribute('stamp'));
      }
      if (Number.isNaN(ts)) ts = Date.now();

      const my = bare(this.jid);
      let peer = '';
      let fromSelf = false;
      let nick = '';

      if (type === 'groupchat') {
        peer = bare(from); // room jid
        nick = resource(from);
        fromSelf = nick && nick.toLowerCase() === local(my).toLowerCase();
      } else {
        const fromBare = bare(from);
        const toBare = bare(to);
        fromSelf = fromBare === my;
        peer = fromSelf ? toBare : fromBare;
      }
      if (!peer || peer === my) return;

      // XEP-0184: acknowledge delivery of a direct incoming message that asked for a receipt.
      const reqEl = byNs(msgEl, NS.receipts, 'request');
      if (type === 'chat' && !fromSelf && !archived && reqEl && id) {
        this.sendDeliveryReceipt(peer, id);
      }
      const markable = !!byNs(msgEl, NS.chatMarkers, 'markable');

      // XEP-0461 reply + hg-reply preview
      const replyEl = byNs(msgEl, NS.reply, 'reply');
      const hgReplyEl = byNs(msgEl, NS.hgReply, 'hg-reply');
      let replyToId = (replyEl && replyEl.getAttribute('id')) || '';
      if (!replyToId && hgReplyEl) replyToId = hgReplyEl.getAttribute('id') || '';
      const replyPreview = hgReplyEl ? (hgReplyEl.getAttribute('preview') || '') : '';

      const fields = {
        peer, from, to, ts, id, type, fromSelf, nick,
        archived: !!archived, replyToId, replyPreview, retractedId, markable
      };
      const trimmed = bodyRaw.trim();
      if (!isMucJid(peer)) {
        if (!fromSelf && /^HGKEY1:/i.test(trimmed)) {
          const keyPub = trimmed.slice('HGKEY1:'.length).trim();
          this._enqueueE2E(() => this._handleIncomingKey(peer, keyPub, ts, !!archived));
          return;
        }
        if (/^HGENC1:/i.test(trimmed) && !/^HGENC1:(ON|OFF)$/i.test(trimmed)) {
          const item = Object.assign({}, fields, {
            rawBody: bodyRaw, placeholderEmitted: false, ownCopy: !!fromSelf
          });
          this._enqueueE2E(() => this._handleIncomingEncrypted(item));
          return;
        }
      }
      this._deliverMessage(fields, bodyRaw, false);
    }

    /** Отдаёт приложению расшифрованное/обычное сообщение (общие проверки скрытых тел). */
    _deliverMessage(fields, rawBody, replaceExisting = false) {
      const trimmed = String(rawBody || '').trim();
      const actionableControl = /^(HGEDIT1:|HGDEL1:|HGREACT1:)/i.test(trimmed);
      if (isHiddenBody(rawBody) && !actionableControl && !fields.retractedId) return false;
      const body = actionableControl ? '' : displayBody(rawBody);
      if (!body && !actionableControl && !fields.retractedId) return false;
      this.onMessage(Object.assign({}, fields, {
        body, rawBody, replaceExisting: !!replaceExisting
      }));
      // The chat is open and focused: tell the sender the message was displayed.
      if (!fields.fromSelf && fields.markable && fields.id && !fields.archived
          && !isMucJid(fields.peer) && state.chatId === fields.peer) {
        this.sendDisplayedMarker(fields.peer, fields.id);
      }
      return true;
    }

    _enqueueE2E(task) {
      this._e2eChain = (this._e2eChain || Promise.resolve())
        .then(task)
        .catch((e) => { console.warn('Hydra E2E: ошибка обработки', e); });
      return this._e2eChain;
    }

    _canExchangeKey(peerJid) {
      const peer = bare(peerJid);
      if (!peer || !peer.includes('@') || isMucJid(peer)) return false;
      if (peer === bare(this.jid)) return false;
      const lp = local(peer);
      if (lp === 'events' || lp.endsWith('_bot')) return false;
      return true;
    }

    async _handleIncomingKey(peer, pubB64, ts, archived) {
      const e2e = await this._e2eReady;
      if (!e2e) return;
      let clean;
      try {
        clean = parseP256Spki(pubB64).clean;
        await importP256Public(clean);
      } catch (_) {
        return;
      }
      if (!clean || clean === e2e.pubB64) return;
      const result = e2e.storePeerKey(peer, clean, ts, archived);
      const hasPending = (this._pendingEncrypted.get(peer) || []).length > 0;
      if (result.changed || hasPending) await this._retryPendingForPeer(peer);
      if (archived) return; // на архивные анонсы не отвечаем
      if (result.changed) {
        // Живой новый/изменившийся ключ — подтверждаем свой ключ принудительно.
        this.announceKey(peer, true, false).catch(() => {});
      } else if (this._lastWasReply.get(peer) !== true) {
        // На неизменённый ключ отвечаем один раз, иначе будет пинг-понг.
        this.announceKey(peer, false, true).catch(() => {});
      }
    }

    async _handleIncomingEncrypted(item) {
      const e2e = await this._e2eReady;
      if (!e2e) {
        this._emitEncryptedPlaceholder(item);
        this._addPendingEncrypted(item);
        return;
      }
      const hadKey = e2e.hasKey(item.peer);
      try {
        const plain = await e2e.decrypt(item.peer, item.rawBody);
        const replaced = !!item.placeholderEmitted || !!item.ownCopy;
        const delivered = this._deliverMessage(item, plain, replaced);
        if (!delivered && replaced) {
          // Расшифровали служебное скрытое сообщение — убираем placeholder.
          this.onMessage(Object.assign({}, item, {
            removeOnly: true, replaceExisting: true, rawBody: item.rawBody, body: ''
          }));
        }
        return;
      } catch (e) {
        const missing = /^no_key$/.test(String((e && e.message) || ''));
        console.warn('Hydra E2E: расшифровка не удалась', item && item.id, item && item.peer, e && e.message);
        if (item.ownCopy) {
          // Своя копия из MAM/карбона: живой карбон не должен затирать
          // оптимистично показанное сообщение; архивную копию показываем
          // placeholder'ом и пробуем расшифровать после обновления ключа.
          if (!item.archived) return;
          if (!item.placeholderEmitted) {
            this._emitEncryptedPlaceholder(item);
            item.placeholderEmitted = true;
          }
          this._addPendingEncrypted(item);
          if (missing) this.announceKey(item.peer, true, false).catch(() => {});
          return;
        }
        if (!item.archived && hadKey && !missing) {
          e2e.removeCurrentKey(item.peer);
        }
        if (!item.placeholderEmitted) {
          this._emitEncryptedPlaceholder(item);
          item.placeholderEmitted = true;
        }
        this._addPendingEncrypted(item);
        if (!item.archived) {
          this.announceKey(item.peer, true, false).catch(() => {});
        }
      }
    }

    _emitEncryptedPlaceholder(item) {
      this.onMessage(Object.assign({}, item, {
        body: '[Зашифрованное сообщение] Ожидаем ключ шифрования…',
        rawBody: item.rawBody,
        placeholder: true,
        replaceExisting: false
      }));
    }

    _addPendingEncrypted(item) {
      let list = this._pendingEncrypted.get(item.peer);
      if (!list) { list = []; this._pendingEncrypted.set(item.peer, list); }
      if (!list.some((x) => x.id === item.id)) list.push(item);
    }

    async _retryPendingForPeer(peer) {
      const list = this._pendingEncrypted.get(peer);
      if (!list || !list.length) return;
      this._pendingEncrypted.set(peer, []);
      for (const item of list) await this._handleIncomingEncrypted(item);
    }

    /**
     * Отправляет свой HGKEY1. force=true — принудительно (смена/ошибка ключа),
     * isReply=true — ответ на неизменённый ключ. Лимиты как в Android:
     * forced/reply 10 сек, proactive 10 мин.
     */
    async announceKey(peerJid, force = false, isReply = false) {
      const peer = bare(peerJid);
      if (!this._canExchangeKey(peer)) return false;
      const e2e = await this._e2eReady;
      if (!e2e || !e2e.pubB64) return false;
      const now = Date.now();
      if (isReply) {
        if (now - (this._lastReplyAt.get(peer) || 0) < 10000) return false;
        this._lastReplyAt.set(peer, now);
      } else if (force) {
        if (now - (this._lastForceAt.get(peer) || 0) < 10000) return false;
        this._lastForceAt.set(peer, now);
      } else {
        if (now - (this._lastProactiveAt.get(peer) || 0) < 600000) return false;
        this._lastProactiveAt.set(peer, now);
      }
      this._lastWasReply.set(peer, !!isReply);
      const id = uid('key');
      const xml = `<message to='${xmlEscape(peer)}' type='chat' id='${xmlEscape(id)}'><body>HGKEY1:${e2e.pubB64}</body></message>`;
      if (!this.send(xml)) {
        if (isReply) this._lastReplyAt.delete(peer);
        else if (force) this._lastForceAt.delete(peer);
        else this._lastProactiveAt.delete(peer);
        return false;
      }
      return true;
    }

    async fetchRoster() {
      const id = uid('roster');
      const iq = await this.sendIq(`<iq type='get' id='${id}'><query xmlns='${NS.roster}'/></iq>`, id);
      const q = byNs(iq, NS.roster, 'query');
      if (q) this._emitRosterFromQuery(q);
    }

    _emitRosterFromQuery(q) {
      const items = Array.from(q.getElementsByTagNameNS(NS.roster, 'item'));
      const roster = items.map((it) => ({
        jid: bare(it.getAttribute('jid') || ''),
        name: it.getAttribute('name') || '',
        subscription: it.getAttribute('subscription') || '',
      })).filter((x) => x.jid);
      this.onRoster(roster);
      // Друзьям сразу сообщаем свой ключ, чтобы они могли шифровать без ручного обмена.
      for (const it of roster) {
        if (it.subscription === 'both' && this._canExchangeKey(it.jid)) {
          this.announceKey(it.jid, false, false).catch(() => {});
        }
      }
    }

    async fetchBookmarks() {
      const id = uid('bm');
      try {
        const iq = await this.sendIq(`<iq type='get' id='${id}'><query xmlns='${NS.private}'><storage xmlns='${NS.bookmarks}'/></query></iq>`, id);
        const storage = byNs(iq, NS.bookmarks, 'storage');
        if (!storage) return;
        const confs = Array.from(storage.getElementsByTagName('conference'));
        for (const c of confs) {
          const jid = bare(c.getAttribute('jid') || '');
          if (!jid) continue;
          const name = c.getAttribute('name') || local(jid);
          const nickNode = c.getElementsByTagName('nick')[0];
          const nick = nickNode ? textOf(nickNode) : local(this.jid);
          this.onRoster([{ jid, name, subscription: 'groupchat', isRoom: true, nick }]);
        }
      } catch (_) { /* bookmarks may be unsupported */ }
    }

    async fetchMam(withJid = null) {
      const id = uid('mam');
      // В архиве комнаты сообщения принадлежат участникам (from=room/nick), а не самой комнате:
      // фильтр `with=roomJid` там даёт 0 результатов, поэтому для MUC запрашиваем без него.
      const isRoom = !!withJid && isMucJid(withJid);
      const withFilter = withJid && !isRoom ? `<x xmlns='jabber:x:data' type='submit'><field var='FORM_TYPE' type='hidden'><value>${NS.mam}</value></field><field var='with'><value>${xmlEscape(bare(withJid))}</value></field></x>` : '';
      // query last page
      // История комнаты (MUC) хранится в архиве самой комнаты, а не в личном архиве пользователя.
      const target = isRoom ? ` to='${xmlEscape(bare(withJid))}'` : '';
      const iq = `<iq type='set' id='${id}'${target}><query xmlns='${NS.mam}' queryid='${id}'>${withFilter}<set xmlns='${NS.rsm}'><max>100</max><before/></set></query></iq>`;
      try {
        await this.sendIq(iq, id, 20000);
      } catch (_) { /* MAM can be unavailable */ }
    }

    async sendChatMessage(to, body, opts = {}) {
      const id = (opts && opts.id) || uid('msg');
      const peer = bare(to);
      const type = isMucJid(peer) ? 'groupchat' : 'chat';
      const ts = Date.now();
      let wireBody = String(body == null ? '' : body);
      const alreadyService = /^HG(ENC1|KEY\d*):/i.test(wireBody.trim());
      if (type === 'chat' && !alreadyService && this._canExchangeKey(peer)) {
        const e2e = await this._e2eReady;
        if (e2e && e2e.hasKey(peer)) {
          // Ключ есть — шифруем. При ошибке fail-closed: открытый текст не отправляем.
          try {
            wireBody = await e2e.encrypt(peer, wireBody);
          } catch (e) {
            throw new Error('Не удалось зашифровать сообщение');
          }
        } else {
          // Ключа ещё нет: fail-closed — не отправляем открытый текст,
          // запрашиваем ключ и просим повторить отправку.
          this.announceKey(peer, true, false).catch(() => {});
          throw new Error('Ключ собеседника ещё не получен — ключ запрошен, повторите отправку');
        }
      }
      let extras = '';
      if (opts && opts.replyToId) {
        const rid = xmlEscape(opts.replyToId);
        extras += `<reply xmlns='${NS.reply}' id='${rid}'/>`;
        const preview = opts.replyPreview ? String(opts.replyPreview) : '';
        extras += `<hg-reply xmlns='${NS.hgReply}' id='${rid}'${preview ? ` preview='${xmlEscape(preview)}'` : ''}/>`;
      }
      // Direct user messages request a delivery receipt and allow a displayed marker.
      // Control/service bodies must not trigger receipts/checkmarks.
      const isUserMessage = type === 'chat' && !alreadyService && !isHiddenBody(wireBody);
      if (isUserMessage) {
        extras += `<request xmlns='${NS.receipts}'/>`;
        extras += `<markable xmlns='${NS.chatMarkers}'/>`;
      }
      const xml = `<message to='${xmlEscape(peer)}' type='${type}' id='${xmlEscape(id)}'><body>${xmlEscape(wireBody)}</body>${extras}</message>`;
      this._sendRaw(xml);
      return { id, ts, encrypted: wireBody.startsWith('HGENC1:') };
    }

    sendDeliveryReceipt(to, msgId) {
      const peer = bare(to);
      if (!peer || !msgId || this.status !== 'online') return;
      try {
        this._sendRaw(`<message to='${xmlEscape(peer)}' type='chat' id='${xmlEscape(uid('rcpt'))}'><received xmlns='${NS.receipts}' id='${xmlEscape(msgId)}'/></message>`);
      } catch (_) {}
    }

    sendDisplayedMarker(to, msgId) {
      const peer = bare(to);
      if (!peer || !msgId || this.status !== 'online') return;
      try {
        this._sendRaw(`<message to='${xmlEscape(peer)}' type='chat' id='${xmlEscape(uid('disp'))}'><displayed xmlns='${NS.chatMarkers}' id='${xmlEscape(msgId)}'/></message>`);
      } catch (_) {}
    }

    sendControl(to, body) {
      return this.sendChatMessage(to, body);
    }

    // ---------- vCard / приватность сообщений / заявки в друзья ----------
    async fetchVCard(jid = null, timeoutMs = 12000) {
      const id = uid('vc');
      const to = jid ? ` to='${xmlEscape(bare(jid))}'` : '';
      const iq = await this.sendIq(`<iq type='get' id='${id}'${to}><vCard xmlns='${NS.vcard}'/></iq>`, id, timeoutMs);
      return byNs(iq, NS.vcard, 'vCard') || directChild(iq, 'vCard');
    }

    vcardField(vcardEl, name) {
      if (!vcardEl) return '';
      const want = String(name || '').toUpperCase();
      for (const child of Array.from(vcardEl.children || [])) {
        if (localName(child).toUpperCase() === want) return textOf(child);
      }
      return '';
    }

    /** PHOTO из vCard-temp: {bytes, mime} или null (GIF сохраняет анимацию). */
    vcardPhoto(vcardEl) {
      if (!vcardEl) return null;
      const photo = Array.from(vcardEl.children || []).find((c) => localName(c).toUpperCase() === 'PHOTO');
      if (!photo) return null;
      let bin = null, type = '';
      for (const child of Array.from(photo.children || [])) {
        const n = localName(child).toUpperCase();
        if (n === 'BINVAL') bin = textOf(child);
        else if (n === 'TYPE') type = textOf(child).toLowerCase();
      }
      if (!bin) return null;
      try {
        const clean = String(bin).replace(/\s+/g, '');
        const bytes = b64ToBytes(clean);
        if (!bytes || !bytes.length) return null;
        let mime = /^image\/(gif|png|jpeg|jpg|webp)$/.test(type) ? type : 'image/jpeg';
        if (mime === 'image/jpg') mime = 'image/jpeg';
        if (isGifBytes(bytes)) mime = 'image/gif';
        else if (bytes[0] === 0x89 && bytes[1] === 0x50 && bytes[2] === 0x4E && bytes[3] === 0x47) mime = 'image/png';
        return { bytes, mime };
      } catch (_) { return null; }
    }

    async fetchAvatarPhoto(jid = null, timeoutMs = 8000) {
      const vc = await this.fetchVCard(jid ? bare(jid) : null, timeoutMs);
      return this.vcardPhoto(vc);
    }

    /** Обновить собственную vCard, сохранив все остальные поля. */
    async _saveOwnVCard(mutator) {
      const vc = await this.fetchVCard(null);
      const doc = parseXml(`<vCard xmlns='${NS.vcard}'></vCard>`);
      const root = doc.documentElement;
      if (vc) {
        for (const child of Array.from(vc.childNodes)) root.appendChild(doc.importNode(child, true));
      }
      mutator(root, doc);
      const xml = new XMLSerializer().serializeToString(root);
      const id = uid('vcset');
      await this.sendIq(`<iq type='set' id='${id}'>${xml}</iq>`, id);
    }

    async publishAvatarPhoto(bytes, mime = 'image/jpeg') {
      if (!bytes || !bytes.length) throw new Error('Пустое изображение');
      const type = isGifBytes(bytes) ? 'image/gif' : (mime || 'image/jpeg');
      const b64 = bytesToB64(bytes);
      await this._saveOwnVCard((root, doc) => {
        for (const child of Array.from(root.children || [])) {
          if (localName(child).toUpperCase() === 'PHOTO') root.removeChild(child);
        }
        const photo = doc.createElementNS(NS.vcard, 'PHOTO');
        const t = doc.createElementNS(NS.vcard, 'TYPE');
        t.textContent = type;
        const b = doc.createElementNS(NS.vcard, 'BINVAL');
        b.textContent = b64;
        photo.appendChild(t); photo.appendChild(b);
        root.appendChild(photo);
      });
    }

    async removeAvatarPhoto() {
      await this._saveOwnVCard((root) => {
        for (const child of Array.from(root.children || [])) {
          if (localName(child).toUpperCase() === 'PHOTO') root.removeChild(child);
        }
      });
    }

    async setOwnMessagePrivacy(value) {
      const v = value === 'friends' ? 'friends' : 'all';
      const vc = await this.fetchVCard(null);
      const doc = parseXml(`<vCard xmlns='${NS.vcard}'></vCard>`);
      const root = doc.documentElement;
      if (vc) {
        for (const child of Array.from(vc.childNodes)) root.appendChild(doc.importNode(child, true));
      }
      let field = Array.from(root.children || []).find((c) => localName(c).toUpperCase() === MSG_PRIVACY_FIELD);
      if (!field) {
        field = doc.createElementNS(NS.vcard, MSG_PRIVACY_FIELD);
        root.appendChild(field);
      }
      field.textContent = v;
      const xml = new XMLSerializer().serializeToString(root);
      const id = uid('vcset');
      await this.sendIq(`<iq type='set' id='${id}'>${xml}</iq>`, id);
      return v;
    }

    async getPeerMessagePrivacy(jid) {
      const peer = bare(jid);
      if (!peer || isMucJid(peer) || peer === bare(this.jid)) return 'all';
      const cached = peerPrivacyCache.get(peer);
      if (cached && Date.now() - cached.at < PRIVACY_CACHE_MS) return cached.value;
      let value = 'all';
      try {
        // A missing/offline peer must not block sending for the 12s IQ timeout.
        const vc = await this.fetchVCard(peer, 3000);
        const f = this.vcardField(vc, MSG_PRIVACY_FIELD);
        if (f && f.toLowerCase() === 'friends') value = 'friends';
      } catch (_) {
        // Профиль недоступен — не блокируем переписку по умолчанию.
      }
      peerPrivacyCache.set(peer, { value, at: Date.now() });
      return value;
    }

    sendPresenceSubscribe(jid) {
      const peer = bare(jid);
      if (peer) this.send(`<presence to='${xmlEscape(peer)}' type='subscribe'/>`);
    }
    sendPresenceSubscribed(jid) {
      const peer = bare(jid);
      if (peer) this.send(`<presence to='${xmlEscape(peer)}' type='subscribed'/>`);
    }
    sendPresenceUnsubscribed(jid) {
      const peer = bare(jid);
      if (peer) this.send(`<presence to='${xmlEscape(peer)}' type='unsubscribed'/>`);
    }

    sendBotCallback(to, msgId, data) {
      return this.sendControl(to, 'HGCB1:' + msgId + ':' + String(data == null ? '' : data));
    }

    retractMessage(to, msgId, moderated) {
      const id = uid('msg');
      const peer = bare(to);
      const type = isMucJid(peer) ? 'groupchat' : 'chat';
      const mod = moderated ? " moderated='true'" : '';
      const xml = `<message to='${xmlEscape(peer)}' type='${type}' id='${id}'><retract xmlns='${NS.retract}' id='${xmlEscape(msgId)}'${mod}/></message>`;
      this._sendRaw(xml);
      return id;
    }

    async createRoom(name, isGroup, username) {
      const cleanName = String(name || '').trim();
      if (!cleanName) throw new Error('Введите название');
      const explicit = String(username || '').trim();
      const slug = roomHandle(explicit || cleanName, !!isGroup);
      if (explicit && !transliterateRu(explicit).toLowerCase().replace(/[^a-z0-9_]/g, '')) {
        throw new Error('Некорректный адрес комнаты');
      }
      const roomJid = slug + '@' + CONF_DOMAIN;
      const nick = local(this.jid) || 'user';
      this.joinRoom(roomJid, nick);
      await new Promise((r) => setTimeout(r, 300));
      const formId = uid('mucform');
      const res = await this.sendIq(`<iq type='get' id='${formId}' to='${xmlEscape(roomJid)}'><query xmlns='${NS.mucOwner}'/></iq>`, formId);
      const query = byNs(res, NS.mucOwner, 'query') || res;
      const x = byNs(query, NS.data, 'x');
      if (!x) throw new Error('Сервер не вернул форму настроек комнаты');
      const overrides = {
        'muc#roomconfig_moderatedroom': isGroup ? '0' : '1',
        'muc#roomconfig_publicroom': '1',
        'muc#roomconfig_membersonly': '0',
        'muc#roomconfig_roomname': cleanName,
        'muc#roomconfig_persistentroom': '1',
        'muc#roomconfig_mam': '1',
      };
      if (isGroup) overrides['muc#roomconfig_whois'] = 'anyone';
      const fields = [];
      const seen = new Set();
      for (const f of Array.from(x.children || [])) {
        if (localName(f) !== 'field') continue;
        const varName = f.getAttribute('var') || '';
        if (!varName) continue;
        seen.add(varName);
        const type = f.getAttribute('type') || '';
        let values;
        if (Object.prototype.hasOwnProperty.call(overrides, varName)) {
          values = [overrides[varName]];
        } else {
          values = Array.from(f.children || []).filter((v) => localName(v) === 'value').map((v) => v.textContent || '');
        }
        if (varName === 'FORM_TYPE') values = ['http://jabber.org/protocol/muc#roomconfig'];
        fields.push(`<field var='${xmlEscape(varName)}'${type ? ` type='${xmlEscape(type)}'` : ''}>${values.map((v) => `<value>${xmlEscape(v)}</value>`).join('')}</field>`);
      }
      if (!seen.has('FORM_TYPE')) {
        fields.unshift(`<field var='FORM_TYPE' type='hidden'><value>http://jabber.org/protocol/muc#roomconfig</value></field>`);
      }
      for (const [k, v] of Object.entries(overrides)) {
        if (seen.has(k)) continue;
        fields.push(`<field var='${xmlEscape(k)}' type='boolean'><value>${xmlEscape(v)}</value></field>`);
      }
      const setId = uid('mucset');
      const submit = `<iq type='set' id='${setId}' to='${xmlEscape(roomJid)}'><query xmlns='${NS.mucOwner}'><x xmlns='${NS.data}' type='submit'>${fields.join('')}</x></query></iq>`;
      await this.sendIq(submit, setId);
      return roomJid;
    }

    joinRoom(roomJid, nick) {
      const full = bare(roomJid) + '/' + (nick || local(this.jid));
      this.send(`<presence to='${xmlEscape(full)}'><x xmlns='${NS.muc}'/></presence>`);
    }
  }

  // ---------- Состояние приложения ----------
  const xmpp = new XmppClient();
  const chats = new Map(); // jid -> {jid,title,name,type,avatar,color,preview,time,ts,unread}
  const messagesByPeer = new Map(); // jid -> [{id,fromSelf,body,ts,nick}]
  const mamRoomsRequested = new Set(); // комнаты, для которых уже запрошена MAM-история
  const seenMsgIds = new Set();
  const rosterNames = new Map();
  const deletedIds = new Set();
  const pendingEdits = new Map();
  const pendingReactions = new Map();
  const mediaBlobCache = new Map();
  const friends = new Set();
  const outgoingRequests = new Set();
  const incomingRequests = new Set();
  let friendRequestsExpanded = false;
  const peerPrivacyCache = new Map();

  const state = {
    tab: 'chats',
    filter: 'all',
    catalogFilter: 'all',
    search: '',
    catalogSearch: '',
    chatId: null,
    theme: localStorage.getItem(THEME_KEY) || 'system',
    authMode: 'login',
    captchaId: null,
    busy: false,
    replyTo: null,
    editing: null,
    actionMsgId: null,
    newChatMode: 'direct',
    msgPrivacy: 'all',
  };

  let catalog = [];
  let catalogLoaded = false;
  let miniAppCtx = null;
  const initDataCache = new Map();

  function currentSession() { return loadSession(); }
  function myJid() { const s = currentSession(); return s ? userJid(s.user) : ''; }
  function myNick() { const s = currentSession(); return s ? s.user : ''; }

  function ensureChat(jid, opts = {}) {
    const j = bare(jid);
    if (!j) return null;
    let c = chats.get(j);
    const type = opts.type || (isMucJid(j) ? 'group' : 'direct');
    if (!c) {
      const name = opts.name || rosterNames.get(j) || local(j);
      c = { jid: j, title: name.startsWith('@') ? name : (type === 'group' ? name : '@' + local(j)), name, type, avatar: initials(name), color: avatarColor(j), preview: '', time: '', ts: 0, unread: 0 };
      chats.set(j, c);
    }
    if (opts.name) { c.name = opts.name; c.title = c.type === 'group' ? opts.name : '@' + local(j); c.avatar = initials(opts.name); }
    if (opts.type) c.type = opts.type;
    return c;
  }

  function findMessage(peer, id) {
    const arr = messagesByPeer.get(bare(peer));
    return arr ? arr.find((m) => m.id === id) : null;
  }
  function messagePreviewText(m) {
    if (!m) return 'Сообщение';
    if (m.deleted) return 'Сообщение удалено';
    if (m.media) {
      return String(m.media.caption || mediaLabel(m.media) || m.body || 'Вложение').replace(/\s+/g, ' ').slice(0, 120);
    }
    return String(m.body || '').replace(/\s+/g, ' ').slice(0, 140) || 'Сообщение';
  }
  function senderLabel(m, c) {
    if (!m) return '';
    if (m.fromSelf) return 'Вы';
    if (m.nick) return m.nick;
    if (m.from) return local(m.from) || m.from;
    return c && c.type === 'group' ? 'Участник' : 'Собеседник';
  }
  function reactionKeyFor(peer, msg) {
    if (isMucJid(peer)) {
      const nick = msg.fromSelf ? myNick() : (msg.nick || resource(msg.from || '') || local(msg.from || ''));
      return peer + '/' + nick;
    }
    return msg.fromSelf ? myJid() : (bare(msg.from || peer) || peer);
  }
  function myReactionKey(peer) {
    return isMucJid(peer) ? peer + '/' + myNick() : myJid();
  }

  function processDeleteControl(peer, id) {
    const targetId = String(id || '').trim();
    if (!peer || !targetId) return;
    deletedIds.add(peer + '|' + targetId);
    const target = findMessage(peer, targetId);
    if (target) {
      target.deleted = true;
      target.media = null;
      target.botButtons = null;
      target.reactions = {};
    }
    const c = chats.get(peer);
    if (c && target) c.preview = (target.fromSelf ? 'Вы: ' : '') + 'Сообщение удалено';
    renderChats();
    if (state.chatId === peer) renderMessages();
  }

  function processEditControl(peer, msg, raw) {
    let payload;
    try { payload = JSON.parse(raw.slice('HGEDIT1:'.length).trim()); } catch (_) { return; }
    const id = String(payload.id || '').trim();
    const text = String(payload.text || '').trim();
    if (!id || !text) return;
    const target = findMessage(peer, id);
    const sameAuthor = (t) => {
      if (!t || t.fromSelf !== !!msg.fromSelf) return false;
      if (isMucJid(peer) && !msg.fromSelf) return String(t.nick || '').toLowerCase() === String(msg.nick || '').toLowerCase();
      return true;
    };
    if (target) {
      if (sameAuthor(target) && !target.deleted) {
        target.body = text;
        target.edited = true;
        if (target.media) target.media.caption = text;
      }
    } else {
      pendingEdits.set(peer + '|' + id, { text, fromSelf: !!msg.fromSelf, nick: msg.nick || '' });
    }
    const c = chats.get(peer);
    const arr = messagesByPeer.get(peer) || [];
    const last = arr.length ? arr.reduce((a, b) => (b.ts >= a.ts ? b : a)) : null;
    if (c && last) c.preview = (last.fromSelf ? 'Вы: ' : '') + messagePreviewText(last).slice(0, 120);
    renderChats();
    if (state.chatId === peer) renderMessages();
  }

  function processReactionControl(peer, msg, raw) {
    const rest = raw.slice('HGREACT1:'.length);
    const sep = rest.indexOf(':');
    if (sep <= 0) return;
    const id = rest.slice(0, sep).trim();
    const emoji = rest.slice(sep + 1).trim();
    if (!id) return;
    const key = reactionKeyFor(peer, msg);
    const target = findMessage(peer, id);
    if (target) {
      if (emoji) target.reactions[key] = emoji;
      else delete target.reactions[key];
    } else {
      const pk = peer + '|' + id;
      let map = pendingReactions.get(pk);
      if (!map) { map = new Map(); pendingReactions.set(pk, map); }
      if (emoji) map.set(key, emoji);
      else map.delete(key);
    }
    if (state.chatId === peer) renderMessages();
  }

  /** Update a local message status: 0 sent, 1 delivered, 2 read, -1 failed. */
  function setMessageStatus(peerJid, msgId, status, maxOnly = false) {
    const peer = bare(peerJid);
    if (!peer || !msgId) return false;
    const arr = messagesByPeer.get(peer);
    if (!arr) return false;
    let changed = false;
    for (const m of arr) {
      if (!m || m.id !== msgId || !m.fromSelf) continue;
      if (maxOnly) {
        if (m.status == null || m.status < status) { m.status = status; changed = true; }
      } else if (m.status !== status) {
        m.status = status;
        changed = true;
      }
      break;
    }
    if (changed) {
      const c = chats.get(peer);
      if (c && c.preview) { /* preview text does not show ticks */ }
      if (state.chatId === peer) renderMessages();
    }
    return changed;
  }

  /** Apply an XEP-0184 receipt or XEP-0333 displayed marker from a peer. */
  function applyReceiptStatus(peerJid, msgId, status) {
    const peer = bare(peerJid);
    if (!peer || !msgId) return;
    const arr = messagesByPeer.get(peer);
    if (!arr) return;
    const target = arr.find((m) => m && m.id === msgId && m.fromSelf);
    if (!target) return;
    let changed = false;
    if (status >= 2) {
      // A displayed marker covers this message and every earlier outgoing one.
      for (const m of arr) {
        if (m && m.fromSelf && m.ts <= target.ts && (m.status == null || m.status < 2)) {
          m.status = 2;
          changed = true;
        }
      }
    } else if (status === 1) {
      if (target.status == null || target.status < 1) {
        target.status = 1;
        changed = true;
      }
    }
    if (changed && state.chatId === peer) renderMessages();
  }

  function removeMessage(peerJid, msgId) {
    const peer = bare(peerJid);
    if (!peer || !msgId) return;
    const arr = messagesByPeer.get(peer);
    if (!arr) return;
    const idx = arr.findIndex((m) => m && m.id === msgId);
    if (idx < 0) return;
    arr.splice(idx, 1);
    renderChats();
    if (state.chatId === peer) renderMessages();
  }

  /** Mark a chat as displayed: send XEP-0333 marker for its latest incoming markable message. */
  function sendDisplayedForChat(peerJid) {
    const peer = bare(peerJid);
    if (!peer || isMucJid(peer) || xmpp.status !== 'online') return;
    const arr = messagesByPeer.get(peer) || [];
    for (let i = arr.length - 1; i >= 0; i--) {
      const m = arr[i];
      if (m && !m.fromSelf && m.markable && m.id) {
        xmpp.sendDisplayedMarker(peer, m.id);
        break;
      }
    }
  }

  function tickHtml(status) {
    if (status === -1) {
      return `<span class="msg-ticks failed" aria-label="Не отправлено">!</span>`;
    }
    if (status != null && status >= 2) {
      return `<span class="msg-ticks read" aria-label="Прочитано"><svg viewBox="0 0 26 24" aria-hidden="true"><path d="M2 13l4 4 8-9"/><path d="M9 15l3 2 10-11"/></svg></span>`;
    }
    if (status === 1) {
      return `<span class="msg-ticks" aria-label="Доставлено"><svg viewBox="0 0 26 24" aria-hidden="true"><path d="M2 13l4 4 8-9"/><path d="M9 15l3 2 10-11"/></svg></span>`;
    }
    return `<span class="msg-ticks" aria-label="Отправлено"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M5 13l4 4L19 7"/></svg></span>`;
  }

  function addMessage(peerJid, msg) {
    const peer = bare(peerJid);
    if (!peer || !msg) return;
    let preservedStatus = undefined;
    let preservedMarkable = false;
    // Расшифрованное сообщение заменяет placeholder с тем же id (или удаляет его).
    if (msg.replaceExisting && msg.id) {
      const rawPre = String(msg.rawBody !== undefined ? msg.rawBody : (msg.body || '')).trim();
      const regularPre = !msg.retractedId && !/^(HGEDIT1:|HGDEL1:|HGREACT1:)/i.test(rawPre) && !isHiddenBody(rawPre);
      if (regularPre) {
        const dedupePre = peer + '|' + msg.id + '|' + (msg.fromSelf ? '1' : '0') + '|' + (rawPre || String(msg.body || ''));
        // Повторный MAM-результат не должен удалять уже показанное сообщение.
        if (seenMsgIds.has(dedupePre)) return;
      }
      const arr0 = messagesByPeer.get(peer);
      if (arr0) {
        const idx0 = arr0.findIndex((x) => x.id === msg.id);
        if (idx0 >= 0) {
          const oldMsg = arr0[idx0];
          preservedStatus = oldMsg.status;
          preservedMarkable = !!oldMsg.markable;
          arr0.splice(idx0, 1);
        }
      }
      if (msg.removeOnly) {
        renderChats();
        if (state.chatId === peer) renderMessages();
        return;
      }
    }
    const rawBody = String(msg.rawBody !== undefined ? msg.rawBody : (msg.body || ''));
    const trimmedRaw = rawBody.trim();
    if (msg.retractedId) processDeleteControl(peer, msg.retractedId);
    if (/^HGEDIT1:/i.test(trimmedRaw)) { processEditControl(peer, msg, trimmedRaw); return; }
    if (/^HGDEL1:/i.test(trimmedRaw)) { processDeleteControl(peer, trimmedRaw.slice('HGDEL1:'.length).trim()); return; }
    if (/^HGREACT1:/i.test(trimmedRaw)) { processReactionControl(peer, msg, trimmedRaw); return; }
    if (trimmedRaw && isHiddenBody(trimmedRaw)) return;
    if (!msg.body && !trimmedRaw) return;

    let body = String(msg.body || '');
    let media = null;
    let botButtons = null;
    if (trimmedRaw.startsWith('HGMEDIA1:')) {
      media = parseMediaBody(trimmedRaw);
      if (!body) body = (media && media.caption) || mediaLabel(media) || '📎 Файл';
    } else if (trimmedRaw.startsWith('HGBTN1:')) {
      try {
        const p = JSON.parse(trimmedRaw.slice('HGBTN1:'.length));
        if (!body) body = p.text || '';
        if (Array.isArray(p.buttons)) botButtons = p.buttons;
      } catch (_) {}
    }
    if (!body && !media && !botButtons) return;

    const id = msg.id || uid('m');
    const dedupe = peer + '|' + id + '|' + (msg.fromSelf ? '1' : '0') + '|' + (trimmedRaw || body);
    if (seenMsgIds.has(dedupe)) return;
    seenMsgIds.add(dedupe);

    const ts = msg.ts || Date.now();
    const m = {
      id,
      fromSelf: !!msg.fromSelf,
      body,
      rawBody: trimmedRaw,
      ts,
      nick: msg.nick || '',
      from: msg.from || '',
      media,
      replyToId: msg.replyToId || (media && media.reply) || '',
      replyPreview: msg.replyPreview || (media && media.replyPreview) || '',
      edited: false,
      deleted: deletedIds.has(peer + '|' + id),
      reactions: {},
      botButtons,
      status: msg.fromSelf
        ? (msg.status != null ? msg.status : (preservedStatus != null ? preservedStatus : 0))
        : undefined,
      markable: msg.markable != null ? !!msg.markable : preservedMarkable,
    };
    const pk = peer + '|' + id;
    const pe = pendingEdits.get(pk);
    if (pe && pe.fromSelf === m.fromSelf && (!isMucJid(peer) || m.fromSelf || String(pe.nick).toLowerCase() === String(m.nick).toLowerCase())) {
      m.body = pe.text;
      m.edited = true;
      if (m.media) m.media.caption = pe.text;
      pendingEdits.delete(pk);
    }
    const pr = pendingReactions.get(pk);
    if (pr) {
      for (const [k, v] of pr) { if (v) m.reactions[k] = v; else delete m.reactions[k]; }
      pendingReactions.delete(pk);
    }

    const arr = messagesByPeer.get(peer) || [];
    if (!arr.some((x) => x.id === m.id)) arr.push(m);
    arr.sort((a, b) => a.ts - b.ts || a.id.localeCompare(b.id));
    if (arr.length > 400) arr.splice(0, arr.length - 400);
    messagesByPeer.set(peer, arr);

    const c = ensureChat(peer, { type: isMucJid(peer) ? 'group' : 'direct' });
    c.preview = (m.fromSelf ? 'Вы: ' : '') + messagePreviewText(m).slice(0, 120);
    c.ts = Math.max(c.ts || 0, ts);
    c.time = fmtTime(c.ts);
    if (!m.fromSelf && state.chatId !== peer && !msg.archived) c.unread = (c.unread || 0) + 1;

    renderChats();
    if (state.chatId === peer) renderMessages();
  }

  // ---------- Рендер ----------
  function setStatus(text, isError) {
    const banner = $('#conn-banner');
    if (!banner) return;
    const t = String(text || '').trim();
    // Баннер нужен только для ошибок и статуса подключения; при успехе не висит.
    const showBanner = !!t && (!!isError || !/^(Подключено|В сети)$/i.test(t));
    banner.textContent = t;
    banner.hidden = !showBanner;
    banner.classList.toggle('error', !!isError);
    const v = $('#conn-status-value'); if (v) v.textContent = text || '—';
    const dot = $('#profile-presence-dot');
    if (dot) dot.classList.toggle('offline', xmpp.status !== 'online');
    const st = $('#profile-status-text');
    if (st) st.textContent = xmpp.status === 'online' ? 'В сети' : (text || 'Не подключено');
  }

  function renderProfile() {
    const s = currentSession();
    const name = s ? s.user : '—';
    $('#profile-name').textContent = name;
    // В интерфейсе показываем короткий адрес @имя (HYID name@hydra —
    // внутренний идентификатор на сервере и в API).
    $('#profile-jid').textContent = s ? ('@' + s.user) : '—';
    const own = myJid();
    if (s && xmpp.status === 'online') fetchAvatarFor(own);
    const av = $('#profile-avatar');
    const url = avatarUrlFor(own);
    if (url) {
      av.innerHTML = `<img src="${esc(url)}" alt="">`;
      av.style.removeProperty('--avatar');
    } else {
      av.textContent = initials(name);
      av.style.setProperty('--avatar', avatarColor(name));
    }
    const rm = $('#avatar-remove-btn');
    if (rm) rm.hidden = !url;
  }

  function sortedChats() {
    return Array.from(chats.values()).sort((a, b) => (b.ts || 0) - (a.ts || 0));
  }

  function renderChats() {
    const q = state.search.trim().toLowerCase();
    const list = sortedChats().filter((c) => {
      if (state.filter === 'direct' && c.type !== 'direct') return false;
      if (state.filter === 'group' && c.type !== 'group') return false;
      if (!q) return true;
      return (c.title + ' ' + c.name + ' ' + c.preview + ' ' + local(c.jid)).toLowerCase().includes(q);
    });
    const listEl = $('#chat-list');
    listEl.innerHTML = list.map((c) => `
      <button class="chat-row" type="button" data-chat="${esc(c.jid)}">
        ${avatarHtml(c.jid, c.title)}
        <span class="chat-main">
          <span class="chat-head">
            <span class="chat-name">${esc(c.title)}</span>
          </span>
          <div class="chat-preview">${esc(c.preview || 'Нет сообщений')}</div>
        </span>
        <span class="chat-side">
          <span class="chat-time">${esc(c.time || '')}</span>
          ${c.unread ? `<span class="badge">${c.unread}</span>` : ''}
        </span>
      </button>
    `).join('');
    $('#chats-empty').hidden = list.length > 0;
    $$('#chats-filters .chip').forEach((chip) => chip.classList.toggle('is-active', chip.dataset.filter === state.filter));
    if (xmpp.status === 'online') {
      list.forEach((c) => { if (!/bot$/i.test(local(c.jid))) fetchAvatarFor(c.jid); });
    }
    renderWidgets();
  }

  function sameOriginAsset(url) {
    const raw = String(url || '').trim();
    if (!raw) return '';
    try {
      const u = new URL(raw, location.origin);
      if (/(^|\.)hydrachat\.online$/i.test(u.hostname) && /^\/(miniapps|widgets|files|icons)\//.test(u.pathname)) {
        return location.origin + u.pathname + u.search;
      }
      if (u.origin === location.origin) return u.href;
    } catch (_) {}
    return raw;
  }

  function normalizeCatalogItem(raw) {
    const id = String(raw.id || '').trim();
    const type = String(raw.type || 'miniapp').trim().toLowerCase();
    const title = String(raw.title || raw.name || id);
    const desc = String(raw.description || raw.subtitle || '');
    const icon = String(raw.icon || '');
    const photo = sameOriginAsset(raw.photo || '');
    const url = String(raw.url || '');
    const jid = String(raw.jid || (type === 'bot' ? (id + '@' + XMPP_DOMAIN) : ''));
    const handle = jid ? ('@' + local(jid)) : (raw.handle || (id ? '@' + id : ''));
    const permissions = Array.isArray(raw.permissions) ? raw.permissions.map(String) : [];
    return { id, type, kind: type === 'bot' ? 'bot' : 'app', name: title, title, desc, icon, photo, url, jid, handle, permissions, color: avatarColor(id || title), emoji: icon || (type === 'bot' ? '🤖' : '🧩') };
  }

  async function loadCatalog(force) {
    if (catalogLoaded && !force) return;
    try {
      const r = await fetch('/api/v1/catalog?limit=200', { headers: { 'Accept': 'application/json' } });
      const data = await r.json();
      const items = Array.isArray(data.items) ? data.items : [];
      catalog = items.map(normalizeCatalogItem).filter((x) => x.id);
      catalogLoaded = true;
    } catch (e) {
      if (!catalog.length) {
        catalog = [];
      }
    }
    renderCatalog();
    renderWidgets();
  }

  function renderCatalog() {
    const q = state.catalogSearch.trim().toLowerCase();
    const items = catalog.filter((item) => {
      if (state.catalogFilter === 'bot' && item.kind !== 'bot') return false;
      if (state.catalogFilter === 'app' && item.kind !== 'app') return false;
      if (!q) return true;
      return (item.name + ' ' + item.desc + ' ' + item.handle + ' ' + item.id).toLowerCase().includes(q);
    });
    $('#catalog-list').innerHTML = items.map((item) => {
      const avatar = item.photo
        ? `<span class="catalog-icon" style="--avatar:${esc(item.color)};padding:0;overflow:hidden;"><img src="${esc(item.photo)}" alt="" style="width:100%;height:100%;object-fit:cover;" onerror="var p=this.parentNode;p.textContent=this.dataset.emoji;" data-emoji="${esc(item.emoji || '🧩')}"></span>`
        : `<span class="catalog-icon" style="--avatar:${esc(item.color)}">${esc(item.emoji || '🧩')}</span>`;
      // Открытие по тапу на карточку (без отдельной кнопки "Открыть"), чтобы описание влезало.
      const openAttr = item.kind === 'bot'
        ? `data-open-user="${esc(local(item.handle || item.id))}"`
        : `data-open-miniapp="${esc(item.id)}"`;
      return `
      <div class="catalog-card catalog-card-clickable" ${openAttr} role="button" tabindex="0" aria-label="Открыть ${esc(item.name)}">
        ${avatar}
        <div class="catalog-main">
          <div class="catalog-head">
            <div class="catalog-name">${esc(item.name)}</div>
            <span class="tag ${item.kind === 'bot' ? 'tag-bot' : 'tag-app'}">${item.kind === 'bot' ? 'БОТ' : 'APP'}</span>
          </div>
          <div class="catalog-desc">${esc(item.desc || '')}</div>
          <div class="catalog-meta"><span class="handle">${esc(item.handle || '')}</span></div>
        </div>
      </div>`;
    }).join('') || '<div class="empty-state"><div class="empty-title">Ничего не найдено</div><div class="empty-sub">Попробуйте другой запрос</div></div>';
    $$('#catalog-filters .chip').forEach((chip) => chip.classList.toggle('is-active', chip.dataset.cfilter === state.catalogFilter));
  }

  // ---------- Виджеты мини-приложений на главном ----------
  const WIDGET_ALIASES = {
    weather: 'weather_app', weather_app: 'weather_app',
    currency: 'currency_app', currency_app: 'currency_app',
    vps: 'xytor_vps', xytor_vps: 'xytor_vps',
    bridge: 'bridge',
    botfather: 'botfather_app', botfather_app: 'botfather_app',
  };
  function widgetCatalogItem(id) {
    const alias = WIDGET_ALIASES[id] || id;
    return catalog.find((x) => x.id === id) || catalog.find((x) => x.id === alias) || null;
  }
  function widgetDisplay(id, data, item) {
    const title = (item && item.title) || id;
    const d = (data && typeof data === 'object') ? data : {};
    if (/weather/i.test(id)) {
      let temp = d.temp;
      if (temp != null && !/[°C]/.test(String(temp))) temp = String(temp) + '°';
      return { title: d.city ? String(d.city) : title, value: temp != null ? String(temp) : '—', sub: d.desc || title };
    }
    if (/currency/i.test(id)) {
      return { title: (d.from && d.to) ? `${d.from} → ${d.to}` : title, value: d.rate != null ? String(d.rate) : '—', sub: title };
    }
    if (/vps/i.test(id)) {
      const val = d.vps_count != null ? d.vps_count : (d.to != null ? d.to : (d.active != null ? d.active : '—'));
      return { title: 'VPS', value: String(val), sub: d.rate || d.balance || d.status || title };
    }
    if (/bridge/i.test(id)) {
      const val = d.mode || d.status || (d.synced != null ? (d.synced ? 'Синхронизировано' : 'Не синхронизировано') : '—');
      return { title: 'Bridge', value: String(val), sub: d.chats != null ? `Чатов: ${d.chats}` : title };
    }
    const value = d.value != null ? String(d.value) : (d.temp != null ? String(d.temp) : (d.rate != null ? String(d.rate) : (d.status || '—')));
    return { title, value, sub: d.sub || d.desc || d.title || title };
  }
  let widgetEditMode = false;
  let widgetLongPressTimer = null;
  let widgetSuppressClickUntil = 0;

  function readWidgetEntries() {
    const entries = [];
    try {
      for (let i = 0; i < localStorage.length; i++) {
        const k = localStorage.key(i);
        if (!k || !k.startsWith('hydra-widget:')) continue;
        const id = k.slice('hydra-widget:'.length);
        if (!id || id.startsWith('installed:')) continue;
        let data = {};
        try { data = JSON.parse(localStorage.getItem(k) || '{}'); } catch (_) {}
        entries.push({ key: k, id, data });
      }
    } catch (_) {}
    return entries;
  }

  function exitWidgetEditMode() {
    if (!widgetEditMode) return;
    widgetEditMode = false;
    renderWidgets();
  }

  function moveWidget(key, delta) {
    const entries = readWidgetEntries();
    const keys = entries.map((e) => e.key);
    const idx = keys.indexOf(key);
    const next = idx + delta;
    if (idx < 0 || next < 0 || next >= keys.length) return;
    const reordered = keys.slice();
    [reordered[idx], reordered[next]] = [reordered[next], reordered[idx]];
    const values = new Map(entries.map((e) => [e.key, localStorage.getItem(e.key)]));
    for (const k of keys) localStorage.removeItem(k);
    for (const k of reordered) {
      const v = values.get(k);
      if (v != null) localStorage.setItem(k, v);
    }
    widgetSuppressClickUntil = Date.now() + 300;
    renderWidgets();
  }

  function renderWidgets() {
    const row = $('#widgets-row');
    if (!row) return;
    const entries = readWidgetEntries();
    row.classList.toggle('is-editing', widgetEditMode);
    row.innerHTML = entries.map(({ key, id, data }, idx) => {
      const item = widgetCatalogItem(id);
      const disp = widgetDisplay(id, data, item);
      const controls = widgetEditMode ? `<div class="widget-card-controls">
        <button type="button" class="widget-card-move" data-widget-move="-1" data-widget-key="${esc(key)}" aria-label="Сдвинуть влево"${idx === 0 ? ' disabled' : ''}>‹</button>
        <button type="button" class="widget-card-move" data-widget-move="1" data-widget-key="${esc(key)}" aria-label="Сдвинуть вправо"${idx === entries.length - 1 ? ' disabled' : ''}>›</button>
      </div>` : '';
      const editBtn = widgetEditMode ? '' : `<button type="button" class="widget-card-edit" data-widget-edit="${esc(key)}" aria-label="Изменить порядок виджетов" title="Изменить порядок">⇄</button>`;
      return `<div class="widget-card" data-widget-open="${esc((item && item.id) || id)}" data-widget-key="${esc(key)}" role="button" tabindex="0">
        <button type="button" class="widget-card-remove" data-widget-remove="${esc(key)}" aria-label="Удалить виджет" title="Удалить виджет">×</button>
        ${editBtn}
        <div class="widget-card-top"><span class="widget-card-icon">${esc((item && item.emoji) || '🧩')}</span><span class="widget-card-title">${esc(disp.title)}</span></div>
        <div class="widget-card-value">${esc(disp.value)}</div>
        <div class="widget-card-sub">${esc(disp.sub || '')}</div>
        ${controls}
      </div>`;
    }).join('');
    row.hidden = entries.length === 0;
    if (!entries.length && widgetEditMode) { widgetEditMode = false; row.classList.remove('is-editing'); }
  }

  function reactionHtml(m) {
    const entries = Object.entries(m.reactions || {}).filter(([, e]) => e);
    if (!entries.length) return '';
    const counts = new Map();
    for (const [, e] of entries) counts.set(e, (counts.get(e) || 0) + 1);
    const mine = (m.reactions || {})[myReactionKey(state.chatId)] || '';
    return `<div class="bubble-reactions">` + Array.from(counts.entries()).map(([e, c]) =>
      `<button type="button" class="reaction-pill${mine === e ? ' is-mine' : ''}" data-reaction-pill="${esc(e)}" data-reaction-msg="${esc(m.id)}">${esc(e)}${c > 1 ? `<span class="reaction-count">${c}</span>` : ''}</button>`
    ).join('') + `</div>`;
  }

  function mediaHtml(m) {
    const media = m.media;
    if (!media) return '';
    const items = (media.items && media.items.length ? media.items : [{ kind: media.kind, url: media.url, key: media.key, mime: media.mime, name: media.name }]).filter((it) => it && it.url);
    if (!items.length) return '';
    if (items.length > 1) {
      return `<div class="bubble-media-grid">` + items.map((it, i) =>
        `<div class="bubble-media-slot" data-media-msg="${esc(m.id)}" data-media-idx="${i}" data-media-kind="image"><div class="bubble-media-loading">Загрузка...</div></div>`
      ).join('') + `</div>`;
    }
    const it = items[0];
    const kind = it.kind || media.kind || 'file';
    if (kind === 'image' || kind === 'sticker') {
      return `<div class="bubble-media-slot" data-media-msg="${esc(m.id)}" data-media-idx="0" data-media-kind="image"><div class="bubble-media-loading">Загрузка...</div></div>`;
    }
    if (kind === 'video') {
      return `<button type="button" class="bubble-file-card" data-media-msg="${esc(m.id)}" data-media-idx="0" data-media-kind="video"><span class="bubble-file-name">🎬 Видео</span><span class="bubble-file-sub">Нажмите, чтобы открыть</span></button>`;
    }
    const label = kind === 'voice' ? '🎤 Голосовое' : kind === 'audio' ? '🎵 Аудио' : ('📎 ' + (it.name || media.name || 'Файл'));
    const sub = it.mime || media.mime || (media.dur ? (media.dur + ' мс') : 'Нажмите, чтобы скачать');
    return `<button type="button" class="bubble-file-card" data-media-msg="${esc(m.id)}" data-media-idx="0" data-media-kind="${esc(kind)}"><span class="bubble-file-name">${esc(label)}</span><span class="bubble-file-sub">${esc(sub)}</span></button>`;
  }

  function bytesToB64(bytes) {
    let bin = '';
    for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
    return btoa(bin);
  }
  function b64ToBytes(b64) {
    const bin = atob(String(b64 || ''));
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }
  function mediaFetchUrl(url) {
    try {
      const u = new URL(url, location.origin);
      if (u.hostname === '201.8.90.241' || /(^|\.)(hydrachat\.online|hydra\.h2onetwork\.pro|h2onetwork\.pro)$/i.test(u.hostname)) {
        if (/^\/(files|upload)\//.test(u.pathname)) return location.origin + u.pathname + u.search;
      }
    } catch (_) {}
    return url;
  }
  function mediaCacheKey(item) { return String(item.url || '') + '|' + String(item.key || ''); }
  function cacheDecryptedMedia(item, objectUrl) {
    mediaBlobCache.set(mediaCacheKey(item), Promise.resolve(objectUrl));
  }
  function getMediaObjectUrl(item) {
    const fetchUrl = mediaFetchUrl(item.url || '');
    if (!item.key) return Promise.resolve(fetchUrl);
    const ck = mediaCacheKey(item);
    if (mediaBlobCache.has(ck)) return mediaBlobCache.get(ck);
    const p = (async () => {
      if (!window.crypto || !crypto.subtle) throw new Error('crypto_unavailable');
      const r = await fetch(fetchUrl, { credentials: 'omit' });
      if (!r.ok) throw new Error('media_fetch_failed');
      const buf = new Uint8Array(await r.arrayBuffer());
      if (buf.length < 12 + 16) throw new Error('media_bad_size');
      const key = b64ToBytes(item.key);
      const iv = buf.slice(0, 12);
      const ct = buf.slice(12);
      const ck2 = await crypto.subtle.importKey('raw', key, { name: 'AES-GCM' }, false, ['decrypt']);
      const plain = await crypto.subtle.decrypt({ name: 'AES-GCM', iv, tagLength: 128 }, ck2, ct);
      const blob = new Blob([plain], { type: item.mime || 'application/octet-stream' });
      return URL.createObjectURL(blob);
    })();
    mediaBlobCache.set(ck, p);
    p.catch(() => { if (mediaBlobCache.get(ck) === p) mediaBlobCache.delete(ck); });
    return p;
  }
  function hydrateImageSlots(root) {
    $$('[data-media-msg][data-media-kind="image"]', root).forEach((slot) => {
      if (slot.dataset.loading === '1') return;
      slot.dataset.loading = '1';
      const m = findMessage(state.chatId, slot.dataset.mediaMsg);
      if (!m || !m.media) return;
      const item = (m.media.items || [])[Number(slot.dataset.mediaIdx || 0)] || m.media;
      getMediaObjectUrl(item).then((url) => {
        if (!slot.isConnected) return;
        slot.innerHTML = `<img class="bubble-img" src="${esc(url)}" alt="Изображение">`;
        const img = slot.firstElementChild;
        if (img) img.addEventListener('load', () => {
          const box = $('#messages');
          if (box && box.dataset.stickBottom === '1') box.scrollTop = box.scrollHeight;
        }, { once: true });
      }).catch(() => {
        if (slot.isConnected) slot.innerHTML = '<div class="bubble-media-loading">Не удалось загрузить</div>';
      });
    });
  }
  async function openMediaElement(el) {
    const m = findMessage(state.chatId, el.dataset.mediaMsg);
    if (!m || !m.media) return;
    const item = (m.media.items || [])[Number(el.dataset.mediaIdx || 0)] || m.media;
    const kind = el.dataset.mediaKind || item.kind || 'file';
    if (kind === 'image') return;
    el.disabled = true;
    try {
      const url = await getMediaObjectUrl(item);
      if (kind === 'video') {
        const vid = document.createElement('video');
        vid.className = 'bubble-video'; vid.controls = true; vid.playsInline = true; vid.src = url;
        el.replaceWith(vid);
      } else if (kind === 'audio' || kind === 'voice') {
        const aud = document.createElement('audio');
        aud.className = 'bubble-audio'; aud.controls = true; aud.src = url;
        el.replaceWith(aud);
      } else {
        const a = document.createElement('a');
        a.href = url; a.download = item.name || m.media.name || 'file';
        document.body.appendChild(a); a.click(); a.remove();
        el.disabled = false;
        toast('Файл готов к скачиванию');
      }
    } catch (_) {
      el.disabled = false;
      toast('Не удалось открыть файл');
    }
  }

  function chatSubtitle(c) {
    if (!c) return '';
    if (c.type === 'group') {
      const room = local(c.jid);
      const title = String(c.title || '');
      // Не дублируем название комнаты под заголовком.
      return (room && room.toLowerCase() !== title.toLowerCase()) ? room : '';
    }
    return xmpp.status === 'online' ? 'в сети' : '';
  }

  function updateChatMessagesPadding() {
    const box = $('#messages');
    const composer = $('#composer');
    if (!box || !composer) return;
    const h = composer.offsetHeight || 0;
    if (h > 0) box.style.paddingBottom = (h + 12) + 'px';
  }

  function scrollMessagesToBottom(box) {
    if (!box) return;
    const apply = () => { box.scrollTop = box.scrollHeight; };
    apply();
    requestAnimationFrame(() => { apply(); requestAnimationFrame(apply); });
    setTimeout(apply, 80);
    setTimeout(apply, 300);
  }

  function renderMessages(forceBottom) {
    const peer = state.chatId;
    const c = peer ? chats.get(peer) : null;
    if (!c) return;
    $('#chat-title').textContent = c.title;
    $('#chat-sub').textContent = chatSubtitle(c);
    const chatAv = $('#chat-avatar');
    if (chatAv) {
      const url = avatarUrlFor(peer);
      chatAv.innerHTML = url ? `<img src="${esc(url)}" alt="">`
        : `<span class="avatar-text" style="--avatar:${esc(avatarColor(c.title || peer))}">${esc(initials(c.title || peer))}</span>`;
      if (xmpp.status === 'online' && !/bot$/i.test(local(peer))) fetchAvatarFor(peer);
    }
    const msgs = messagesByPeer.get(peer) || [];
    const box = $('#messages');
    const nearBottom = !box.clientHeight || (box.scrollHeight - box.scrollTop - box.clientHeight < 140);
    const stickBottom = forceBottom === true || box.dataset.stickBottom === '1' || nearBottom;
    box.dataset.stickBottom = stickBottom ? '1' : '0';
    updateChatMessagesPadding();
    let html = '';
    let lastDay = '';
    for (const m of msgs) {
      const day = fmtDay(m.ts);
      if (day && day !== lastDay) { html += `<div class="day-chip">${esc(day)}</div>`; lastDay = day; }
      const cls = m.fromSelf ? 'bubble-out' : 'bubble-in';
      let who = '';
      if (!m.fromSelf && c.type === 'group' && m.nick) {
        // Ник в комнате Hydra = username участника; по нему тянем аватар
        // из vCard-temp и показываем рядом с именем отправителя.
        const senderJid = m.nick.includes('@') ? bare(m.nick) : (m.nick.toLowerCase() + '@' + XMPP_DOMAIN);
        if (xmpp.status === 'online' && !/bot$/i.test(local(senderJid))) fetchAvatarFor(senderJid);
        who = `<div class="bubble-meta bubble-sender">${avatarHtml(senderJid, m.nick, 'avatar-xs')}<span>${esc(m.nick)}</span></div>`;
      }
      if (m.deleted) {
        html += `<div class="bubble ${cls} bubble-deleted" data-message-id="${esc(m.id)}">${who}<div class="bubble-deleted-text">Сообщение удалено</div><div class="bubble-meta"><span>${esc(fmtTime(m.ts))}</span></div></div>`;
        continue;
      }
      let replyHtml = '';
      if (m.replyToId) {
        const target = msgs.find((x) => x.id === m.replyToId);
        const rname = target ? senderLabel(target, c) : (m.replyPreview ? 'Ответ' : 'Сообщение');
        const rtext = target ? messagePreviewText(target) : (m.replyPreview || 'Сообщение');
        replyHtml = `<button type="button" class="bubble-reply" data-reply-jump="${esc(m.replyToId)}"><span class="bubble-reply-name">${esc(rname)}</span><span class="bubble-reply-text">${esc(rtext)}</span></button>`;
      }
      let media = '';
      let text = '';
      if (m.media) {
        media = mediaHtml(m);
        const cap = m.media.caption || ((m.body && m.body !== mediaLabel(m.media)) ? m.body : '');
        if (cap) text = cap;
      } else {
        text = String(m.body || '');
        const mUrl = text.match(/https?:\/\/\S+/);
        if (mUrl && isImageUrl(mUrl[0])) {
          media = `<img class="bubble-img" src="${esc(mUrl[0])}" alt="Изображение" loading="lazy">`;
          if (text.trim() === mUrl[0]) text = '';
        } else if (mUrl && /^https?:\/\/\S+$/.test(text.trim())) {
          media = `<a class="bubble-file" href="${esc(text.trim())}" target="_blank" rel="noopener">${esc(text.trim())}</a>`;
          text = '';
        }
      }
      let btns = '';
      if (Array.isArray(m.botButtons) && m.botButtons.length) {
        btns = `<div class="bot-buttons">` + m.botButtons.map((row) => `<div class="bot-button-row">` +
          (Array.isArray(row) ? row.map((b) => `<button type="button" class="bot-button" data-bot-msg="${esc(m.id)}" data-bot-data="${esc(b && b.data != null ? b.data : '')}">${esc(b && b.text ? b.text : '')}</button>`).join('') : '') +
          `</div>`).join('') + `</div>`;
      }
      const reactions = reactionHtml(m);
      const edited = m.edited ? ' <span class="bubble-edited">изменено</span>' : '';
      const ticks = m.fromSelf ? tickHtml(m.status) : '';
      html += `<div class="bubble ${cls}" data-message-id="${esc(m.id)}">${who}${replyHtml}${media}${text ? `<div class="bubble-text">${esc(text)}</div>` : ''}${btns}${reactions}<div class="bubble-meta"><span>${esc(fmtTime(m.ts))}${edited}${ticks}</span><button class="bubble-more" type="button" data-msg-more="${esc(m.id)}" aria-label="Действия с сообщением">⋯</button></div></div>`;
    }
    box.innerHTML = html || '<div class="empty-state" style="padding-top:40px;"><div class="empty-title">Нет сообщений</div><div class="empty-sub">Напишите первое сообщение</div></div>';
    hydrateImageSlots(box);
    if (stickBottom) scrollMessagesToBottom(box);
  }

  function openChat(jid) {
    const peer = bare(jid);
    if (!peer) return;
    ensureChat(peer);
    state.chatId = peer;
    state.replyTo = null;
    state.editing = null;
    updateComposerBar();
    const c = chats.get(peer);
    if (c) c.unread = 0;
    renderChats();
    showScreen('chat');
    updateAppHeight();
    renderMessages(true);
    $('#message-input').value = '';
    setComposerState();
    sendDisplayedForChat(peer);
    // Для комнаты всегда догружаем MAM-историю (архив самой комнаты), а не только при пустом кэше:
    // история из presence при join ограничена, поэтому старые посты иначе не видны.
    const msgs = messagesByPeer.get(peer) || [];
    if (xmpp.status === 'online') {
      if (isMucJid(peer)) {
        if (msgs.length === 0) xmpp.joinRoom(peer, myNick());
        if (!mamRoomsRequested.has(peer)) {
          mamRoomsRequested.add(peer);
          xmpp.fetchMam(peer).then(() => { renderMessages(); renderChats(); sendDisplayedForChat(peer); })
            .catch(() => { mamRoomsRequested.delete(peer); });
        }
      } else if (msgs.length === 0) {
        xmpp.fetchMam(peer).then(() => { renderMessages(); renderChats(); sendDisplayedForChat(peer); }).catch(() => {});
      }
    }
  }

  // ---------- Навигация / UI ----------
  function showScreen(name) {
    ['login', 'chats', 'catalog', 'settings', 'chat', 'wall', 'spaces'].forEach((id) => {
      const el = $('#screen-' + id);
      if (el) el.hidden = id !== name;
    });
    const showIsland = ['chats', 'catalog', 'settings', 'wall', 'spaces'].includes(name);
    $('#island').hidden = !showIsland;
    document.body.classList.toggle('chat-open', name === 'chat');
    if (name === 'chat') updateChatMessagesPadding();
    window.scrollTo(0, 0);
  }

  function setTab(tab) {
    state.tab = tab;
    showScreen(tab);
    $$('.island-tab').forEach((btn) => btn.classList.toggle('is-active', btn.dataset.tab === tab));
  }

  function setComposerState() {
    const hasText = $('#message-input').value.trim().length > 0;
    $('#send-btn').classList.toggle('is-ready', hasText);
  }

  function updateComposerBar() {
    const bar = $('#reply-bar');
    if (!bar) return;
    if (state.editing) {
      const m = findMessage(state.chatId, state.editing.id);
      $('#reply-label').textContent = 'Редактирование';
      $('#reply-preview').textContent = messagePreviewText(m);
      bar.hidden = false;
    } else if (state.replyTo) {
      $('#reply-label').textContent = 'Ответ';
      $('#reply-preview').textContent = (state.replyTo.ref && messagePreviewText(state.replyTo.ref)) || state.replyTo.preview || 'Сообщение';
      bar.hidden = false;
    } else {
      bar.hidden = true;
    }
    requestAnimationFrame(updateChatMessagesPadding);
  }
  function clearComposerContext(clearInput) {
    state.replyTo = null;
    state.editing = null;
    updateComposerBar();
    if (clearInput) $('#message-input').value = '';
    setComposerState();
  }

  async function copyTextToClipboard(text, message = 'Скопировано', top = false) {
    const value = String(text || '');
    try {
      await navigator.clipboard.writeText(value);
    } catch (_) {
      const ta = document.createElement('textarea');
      ta.value = value;
      ta.style.position = 'fixed';
      ta.style.opacity = '0';
      document.body.appendChild(ta);
      ta.select();
      try { document.execCommand('copy'); } catch (_) {}
      ta.remove();
    }
    toast(message || 'Скопировано', top);
  }

  function openMessageActions(id) {
    const m = findMessage(state.chatId, id);
    if (!m || m.deleted) return;
    state.actionMsgId = id;
    $('#msg-action-preview').textContent = messagePreviewText(m);
    const text = String(m.body || '').trim();
    const canEdit = m.fromSelf && !m.media && !!text;
    $('#msg-action-edit').hidden = !canEdit;
    $('#msg-action-copy').hidden = !text;
    const mine = (m.reactions || {})[myReactionKey(state.chatId)] || '';
    $$('#reaction-row [data-reaction]').forEach((btn) => btn.classList.toggle('is-active', btn.dataset.reaction === mine));
    $('#msg-action-sheet').hidden = false;
  }
  function closeMessageActions() {
    state.actionMsgId = null;
    $('#msg-action-sheet').hidden = true;
  }

  async function toggleReaction(msgId, emoji) {
    const peer = state.chatId;
    if (!peer || !msgId) return;
    if (xmpp.status !== 'online') { toast('Нет подключения к серверу'); return; }
    const m = findMessage(peer, msgId);
    if (!m || m.deleted) return;
    const key = myReactionKey(peer);
    const current = (m.reactions || {})[key] || '';
    const next = current === emoji ? '' : emoji;
    if (next) m.reactions[key] = next; else delete m.reactions[key];
    renderMessages();
    try { await xmpp.sendControl(peer, 'HGREACT1:' + msgId + ':' + next); }
    catch (_) {
      if (current) m.reactions[key] = current; else delete m.reactions[key];
      renderMessages();
      toast('Не удалось отправить реакцию');
    }
  }

  async function deleteMessageForAll(msgId) {
    const peer = state.chatId;
    if (!peer || !msgId) return;
    if (xmpp.status !== 'online') { toast('Нет подключения к серверу'); return; }
    try {
      await xmpp.sendControl(peer, 'HGDEL1:' + msgId);
      xmpp.retractMessage(peer, msgId, false);
    } catch (_) { toast('Не удалось удалить сообщение'); return; }
    processDeleteControl(peer, msgId);
    closeMessageActions();
  }

  function jumpToMessage(id) {
    const box = $('#messages');
    if (!box || !id) return;
    const el = Array.from(box.children).find((x) => x.dataset && x.dataset.messageId === id);
    if (!el) { toast('Сообщение не найдено'); return; }
    el.scrollIntoView({ behavior: 'smooth', block: 'center' });
    el.classList.add('is-highlight');
    setTimeout(() => el.classList.remove('is-highlight'), 1300);
  }

  async function handleBotButton(btn) {
    if (btn.disabled) return;
    if (!state.chatId || xmpp.status !== 'online') { toast('Нет подключения к серверу'); return; }
    try {
      await xmpp.sendBotCallback(state.chatId, btn.dataset.botMsg || '', btn.dataset.botData || '');
      btn.disabled = true;
      btn.classList.add('is-pressed');
    } catch (_) { toast('Не удалось отправить ответ'); }
  }

  function setNewChatMode(mode) {
    state.newChatMode = ['direct', 'group', 'channel'].includes(mode) ? mode : 'direct';
    const direct = state.newChatMode === 'direct';
    $$('#new-chat-tabs [data-newchat-mode]').forEach((btn) => btn.classList.toggle('is-active', btn.dataset.newchatMode === state.newChatMode));
    $('#new-chat-user-field').hidden = !direct;
    $('#new-chat-room-fields').hidden = direct;
    $('#new-chat-submit').textContent = direct ? 'Открыть чат' : (state.newChatMode === 'group' ? 'Создать группу' : 'Создать канал');
    $('#new-chat-error').textContent = '';
    setTimeout(() => { (direct ? $('#new-chat-user') : $('#new-chat-title-input')).focus(); }, 50);
  }

  function toast(message, top = false) {
    const el = $('#toast');
    el.textContent = message;
    el.classList.toggle('is-top', !!top);
    el.classList.add('is-visible');
    clearTimeout(toast._timer);
    toast._timer = setTimeout(() => el.classList.remove('is-visible'), 1800);
  }

  function setAuthMode(mode) {
    state.authMode = mode;
    $$('#auth-tabs [data-auth-tab]').forEach((btn) => {
      const active = btn.dataset.authTab === mode;
      btn.classList.toggle('is-active', active);
      btn.setAttribute('aria-selected', String(active));
    });
    $('#register-fields').hidden = mode !== 'register';
    $('#auth-submit').textContent = mode === 'register' ? 'Зарегистрироваться' : 'Войти';
    $('#auth-note').textContent = mode === 'register'
      ? 'Создайте аккаунт Hydra. После регистрации вход выполнится автоматически.'
      : 'Войдите в свой аккаунт Hydra.';
    $('#login-pass').autocomplete = mode === 'register' ? 'new-password' : 'current-password';
    $('#auth-error').textContent = '';
    if (mode === 'register') loadCaptcha();
  }

  function setAuthBusy(busy, label) {
    state.busy = busy;
    const btn = $('#auth-submit');
    btn.disabled = busy;
    if (busy) btn.textContent = label || 'Подождите...';
    else btn.textContent = state.authMode === 'register' ? 'Зарегистрироваться' : 'Войти';
  }

  function showAuthError(msg) { $('#auth-error').textContent = msg || ''; }

  async function loadCaptcha() {
    const img = $('#captcha-image');
    try {
      img.removeAttribute('src');
      const r = await fetch(AUTH_BASE + '/api/auth/captcha', { headers: { 'Accept': 'application/json' } });
      const data = await r.json().catch(() => ({}));
      if (!r.ok || !data.id || !data.image) throw new Error(data.error || 'captcha_failed');
      state.captchaId = data.id;
      img.src = 'data:image/png;base64,' + data.image;
      $('#captcha-code').value = '';
    } catch (e) {
      state.captchaId = null;
      showAuthError('Не удалось загрузить капчу. Проверьте соединение и нажмите «обновить».');
    }
  }

  async function doRegister() {
    const user = normalizeUser($('#login-user').value);
    const pass = $('#login-pass').value;
    const pass2 = $('#login-pass2').value;
    const captcha = ($('#captcha-code').value || '').trim().toUpperCase();
    const agree = $('#agree-terms').checked;
    const err = validateUsername(user);
    if (err) { showAuthError(err); return; }
    if (!pass || pass.length < 6) { showAuthError('Пароль должен быть не короче 6 символов.'); return; }
    if (pass !== pass2) { showAuthError('Пароли не совпадают.'); return; }
    if (!agree) { showAuthError('Нужно принять условия и политику конфиденциальности.'); return; }
    if (!state.captchaId || !captcha) { showAuthError('Введите код с картинки.'); return; }

    setAuthBusy(true, 'Создаём аккаунт...');
    showAuthError('');
    try {
      const r = await fetch(AUTH_BASE + '/api/auth/register', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'Accept': 'application/json' },
        body: JSON.stringify({ username: user, password: pass, captcha_id: state.captchaId, captcha })
      });
      const data = await r.json().catch(() => ({}));
      if (!r.ok) {
        const code = data.error || 'register_failed';
        const map = {
          bad_captcha: 'Неверный код с картинки.',
          login_taken: 'Этот логин уже занят.',
          rate_limited: 'Слишком много попыток. Попробуйте позже.',
          bad_password: 'Пароль слишком короткий или некорректный.',
          bad_username: 'Некорректное имя пользователя.',
          bad_invite: 'Нужен инвайт.',
          network: 'Ошибка сети.',
        };
        showAuthError(map[code] || ('Ошибка регистрации: ' + code));
        await loadCaptcha();
        return;
      }
      // успех — сохраняем сессию и логинимся в XMPP
      // Новый аккаунт не должен унаследовать чаты/состояние прошлого.
      xmpp.disconnect();
      clearAccountState();
      saveSession({ user, pass });
      setAuthBusy(true, 'Входим...');
      try {
        await connectAndEnter(user, pass);
      } catch (e) {
        // Аккаунт уже создан; даём понятную ошибку входа.
        showAuthError((e && e.message) ? ('Аккаунт создан, но войти не удалось: ' + e.message) : 'Аккаунт создан, но войти не удалось. Нажмите «Вход».');
      }
    } catch (e) {
      showAuthError('Ошибка сети. Проверьте интернет и попробуйте снова.');
    } finally {
      if ($('#screen-login') && !$('#screen-login').hidden) setAuthBusy(false);
    }
  }

  async function doLogin() {
    const user = normalizeUser($('#login-user').value);
    const pass = $('#login-pass').value;
    const err = validateUsername(user);
    if (err) { showAuthError(err); return; }
    if (!pass) { showAuthError('Введите пароль.'); return; }
    setAuthBusy(true, 'Входим...');
    showAuthError('');
    try {
      xmpp.disconnect();
      clearAccountState();
      saveSession({ user, pass });
      await connectAndEnter(user, pass);
    } catch (e) {
      const msg = e && e.message ? e.message : 'Не удалось войти.';
      // Сбрасываем сохранённый пароль только при явной ошибке авторизации.
      if (/Неверный логин или пароль|Ошибка авторизации/i.test(msg)) clearSession();
      showAuthError(msg);
    } finally {
      if ($('#screen-login') && !$('#screen-login').hidden) setAuthBusy(false);
    }
  }

  async function connectAndEnter(user, pass) {
    renderProfile();
    setStatus('Подключение...', false);
    await xmpp.connect({ jid: userJid(user), password: pass });
    // успешный connect
    onSignedIn();
  }

  function onSignedIn() {
    renderProfile();
    renderFriendRequests();
    renderMsgPrivacy();
    setTab('chats');
    renderChats();
    renderCatalog();
    setStatus('Подключено', false);
    setAuthBusy(false);
    maybeShowInstallBanner();
    // если список пуст — подтянем MAM ещё раз после небольшой паузы (на случай гонки)
    setTimeout(() => {
      if (xmpp.status === 'online' && chats.size === 0) {
        xmpp.fetchMam().then(() => { renderChats(); }).catch(() => {});
      }
    }, 1200);
  }

  function clearAccountState() {
    chats.clear();
    messagesByPeer.clear();
    mamRoomsRequested.clear();
    seenMsgIds.clear();
    rosterNames.clear();
    friends.clear();
    outgoingRequests.clear();
    incomingRequests.clear();
    friendRequestsExpanded = false;
    peerPrivacyCache.clear();
    try {
      for (const a of avatarCache.values()) {
        if (a && a.url && a.url.startsWith('blob:')) URL.revokeObjectURL(a.url);
      }
    } catch (_) {}
    avatarCache.clear();
    avatarTried.clear();
    avatarLoading.clear();
    state.msgPrivacy = 'all';
    state.chatId = null;
    state.replyTo = null;
    state.editing = null;
  }

  function logout() {
    xmpp.disconnect();
    clearSession();
    clearAccountState();
    closeAvatarCrop();
    closeAvatarGallery();
    renderFriendRequests();
    renderMsgPrivacy();
    showScreen('login');
    $('#island').hidden = true;
    setAuthMode('login');
    showAuthError('');
    setStatus('', false);
    renderProfile();
  }

  // ---------- Приватность сообщений и друзья ----------
  function renderFriendRequests() {
    const el = $('#friend-requests');
    if (!el) return;
    const list = Array.from(incomingRequests);
    el.hidden = list.length === 0;
    if (list.length === 0) { friendRequestsExpanded = false; el.innerHTML = ''; return; }
    // A wave of requests collapses into one summary card so the chat list
    // stays visible; "Показать все" opens the full list inline.
    if (list.length > 2 && !friendRequestsExpanded) {
      el.innerHTML = `
        <div class="friend-request friend-request-summary">
          <div class="friend-request-main">
            <div class="friend-request-name">Заявки в друзья</div>
            <div class="friend-request-sub">${list.length} человек хотят добавить вас в друзья</div>
          </div>
          <div class="friend-request-actions">
            <button type="button" class="friend-request-btn accept" data-accept-all-requests="1">Принять все</button>
            <button type="button" class="friend-request-btn decline" data-show-requests="1">Показать все</button>
          </div>
        </div>`;
      return;
    }
    el.innerHTML = list.map((jid) => `
      <div class="friend-request" data-request-jid="${esc(jid)}">
        <div class="friend-request-main">
          <div class="friend-request-name">@${esc(local(jid))}</div>
          <div class="friend-request-sub">Хочет добавить вас в друзья</div>
        </div>
        <div class="friend-request-actions">
          <button type="button" class="friend-request-btn accept" data-accept-request="${esc(jid)}">Принять</button>
          <button type="button" class="friend-request-btn decline" data-decline-request="${esc(jid)}">Отклонить</button>
        </div>
      </div>`).join('');
  }

  function renderMsgPrivacy() {
    $$('#msg-privacy-segmented button').forEach((btn) => {
      const active = btn.dataset.msgPrivacy === state.msgPrivacy;
      btn.classList.toggle('is-active', active);
      btn.setAttribute('aria-checked', String(active));
    });
  }

  async function syncOwnMessagePrivacy() {
    if (xmpp.status !== 'online') return;
    try {
      const vc = await xmpp.fetchVCard(null);
      const f = xmpp.vcardField(vc, MSG_PRIVACY_FIELD);
      state.msgPrivacy = (f && f.toLowerCase() === 'friends') ? 'friends' : 'all';
    } catch (_) {
      // Сервер не отдал профиль — остаётся значение по умолчанию «Все».
    }
    renderMsgPrivacy();
  }

  function sendFriendRequest(jid) {
    const peer = bare(jid);
    if (!peer) return;
    if (!outgoingRequests.has(peer) && !friends.has(peer)) {
      xmpp.sendPresenceSubscribe(peer);
      outgoingRequests.add(peer);
    }
    renderFriendRequests();
  }

  function acceptFriend(jid) {
    const peer = bare(jid);
    if (!peer) return;
    xmpp.sendPresenceSubscribed(peer);
    xmpp.sendPresenceSubscribe(peer);
    friends.add(peer);
    incomingRequests.delete(peer);
    outgoingRequests.delete(peer);
    xmpp.announceKey(peer, true, false).catch(() => {});
    renderFriendRequests();
    renderChats();
  }

  function declineFriend(jid) {
    const peer = bare(jid);
    if (!peer) return;
    xmpp.sendPresenceUnsubscribed(peer);
    incomingRequests.delete(peer);
    renderFriendRequests();
  }

  /**
   * Проверяет, можно ли писать собеседнику. Если у него в профиле выбрано
   * «Друзья», а мы ещё не друзья — отправляет заявку и возвращает false.
   */
  async function ensureCanMessage(peerJid) {
    const peer = bare(peerJid);
    if (!peer || isMucJid(peer) || peer === bare(myJid())) return true;
    if (friends.has(peer)) return true;
    let policy = 'all';
    try { policy = await xmpp.getPeerMessagePrivacy(peer); } catch (_) {}
    if (policy !== 'friends') return true;
    if (incomingRequests.has(peer)) {
      acceptFriend(peer);
      return true;
    }
    const already = outgoingRequests.has(peer);
    if (!already) {
      sendFriendRequest(peer);
      toast('Заявка в друзья отправлена. После её принятия можно будет писать.');
    } else {
      toast('Заявка в друзья уже отправлена. Дождитесь её принятия.');
    }
    return false;
  }

  // ---------- XMPP события ----------
  xmpp.onStatus = (status, detail) => {
    if (status === 'connecting') setStatus('Подключение...', false);
    else if (status === 'online') { setStatus('Подключено', false); syncOwnMessagePrivacy(); }
    else if (status === 'error') setStatus(detail || 'Ошибка подключения', true);
    else setStatus(detail || 'Не подключено', !!detail);
    if (state.chatId) {
      const c = chats.get(state.chatId);
      if (c) $('#chat-sub').textContent = chatSubtitle(c);
    }
  };

  xmpp.onRoster = (items) => {
    for (const it of items) {
      if (!it.jid) continue;
      if (it.name) rosterNames.set(it.jid, it.name);
      const isRoom = !!(it.isRoom || isMucJid(it.jid));
      ensureChat(it.jid, { name: it.name || undefined, type: isRoom ? 'group' : 'direct' });
      if (isRoom) {
        // вступим в комнату тихо, чтобы получать новые сообщения
        try { xmpp.joinRoom(it.jid, it.nick || myNick()); } catch (_) {}
        continue;
      }
      const sub = String(it.subscription || '');
      const peer = bare(it.jid);
      if (sub === 'both') {
        friends.add(peer); outgoingRequests.delete(peer); incomingRequests.delete(peer);
      } else if (sub === 'to') {
        if (!friends.has(peer)) outgoingRequests.add(peer);
      } else if (sub === 'from') {
        if (!friends.has(peer) && !outgoingRequests.has(peer)) incomingRequests.add(peer);
      }
    }
    renderFriendRequests();
    renderChats();
  };

  xmpp.onPresence = (el) => {
    const type = el.getAttribute('type') || '';
    const from = bare(el.getAttribute('from') || '');
    const self = bare(xmpp.jid);
    if (!from || from === self || isMucJid(from)) return;
    if (type === 'subscribe') {
      if (friends.has(from) || outgoingRequests.has(from)) {
        xmpp.sendPresenceSubscribed(from);
        friends.add(from);
        incomingRequests.delete(from);
        outgoingRequests.delete(from);
        xmpp.announceKey(from, true, false).catch(() => {});
      } else if (!incomingRequests.has(from)) {
        incomingRequests.add(from);
        toast('@' + local(from) + ' хочет добавить вас в друзья');
      }
      renderFriendRequests();
    } else if (type === 'subscribed') {
      friends.add(from);
      outgoingRequests.delete(from);
      incomingRequests.delete(from);
      xmpp.announceKey(from, true, false).catch(() => {});
      renderFriendRequests();
    } else if (type === 'unsubscribed') {
      outgoingRequests.delete(from);
      incomingRequests.delete(from);
      renderFriendRequests();
    }
  };

  xmpp.onMessage = (m) => {
    // Если выбрано «Друзья» — входящие от не-друзей не показываем и не сохраняем.
    if (!m.fromSelf && !isMucJid(m.peer) && state.msgPrivacy === 'friends'
        && !friends.has(bare(m.peer))) return;
    addMessage(m.peer, m);
  };

  // ---------- Мини-приложения ----------
  // Внешние мини-приложения (hydrachat.online, vps) переводим на тот же origin,
  // чтобы их можно было открыть в iframe без X-Frame-Options/UA-гейта.
  function resolveMiniAppUrl(item) {
    const raw = String(item.url || '').trim();
    const fallback = location.origin + '/miniapps/' + encodeURIComponent(item.id) + '/';
    if (!raw) return { url: fallback, external: false, display: fallback };
    try {
      const u = new URL(raw, location.origin);
      if (u.hostname === 'vps.cluster.h2onetwork.pro') {
        return { url: location.origin + '/miniapps/vps/index.html', external: false, display: u.href };
      }
      if (/(^|\.)hydrachat\.online$/i.test(u.hostname) && /^\/(miniapps|widgets)\//.test(u.pathname)) {
        return { url: location.origin + u.pathname + u.search + u.hash, external: false, display: u.href };
      }
      if (u.origin === location.origin) return { url: u.href, external: false, display: u.href };
      return { url: u.href, external: true, display: u.href };
    } catch (_) {
      const external = /^https?:\/\//i.test(raw) && !raw.startsWith(location.origin);
      return { url: raw, external, display: raw };
    }
  }

  function miniAppThemeParams() {
    const dark = state.theme === 'dark' || (state.theme === 'system' && window.matchMedia('(prefers-color-scheme: dark)').matches);
    if (dark) {
      return { bg_color:'#111318', text_color:'#FFFFFF', hint_color:'#A9ABB1', link_color:'#4A90D9', button_color:'#4A90D9', button_text_color:'#FFFFFF', secondary_bg_color:'#1A1D24' };
    }
    return { bg_color:'#FFFFFF', text_color:'#111318', hint_color:'#6B7280', link_color:'#2F7FD6', button_color:'#2F7FD6', button_text_color:'#FFFFFF', secondary_bg_color:'#F7F7F8' };
  }

  function miniAppWidgetKey(id) { return 'hydra-widget:' + id; }
  function readMiniAppWidget(ctx) {
    const keys = [ctx.item && ctx.item.id, ctx.appId].filter(Boolean);
    for (const k of keys) {
      try {
        const v = localStorage.getItem(miniAppWidgetKey(k));
        if (v) return v;
      } catch (_) {}
    }
    return null;
  }

  // Подписанный initData выдаёт сервер под Basic-auth XMPP-аккаунта.
  function signedInitDataFor(item) {
    const s = currentSession();
    if (!s || !s.user || !s.pass) return Promise.resolve('');
    const key = item.id;
    const hit = initDataCache.get(key);
    if (hit && hit.value && Date.now() - hit.at < 10 * 60 * 1000) return Promise.resolve(hit.value);
    if (hit && hit.pending) return hit.pending;
    const p = fetch('/api/v1/miniapps/initdata', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'Accept': 'application/json',
        'Authorization': 'Basic ' + b64utf8(s.user + ':' + s.pass)
      },
      body: JSON.stringify({ app_id: item.id })
    }).then(async (r) => {
      const data = await r.json().catch(() => ({}));
      if (!r.ok || !data.initData) throw new Error(data.error || 'initdata_failed');
      initDataCache.set(key, { value: data.initData, at: Date.now() });
      return data.initData;
    }).catch(() => {
      const cur = initDataCache.get(key);
      if (cur && cur.pending === p) initDataCache.delete(key);
      return '';
    });
    initDataCache.set(key, { pending: p, at: 0 });
    return p;
  }

  function postToMiniAppFrame(ctx, type, payload) {
    const frame = $('#miniapp-frame');
    if (!frame || !frame.contentWindow) return;
    const target = ctx.origin && ctx.origin !== 'null' ? ctx.origin : '*';
    try {
      frame.contentWindow.postMessage({ source: 'hydra-web', type, payload: payload || {} }, target);
    } catch (_) {}
  }

  function sendMiniAppConfig(ctx, extra) {
    const s = currentSession();
    const payload = Object.assign({
      userId: s ? userJid(s.user) : '',
      chatId: state.chatId || null,
      permissions: (ctx.item && ctx.item.permissions) || [],
      theme: miniAppThemeParams(),
      widgetData: readMiniAppWidget(ctx),
      vpnStatus: false,
      installed: true
    }, extra || {});
    postToMiniAppFrame(ctx, extra && extra.initData ? 'hydra:update' : 'hydra:init', payload);
  }

  async function handleMiniAppMessage(event) {
    const ctx = miniAppCtx;
    const frame = $('#miniapp-frame');
    if (!ctx || !frame || event.source !== frame.contentWindow) return;
    if (!/^(https:\/\/([a-z0-9-]+\.)*(hydrachat\.online|h2onetwork\.pro)|http:\/\/(localhost|127\.0\.0\.1)(:\d+)?)$/i.test(event.origin || '')) return;
    const data = event.data;
    if (!data || typeof data !== 'object' || data.source !== 'hydra-miniapp') return;
    ctx.origin = event.origin;
    const payload = data.payload || {};
    if (data.type === 'hydra:ready') {
      if (payload.appId) ctx.appId = String(payload.appId);
      sendMiniAppConfig(ctx);
      const item = ctx.item;
      signedInitDataFor(item).then((initData) => {
        if (!initData || miniAppCtx !== ctx) return;
        sendMiniAppConfig(ctx, { initData });
      });
      return;
    }
    if (data.type === 'hydra:widget') {
      const raw = payload.data === undefined || payload.data === null ? '' : String(payload.data);
      const keys = [ctx.item && ctx.item.id, payload.appId || ctx.appId].filter(Boolean);
      for (const k of keys) {
        try { localStorage.setItem(miniAppWidgetKey(k), raw); } catch (_) {}
      }
      renderWidgets();
      return;
    }
    if (data.type === 'hydra:add-widget') {
      try { localStorage.setItem('hydra-widget-installed:' + ctx.item.id, '1'); } catch (_) {}
      toast('Виджет добавлен');
      renderWidgets();
      return;
    }
    if (data.type === 'hydra:close') { closeMiniApp(); return; }
    if (data.type === 'hydra:open-link') {
      const href = String(payload.url || '');
      if (/^https?:\/\//i.test(href)) {
        try { window.open(href, '_blank', 'noopener,noreferrer'); } catch (_) {}
      }
      return;
    }
    if (data.type === 'hydra:rate' || data.type === 'hydra:review') {
      const item = ctx.item;
      signedInitDataFor(item).then(async (initData) => {
        if (!initData) return;
        const endpoint = data.type === 'hydra:rate' ? 'rating' : 'review';
        const body = data.type === 'hydra:rate' ? { initData, score: payload.score } : { initData, text: payload.text };
        try {
          const r = await fetch('/api/public/miniapps/' + encodeURIComponent(item.id) + '/' + endpoint, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json', 'Accept': 'application/json' },
            body: JSON.stringify(body)
          });
          if (r.ok) toast(data.type === 'hydra:rate' ? 'Оценка сохранена' : 'Отзыв отправлен');
        } catch (_) {}
      });
      return;
    }
    if (data.type === 'hydra:send-message') {
      const text = String(payload.text || '').trim();
      if (!text || !state.chatId || xmpp.status !== 'online') return;
      const targetPeer = state.chatId;
      const localId = uid('msg');
      const localTs = Date.now();
      addMessage(targetPeer, { id: localId, fromSelf: true, body: text, rawBody: text, ts: localTs, status: 0 });
      if (!(await ensureCanMessage(targetPeer))) { removeMessage(targetPeer, localId); return; }
      try {
        await xmpp.sendChatMessage(targetPeer, text, { id: localId });
      } catch (_) {
        setMessageStatus(targetPeer, localId, -1);
      }
      return;
    }
  }

  function openMiniApp(id) {
    const item = catalog.find((x) => x.id === id);
    if (!item) return;
    const target = resolveMiniAppUrl(item);
    $('#miniapp-title').textContent = item.title || item.name || 'Мини-приложение';
    $('#miniapp-sub').textContent = target.external ? target.display : (item.desc || target.display);
    const openNew = $('#miniapp-open-new');
    if (openNew) {
      openNew.hidden = !target.external;
      openNew.dataset.url = target.external ? target.url : '';
    }
    miniAppCtx = { item, origin: new URL(target.url, location.origin).origin, appId: '' };
    const frame = $('#miniapp-frame');
    frame.src = target.url;
    $('#miniapp-sheet').hidden = false;
  }
  function closeMiniApp() {
    miniAppCtx = null;
    $('#miniapp-sheet').hidden = true;
    const frame = $('#miniapp-frame');
    frame.src = 'about:blank';
  }

  // ---------- Вложения ----------
  async function uploadFile(file, name) {
    // /upload принимает сырое тело запроса (application/octet-stream), а не multipart:
    // multipart-обёртка сохранялась в файл и ломала расшифровку вложений.
    const r = await fetch('/upload', {
      method: 'POST',
      headers: { 'Content-Type': 'application/octet-stream' },
      body: file
    });
    // /upload исторически отвечает text/plain со ссылкой, но поддерживает и JSON.
    const ct = String(r.headers.get('content-type') || '').toLowerCase();
    let data = {};
    if (ct.includes('json')) {
      data = await r.json().catch(() => ({}));
    } else {
      const text = (await r.text().catch(() => '')).trim();
      if (/^https?:\/\/\S+$/i.test(text)) data = { ok: true, url: text };
      else {
        try { data = JSON.parse(text); } catch (_) {}
      }
    }
    const url = data.url || data.file || data.link || '';
    if (!r.ok || !url) throw new Error(data.error || 'upload_failed');
    return { ok: true, url: String(url) };
  }

  function isImageUrl(url) {
    return /(\.(png|jpe?g|gif|webp|avif)(\?|#|$))/i.test(String(url||''));
  }

  async function handleAttachFile(file) {
    if (!file || !state.chatId) return;
    if (xmpp.status !== 'online') { toast('Нет подключения к серверу'); return; }
    const peer = state.chatId;
    if (!(await ensureCanMessage(peer))) return;
    const reply = state.replyTo ? { id: state.replyTo.id, preview: (state.replyTo.ref && messagePreviewText(state.replyTo.ref)) || state.replyTo.preview || '' } : null;
    toast('Загружаем файл...');
    try {
      const mime = file.type || 'application/octet-stream';
      const kind = mime.startsWith('image/') ? 'image' : (mime.startsWith('video/') ? 'video' : (mime.startsWith('audio/') ? 'audio' : 'file'));
      const rawBytes = new Uint8Array(await file.arrayBuffer());
      const payload = { v: 1, kind, url: '', mime, name: file.name || 'file' };
      let previewUrl = '';
      const canEncrypt = !!(window.crypto && crypto.subtle && crypto.getRandomValues);
      if (canEncrypt) {
        const keyBytes = crypto.getRandomValues(new Uint8Array(32));
        const iv = crypto.getRandomValues(new Uint8Array(12));
        const cryptoKey = await crypto.subtle.importKey('raw', keyBytes, { name: 'AES-GCM' }, false, ['encrypt']);
        const cipher = new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv, tagLength: 128 }, cryptoKey, rawBytes));
        const wire = new Uint8Array(iv.length + cipher.length);
        wire.set(iv, 0);
        wire.set(cipher, iv.length);
        const res = await uploadFile(new Blob([wire], { type: 'application/octet-stream' }), file.name || 'file');
        payload.url = res.url;
        payload.key = bytesToB64(keyBytes);
        if (reply) { payload.reply = reply.id; payload.replyPreview = reply.preview; }
        previewUrl = URL.createObjectURL(new Blob([rawBytes], { type: mime }));
      } else {
        const res = await uploadFile(new Blob([rawBytes], { type: mime }), file.name || 'file');
        payload.url = res.url;
        if (reply) { payload.reply = reply.id; payload.replyPreview = reply.preview; }
      }
      const body = 'HGMEDIA1:' + JSON.stringify(payload);
      const opts = {};
      if (reply) { opts.replyToId = reply.id; opts.replyPreview = reply.preview; }
      const meta = await xmpp.sendChatMessage(peer, body, opts);
      const media = parseMediaBody(body);
      if (previewUrl && payload.key) cacheDecryptedMedia({ url: payload.url, key: payload.key }, previewUrl);
      addMessage(peer, {
        id: meta.id, fromSelf: true, body: (media && media.caption) || mediaLabel(media), rawBody: body,
        ts: meta.ts, media, replyToId: reply ? reply.id : '', replyPreview: reply ? reply.preview : ''
      });
      clearComposerContext(true);
      toast('Файл отправлен');
    } catch (e) {
      console.warn('attach failed', e);
      toast('Не удалось загрузить файл');
    }
  }

  // ---------- События DOM ----------
  // ---------- Фото профиля: выбор файла, кроп в круге, GIF, история ----------
  let avatarCropState = null;
  let avatarGalleryItems = [];
  let avatarGalleryIndex = 0;

  function openAvatarPicker() {
    if (xmpp.status !== 'online') { toast('Нет подключения к серверу'); return; }
    const input = $('#avatar-file-input');
    if (input) { input.value = ''; input.click(); }
  }

  async function handleAvatarFile(file) {
    if (!file) return;
    if (!/^image\//i.test(file.type || '')) { toast('Выберите изображение'); return; }
    if (file.size > 12 * 1024 * 1024) { toast('Файл слишком большой'); return; }
    try {
      const bytes = new Uint8Array(await file.arrayBuffer());
      if (isGifBytes(bytes)) {
        if (bytes.length > 4 * 1024 * 1024) { toast('GIF-аватар слишком большой (до 4 МБ)'); return; }
        await publishOwnAvatar(bytes, 'image/gif');
        return;
      }
      const url = URL.createObjectURL(file);
      const img = new Image();
      img.onload = () => openAvatarCrop(img, url);
      img.onerror = () => { URL.revokeObjectURL(url); toast('Не удалось открыть изображение'); };
      img.src = url;
    } catch (_) { toast('Не удалось прочитать файл'); }
  }

  function openAvatarCrop(img, objectUrl) {
    const canvas = $('#avatar-crop-canvas');
    const zoomInput = $('#avatar-crop-zoom');
    if (!canvas) { URL.revokeObjectURL(objectUrl); return; }
    const size = canvas.width;
    const state = { img, url: objectUrl, zoom: 1, ox: 0, oy: 0, dragging: false, lx: 0, ly: 0 };
    avatarCropState = state;
    if (zoomInput) zoomInput.value = '1';
    $('#avatar-crop-sheet').hidden = false;
    const ctx = canvas.getContext('2d');
    const baseScale = () => Math.max(size / Math.max(1, img.naturalWidth), size / Math.max(1, img.naturalHeight));
    const clampOffset = () => {
      const s = baseScale() * state.zoom;
      const dw = img.naturalWidth * s, dh = img.naturalHeight * s;
      const maxX = Math.max(0, (dw - size) / 2), maxY = Math.max(0, (dh - size) / 2);
      state.ox = Math.max(-maxX, Math.min(maxX, state.ox));
      state.oy = Math.max(-maxY, Math.min(maxY, state.oy));
    };
    state.draw = () => {
      clampOffset();
      const s = baseScale() * state.zoom;
      const dw = img.naturalWidth * s, dh = img.naturalHeight * s;
      const dx = size / 2 - dw / 2 + state.ox;
      const dy = size / 2 - dh / 2 + state.oy;
      ctx.clearRect(0, 0, size, size);
      ctx.fillStyle = '#000';
      ctx.fillRect(0, 0, size, size);
      ctx.drawImage(img, dx, dy, dw, dh);
      // Затемняем всё вне круга — ровно та область, которая попадёт в аватар.
      ctx.save();
      ctx.beginPath();
      ctx.rect(0, 0, size, size);
      const r = size / 2 - 8;
      ctx.arc(size / 2, size / 2, r, 0, Math.PI * 2, true);
      ctx.fillStyle = 'rgba(0,0,0,0.58)';
      ctx.fill('evenodd');
      ctx.restore();
      ctx.beginPath();
      ctx.arc(size / 2, size / 2, r, 0, Math.PI * 2);
      ctx.lineWidth = 6;
      ctx.strokeStyle = '#fff';
      ctx.stroke();
    };
    state.draw();
  }

  function closeAvatarCrop() {
    const sheet = $('#avatar-crop-sheet');
    if (sheet) sheet.hidden = true;
    if (avatarCropState && avatarCropState.url) {
      try { URL.revokeObjectURL(avatarCropState.url); } catch (_) {}
    }
    avatarCropState = null;
  }

  async function confirmAvatarCrop() {
    const state = avatarCropState;
    const canvas = $('#avatar-crop-canvas');
    if (!state || !canvas) return;
    const img = state.img;
    const size = canvas.width;
    const base = Math.max(size / Math.max(1, img.naturalWidth), size / Math.max(1, img.naturalHeight));
    const scale = base * state.zoom;
    const dispW = img.naturalWidth * scale, dispH = img.naturalHeight * scale;
    const dx = size / 2 - dispW / 2 + state.ox;
    const dy = size / 2 - dispH / 2 + state.oy;
    const sx = (0 - dx) / scale;
    const sy = (0 - dy) / scale;
    const sw = size / scale;
    const sh = size / scale;
    const out = document.createElement('canvas');
    out.width = 512; out.height = 512;
    const octx = out.getContext('2d');
    octx.fillStyle = '#fff';
    octx.fillRect(0, 0, 512, 512);
    octx.drawImage(img, sx, sy, sw, sh, 0, 0, 512, 512);
    closeAvatarCrop();
    const blob = await new Promise((resolve) => out.toBlob(resolve, 'image/jpeg', 0.9));
    if (!blob) { toast('Не удалось подготовить фото'); return; }
    const bytes = new Uint8Array(await blob.arrayBuffer());
    await publishOwnAvatar(bytes, 'image/jpeg');
  }

  async function publishOwnAvatar(bytes, mime) {
    if (xmpp.status !== 'online') { toast('Нет подключения к серверу'); return; }
    try {
      await xmpp.publishAvatarPhoto(bytes, mime);
      setAvatarCache(myJid(), bytes, isGifBytes(bytes) ? 'image/gif' : (mime || 'image/jpeg'));
      recordOwnAvatarHistory(bytes, isGifBytes(bytes) ? 'image/gif' : (mime || 'image/jpeg'));
      renderProfile();
      try { renderChats(); if (state.chatId) renderMessages(); } catch (_) {}
      toast(isGifBytes(bytes) ? 'GIF-аватар установлен' : 'Фото профиля обновлено');
    } catch (_) {
      toast('Не удалось сохранить фото профиля');
    }
  }

  async function removeOwnAvatar() {
    if (xmpp.status !== 'online') { toast('Нет подключения к серверу'); return; }
    if (!window.confirm('Удалить фото профиля?')) return;
    try {
      await xmpp.removeAvatarPhoto();
      const j = bare(myJid());
      const old = avatarCache.get(j);
      if (old && old.url && old.url.startsWith('blob:')) { try { URL.revokeObjectURL(old.url); } catch (_) {} }
      avatarCache.delete(j);
      renderProfile();
      try { renderChats(); if (state.chatId) renderMessages(); } catch (_) {}
      toast('Фото профиля удалено');
    } catch (_) { toast('Не удалось удалить фото'); }
  }

  function renderAvatarGallery() {
    const items = avatarGalleryItems;
    const img = $('#avatar-gallery-img');
    if (!img || !items.length) return;
    avatarGalleryIndex = Math.max(0, Math.min(avatarGalleryIndex, items.length - 1));
    img.src = items[avatarGalleryIndex].url || items[avatarGalleryIndex];
    const counter = $('#avatar-gallery-counter');
    if (counter) counter.textContent = (avatarGalleryIndex + 1) + ' / ' + items.length;
    const prev = $('#avatar-gallery-prev'), next = $('#avatar-gallery-next');
    if (prev) prev.hidden = items.length <= 1;
    if (next) next.hidden = items.length <= 1;
  }

  function openAvatarGallery() {
    const items = loadAvatarHistory().slice();
    const own = avatarCache.get(bare(myJid()));
    if (own) {
      const url = own.dataUrl || own.url;
      if (url && !items.some((x) => (x.url || x) === url)) items.unshift({ url, ts: Date.now(), mime: own.mime });
    }
    if (!items.length) { toast('Вы ещё не меняли аватар'); return; }
    avatarGalleryItems = items;
    avatarGalleryIndex = 0;
    const title = $('#avatar-gallery-title');
    if (title) title.textContent = 'История аватаров';
    const modal = $('#avatar-gallery');
    if (modal) modal.hidden = false;
    renderAvatarGallery();
  }

  function closeAvatarGallery() {
    const modal = $('#avatar-gallery');
    if (modal) modal.hidden = true;
  }

  function bindEvents() {
    // Аватары: выбор/кроп/история/удаление
    const avatarFileInput = $('#avatar-file-input');
    const openPicker = () => openAvatarPicker();
    const profileAvatar = $('#profile-avatar');
    if (profileAvatar) {
      profileAvatar.addEventListener('click', openPicker);
      profileAvatar.addEventListener('keydown', (e) => {
        if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); openPicker(); }
      });
    }
    const avatarUploadBtn = $('#avatar-upload-btn');
    if (avatarUploadBtn) avatarUploadBtn.addEventListener('click', openPicker);
    if (avatarFileInput) avatarFileInput.addEventListener('change', (e) => {
      const f = e.target.files && e.target.files[0];
      if (f) handleAvatarFile(f);
    });
    const avatarHistoryBtn = $('#avatar-history-btn');
    if (avatarHistoryBtn) avatarHistoryBtn.addEventListener('click', openAvatarGallery);
    const avatarRemoveBtn = $('#avatar-remove-btn');
    if (avatarRemoveBtn) avatarRemoveBtn.addEventListener('click', removeOwnAvatar);
    const cropCanvas = $('#avatar-crop-canvas');
    if (cropCanvas) {
      const canvasPoint = (e) => {
        const r = cropCanvas.getBoundingClientRect();
        return {
          x: (e.clientX - r.left) * cropCanvas.width / Math.max(1, r.width),
          y: (e.clientY - r.top) * cropCanvas.height / Math.max(1, r.height)
        };
      };
      cropCanvas.addEventListener('pointerdown', (e) => {
        if (!avatarCropState) return;
        e.preventDefault();
        try { cropCanvas.setPointerCapture(e.pointerId); } catch (_) {}
        const p = canvasPoint(e);
        avatarCropState.dragging = true;
        avatarCropState.lx = p.x; avatarCropState.ly = p.y;
      });
      cropCanvas.addEventListener('pointermove', (e) => {
        if (!avatarCropState || !avatarCropState.dragging) return;
        const p = canvasPoint(e);
        avatarCropState.ox += p.x - avatarCropState.lx;
        avatarCropState.oy += p.y - avatarCropState.ly;
        avatarCropState.lx = p.x; avatarCropState.ly = p.y;
        avatarCropState.draw();
      });
      const endDrag = () => { if (avatarCropState) avatarCropState.dragging = false; };
      cropCanvas.addEventListener('pointerup', endDrag);
      cropCanvas.addEventListener('pointercancel', endDrag);
    }
    const zoomInput = $('#avatar-crop-zoom');
    if (zoomInput) zoomInput.addEventListener('input', () => {
      if (!avatarCropState) return;
      const v = parseFloat(zoomInput.value);
      avatarCropState.zoom = Number.isFinite(v) ? Math.max(1, Math.min(3, v)) : 1;
      avatarCropState.draw();
    });
    const cropDone = $('#avatar-crop-done');
    if (cropDone) cropDone.addEventListener('click', () => { confirmAvatarCrop(); });
    const cropCancel = $('#avatar-crop-cancel');
    if (cropCancel) cropCancel.addEventListener('click', closeAvatarCrop);
    const cropSheet = $('#avatar-crop-sheet');
    if (cropSheet) cropSheet.addEventListener('click', (e) => { if (e.target === cropSheet) closeAvatarCrop(); });
    const galleryClose = $('#avatar-gallery-close');
    if (galleryClose) galleryClose.addEventListener('click', closeAvatarGallery);
    const galleryPrev = $('#avatar-gallery-prev');
    if (galleryPrev) galleryPrev.addEventListener('click', () => {
      if (!avatarGalleryItems.length) return;
      avatarGalleryIndex = (avatarGalleryIndex - 1 + avatarGalleryItems.length) % avatarGalleryItems.length;
      renderAvatarGallery();
    });
    const galleryNext = $('#avatar-gallery-next');
    if (galleryNext) galleryNext.addEventListener('click', () => {
      if (!avatarGalleryItems.length) return;
      avatarGalleryIndex = (avatarGalleryIndex + 1) % avatarGalleryItems.length;
      renderAvatarGallery();
    });
    const galleryModal = $('#avatar-gallery');
    if (galleryModal) galleryModal.addEventListener('click', (e) => {
      if (e.target === galleryModal) closeAvatarGallery();
    });
    document.addEventListener('keydown', (e) => {
      if (galleryModal && !galleryModal.hidden) {
        if (e.key === 'Escape') closeAvatarGallery();
        else if (e.key === 'ArrowLeft' && galleryPrev) galleryPrev.click();
        else if (e.key === 'ArrowRight' && galleryNext) galleryNext.click();
      } else if (cropSheet && !cropSheet.hidden && e.key === 'Escape') {
        closeAvatarCrop();
      }
    });

    // Табы auth
    $('#auth-tabs').addEventListener('click', (e) => {
      const btn = e.target.closest('[data-auth-tab]');
      if (btn) setAuthMode(btn.dataset.authTab);
    });
    $('#captcha-refresh').addEventListener('click', loadCaptcha);

    $('#login-form').addEventListener('submit', async (e) => {
      e.preventDefault();
      if (state.busy) return;
      if (state.authMode === 'register') await doRegister();
      else await doLogin();
    });

    // Навигация
    $$('[data-tab]').forEach((btn) => btn.addEventListener('click', () => { setTab(btn.dataset.tab); if (btn.dataset.tab === 'catalog') loadCatalog(); }));
    const refreshBtn = $('#refresh-btn');
    if (refreshBtn) refreshBtn.addEventListener('click', async () => {
      if (xmpp.status !== 'online') {
        const s = currentSession();
        if (s) { toast('Переподключаемся...'); xmpp.connect({ jid: userJid(s.user), password: s.pass }).catch((e) => toast(e.message || 'Ошибка')); }
        return;
      }
      toast('Обновляем...');
      try { await xmpp.fetchRoster(); } catch (_) {}
      try { await xmpp.fetchMam(); } catch (_) {}
      renderChats();
      if (state.chatId) renderMessages();
    });

    // Чаты
    $('#chats-search').addEventListener('input', (e) => { state.search = e.target.value; renderChats(); });
    const friendRequestsEl = $('#friend-requests');
    if (friendRequestsEl) friendRequestsEl.addEventListener('click', (e) => {
      const accept = e.target.closest('[data-accept-request]');
      if (accept) { acceptFriend(accept.dataset.acceptRequest); toast('Заявка принята'); return; }
      const decline = e.target.closest('[data-decline-request]');
      if (decline) { declineFriend(decline.dataset.declineRequest); toast('Заявка отклонена'); return; }
      const showAll = e.target.closest('[data-show-requests]');
      if (showAll) { friendRequestsExpanded = true; renderFriendRequests(); return; }
      const acceptAll = e.target.closest('[data-accept-all-requests]');
      if (acceptAll) {
        const all = Array.from(incomingRequests);
        all.forEach((jid) => acceptFriend(jid));
        friendRequestsExpanded = false;
        toast('Заявки приняты');
      }
    });
    $$('#chats-filters .chip').forEach((chip) => chip.addEventListener('click', () => { state.filter = chip.dataset.filter; renderChats(); }));
    $('#chat-list').addEventListener('click', (e) => {
      const row = e.target.closest('[data-chat]');
      if (row) openChat(row.dataset.chat);
    });
    $('#widgets-row').addEventListener('click', (e) => {
      if (Date.now() < widgetSuppressClickUntil) return;
      const rm = e.target.closest('[data-widget-remove]');
      if (rm) {
        try { localStorage.removeItem(rm.dataset.widgetRemove); } catch (_) {}
        renderWidgets();
        return;
      }
      const mv = e.target.closest('[data-widget-move]');
      if (mv) {
        moveWidget(mv.dataset.widgetKey, Number(mv.dataset.widgetMove) || 0);
        return;
      }
      const edit = e.target.closest('[data-widget-edit]');
      if (edit) {
        widgetEditMode = true;
        renderWidgets();
        toast('Стрелки ‹ › меняют порядок виджетов. Нажмите вне виджетов, чтобы выйти.');
        return;
      }
      if (widgetEditMode) return;
      const card = e.target.closest('[data-widget-open]');
      if (card) openMiniApp(card.dataset.widgetOpen);
    });
    $('#widgets-row').addEventListener('keydown', (e) => {
      if (e.key !== 'Enter' && e.key !== ' ') return;
      if (widgetEditMode) return;
      const card = e.target.closest('[data-widget-open]');
      if (card) { e.preventDefault(); openMiniApp(card.dataset.widgetOpen); }
    });
    $('#widgets-row').addEventListener('contextmenu', (e) => {
      if (e.target.closest && e.target.closest('.widget-card')) e.preventDefault();
    });
    $('#widgets-row').addEventListener('pointerdown', (e) => {
      if (e.pointerType === 'mouse' && e.button !== 0) return;
      if (e.target.closest('[data-widget-remove]') || e.target.closest('[data-widget-move]') || e.target.closest('[data-widget-edit]')) return;
      const card = e.target.closest('.widget-card');
      if (!card) return;
      const startX = e.clientX, startY = e.clientY, pointerId = e.pointerId;
      clearTimeout(widgetLongPressTimer);
      widgetLongPressTimer = setTimeout(() => {
        widgetLongPressTimer = null;
        widgetEditMode = true;
        widgetSuppressClickUntil = Date.now() + 600;
        renderWidgets();
        toast('Стрелки ‹ › меняют порядок виджетов. Нажмите вне виджетов, чтобы выйти.');
      }, 450);
      const clear = () => {
        clearTimeout(widgetLongPressTimer);
        widgetLongPressTimer = null;
        window.removeEventListener('pointerup', onUp);
        window.removeEventListener('pointercancel', onUp);
        window.removeEventListener('pointermove', onMove);
      };
      const onUp = () => clear();
      const onMove = (ev) => {
        if (ev.pointerId !== pointerId) return;
        if (Math.hypot(ev.clientX - startX, ev.clientY - startY) > 18) clear();
      };
      window.addEventListener('pointerup', onUp, { once: true });
      window.addEventListener('pointercancel', onUp, { once: true });
      window.addEventListener('pointermove', onMove);
    });
    document.addEventListener('pointerdown', (e) => {
      if (!widgetEditMode) return;
      if (e.target.closest && e.target.closest('#widgets-row')) return;
      exitWidgetEditMode();
    }, true);

    // Приватность сообщений (настройки)
    const msgPrivacyEl = $('#msg-privacy-segmented');
    if (msgPrivacyEl) msgPrivacyEl.addEventListener('click', async (e) => {
      const btn = e.target.closest('[data-msg-privacy]');
      if (!btn) return;
      const value = btn.dataset.msgPrivacy === 'friends' ? 'friends' : 'all';
      const prev = state.msgPrivacy;
      if (value === prev) return;
      state.msgPrivacy = value;
      renderMsgPrivacy();
      if (xmpp.status !== 'online') {
        state.msgPrivacy = prev; renderMsgPrivacy();
        toast('Нет подключения к серверу');
        return;
      }
      try {
        await xmpp.setOwnMessagePrivacy(value);
        toast(value === 'friends' ? 'Писать смогут только друзья' : 'Писать могут все');
      } catch (_) {
        state.msgPrivacy = prev;
        renderMsgPrivacy();
        toast('Не удалось сохранить настройку');
      }
    });

    // Каталог
    $('#catalog-search').addEventListener('input', (e) => { state.catalogSearch = e.target.value; renderCatalog(); });
    $$('#catalog-filters .chip').forEach((chip) => chip.addEventListener('click', () => { state.catalogFilter = chip.dataset.cfilter; renderCatalog(); }));
    $('#catalog-list').addEventListener('click', (e) => {
      const userBtn = e.target.closest('[data-open-user]');
      if (userBtn) { openChatByUser(userBtn.dataset.openUser); return; }
      const appBtn = e.target.closest('[data-open-miniapp]');
      if (appBtn) openMiniApp(appBtn.dataset.openMiniapp);
    });
    // Клавиатура: открыть карточку каталога по Enter/Space.
    $('#catalog-list').addEventListener('keydown', (e) => {
      if (e.key !== 'Enter' && e.key !== ' ') return;
      const card = e.target.closest('[data-open-user],[data-open-miniapp]');
      if (!card) return;
      e.preventDefault();
      if (card.dataset.openUser) openChatByUser(card.dataset.openUser);
      else if (card.dataset.openMiniapp) openMiniApp(card.dataset.openMiniapp);
    });

    // Возврат к чату: подтверждаем прочтение последнего входящего.
    window.addEventListener('focus', () => { if (state.chatId) sendDisplayedForChat(state.chatId); });
    document.addEventListener('visibilitychange', () => {
      if (!document.hidden && state.chatId) sendDisplayedForChat(state.chatId);
    });

    // Чат
    $('#chat-back').addEventListener('click', () => {
      state.chatId = null;
      state.replyTo = null;
      state.editing = null;
      updateComposerBar();
      setTab('chats');
    });
    $('#composer').addEventListener('submit', async (e) => {
      e.preventDefault();
      const input = $('#message-input');
      const text = input.value.trim();
      if (!text || !state.chatId) return;
      if (xmpp.status !== 'online') { toast('Нет подключения к серверу'); return; }
      const peer = state.chatId;
      try {
        if (state.editing) {
          const target = findMessage(peer, state.editing.id);
          if (!target || !target.fromSelf || target.deleted || target.media) { toast('Это сообщение нельзя изменить'); clearComposerContext(false); return; }
          await xmpp.sendControl(peer, 'HGEDIT1:' + JSON.stringify({ id: target.id, text }));
          target.body = text;
          target.edited = true;
          const curChat = chats.get(peer);
          if (curChat) { curChat.preview = 'Вы: ' + messagePreviewText(target).slice(0, 120); }
          clearComposerContext(true);
          renderChats();
          renderMessages();
          return;
        }
        const opts = {};
        let replyRef = null;
        if (state.replyTo) {
          opts.replyToId = state.replyTo.id;
          opts.replyPreview = (state.replyTo.ref && messagePreviewText(state.replyTo.ref)) || state.replyTo.preview || '';
          replyRef = { id: state.replyTo.id, ref: state.replyTo.ref };
          opts.replyRef = replyRef;
        }
        // Optimistic local echo: the bubble and its "sent" tick appear immediately,
        // before the privacy IQ and encryption/send can wait for the network.
        const localId = uid('msg');
        const localTs = Date.now();
        opts.id = localId;
        const replySnapshot = state.replyTo;
        addMessage(peer, {
          id: localId, fromSelf: true, body: text, rawBody: text, ts: localTs,
          replyToId: opts.replyToId || '', replyPreview: opts.replyPreview || '', status: 0
        });
        state.replyTo = null;
        updateComposerBar();
        input.value = '';
        setComposerState();
        if (!(await ensureCanMessage(peer))) {
          removeMessage(peer, localId);
          if (!input.value.trim()) {
            input.value = text;
            state.replyTo = replySnapshot;
            updateComposerBar();
            setComposerState();
          }
          return;
        }
        try {
          await xmpp.sendChatMessage(peer, text, opts);
        } catch (err) {
          setMessageStatus(peer, localId, -1);
          toast((err && err.message) ? err.message : 'Не удалось отправить сообщение');
        }
      } catch (err) {
        toast('Не удалось отправить сообщение');
      }
    });
    $('#message-input').addEventListener('input', setComposerState);
    $('#reply-cancel').addEventListener('click', () => {
      if (state.editing) clearComposerContext(true);
      else { state.replyTo = null; updateComposerBar(); }
    });
    $('#messages').addEventListener('click', (e) => {
      const more = e.target.closest('[data-msg-more]');
      if (more) { openMessageActions(more.dataset.msgMore); return; }
      const bot = e.target.closest('[data-bot-msg]');
      if (bot) { handleBotButton(bot); return; }
      const jump = e.target.closest('[data-reply-jump]');
      if (jump) { jumpToMessage(jump.dataset.replyJump); return; }
      const media = e.target.closest('[data-media-msg]');
      if (media) { openMediaElement(media); return; }
      const pill = e.target.closest('[data-reaction-pill]');
      if (pill) { toggleReaction(pill.dataset.reactionMsg, pill.dataset.reactionPill); return; }
    });

    // Действия с сообщением
    $('#reaction-row').addEventListener('click', (e) => {
      const btn = e.target.closest('[data-reaction]');
      if (!btn || !state.actionMsgId) return;
      toggleReaction(state.actionMsgId, btn.dataset.reaction);
      closeMessageActions();
    });
    $('#msg-action-reply').addEventListener('click', () => {
      const m = findMessage(state.chatId, state.actionMsgId);
      if (!m) return;
      state.editing = null;
      state.replyTo = { id: m.id, ref: m, preview: messagePreviewText(m) };
      updateComposerBar();
      closeMessageActions();
      const input = $('#message-input'); input.focus();
    });
    $('#msg-action-copy').addEventListener('click', () => {
      const m = findMessage(state.chatId, state.actionMsgId);
      if (m) copyTextToClipboard(m.media ? (m.media.caption || m.body || '') : (m.body || ''));
      closeMessageActions();
    });
    $('#msg-action-edit').addEventListener('click', () => {
      const m = findMessage(state.chatId, state.actionMsgId);
      if (!m || !m.fromSelf || m.media) return;
      state.replyTo = null;
      state.editing = { id: m.id };
      const input = $('#message-input');
      input.value = m.body || '';
      updateComposerBar();
      setComposerState();
      closeMessageActions();
      input.focus();
    });
    $('#msg-action-delete').addEventListener('click', () => {
      if (state.actionMsgId) deleteMessageForAll(state.actionMsgId);
    });
    $('#msg-action-cancel').addEventListener('click', closeMessageActions);
    $('#msg-action-sheet').addEventListener('click', (e) => { if (e.target.id === 'msg-action-sheet') closeMessageActions(); });

    // Новый чат
    $('#new-chat-btn').addEventListener('click', openNewChatSheet);
    $('#new-chat-cancel').addEventListener('click', closeNewChatSheet);
    $('#new-chat-sheet').addEventListener('click', (e) => { if (e.target.id === 'new-chat-sheet') closeNewChatSheet(); });
    $('#new-chat-tabs').addEventListener('click', (e) => {
      const btn = e.target.closest('[data-newchat-mode]');
      if (btn) setNewChatMode(btn.dataset.newchatMode);
    });
    $('#new-chat-form').addEventListener('submit', async (e) => {
      e.preventDefault();
      $('#new-chat-error').textContent = '';
      if (state.newChatMode === 'direct') {
        const user = normalizeUser($('#new-chat-user').value);
        if (!user) { $('#new-chat-error').textContent = 'Введите имя пользователя.'; return; }
        if (!/^[a-z0-9_]{1,60}$/.test(user)) { $('#new-chat-error').textContent = 'Некорректное имя пользователя.'; return; }
        closeNewChatSheet();
        openChatByUser(user);
        return;
      }
      const title = $('#new-chat-title-input').value.trim();
      const username = $('#new-chat-username').value.trim();
      if (!title) { $('#new-chat-error').textContent = 'Введите название.'; return; }
      if (xmpp.status !== 'online') { $('#new-chat-error').textContent = 'Нет подключения к серверу.'; return; }
      if (username) {
        const norm = transliterateRu(username).toLowerCase().replace(/[^a-z0-9_]/g, '');
        if (norm.replace(/_(group|channel)$/, '').length < 2) { $('#new-chat-error').textContent = 'Адрес: латиница/цифры/_, минимум 2 символа.'; return; }
      }
      const submit = $('#new-chat-submit');
      if (submit.disabled) return;
      const oldText = submit.textContent;
      submit.disabled = true;
      submit.textContent = 'Создаём...';
      try {
        const roomJid = await xmpp.createRoom(title, state.newChatMode === 'group', username || null);
        rosterNames.set(roomJid, title);
        ensureChat(roomJid, { type: 'group', name: title });
        closeNewChatSheet();
        openChat(roomJid);
      } catch (err) {
        let msg = String((err && err.message) || 'Не удалось создать комнату');
        if (/conflict/i.test(msg)) msg = 'Комната с таким адресом уже существует.';
        else if (/not-acceptable|bad-request/i.test(msg)) msg = 'Некорректные параметры комнаты.';
        else if (/timeout|таймаут/i.test(msg)) msg = 'Сервер не ответил. Попробуйте ещё раз.';
        $('#new-chat-error').textContent = msg;
      } finally {
        submit.disabled = false;
        submit.textContent = oldText;
      }
    });

    // Вложения
    $('#attach-btn').addEventListener('click', () => $('#file-input').click());
    $('#file-input').addEventListener('change', async (e) => {
      const f = e.target.files && e.target.files[0];
      e.target.value = '';
      if (f) await handleAttachFile(f);
    });

    // Мини-приложение
    $('#miniapp-close').addEventListener('click', closeMiniApp);
    $('#miniapp-open-new').addEventListener('click', (e) => {
      const url = e.currentTarget.dataset.url;
      if (url) window.open(url, '_blank', 'noopener,noreferrer');
    });
    $('#miniapp-sheet').addEventListener('click', (e) => { if (e.target.id === 'miniapp-sheet') closeMiniApp(); });
    window.addEventListener('message', handleMiniAppMessage);

    // Настройки
    $('#theme-segmented').addEventListener('click', (e) => {
      const btn = e.target.closest('[data-theme-choice]');
      if (!btn) return;
      state.theme = btn.dataset.themeChoice;
      localStorage.setItem(THEME_KEY, state.theme);
      applyTheme();
    });
    $('#logout-btn').addEventListener('click', logout);

    // Install
    $('#install-card-btn').addEventListener('click', () => {
      if (!isIOS && deferredPrompt) {
        deferredPrompt.prompt();
        deferredPrompt.userChoice.finally(() => { deferredPrompt = null; });
        return;
      }
      openInstallSheet(true);
    });
    $('#install-ok').addEventListener('click', async () => {
      if (!isIOS && deferredPrompt) {
        deferredPrompt.prompt();
        try { await deferredPrompt.userChoice; } catch (_) {}
        deferredPrompt = null;
        closeInstallSheet(true);
        return;
      }
      closeInstallSheet(true);
    });
    $('#install-later').addEventListener('click', () => closeInstallSheet(true));
    $('#install-sheet').addEventListener('click', (e) => { if (e.target.id === 'install-sheet') closeInstallSheet(true); });

    // Donate
    const donateSheet = $('#donate-sheet');
    const donateCard = $('#donate-card-btn');
    if (donateCard && donateSheet) {
      donateCard.addEventListener('click', () => { donateSheet.hidden = false; });
    }
    if (donateSheet) {
      donateSheet.addEventListener('click', (e) => {
        if (e.target.id === 'donate-sheet') {
          donateSheet.hidden = true;
          return;
        }
        const copyBtn = e.target.closest('[data-donate-copy]');
        if (!copyBtn) return;
        const addr = copyBtn.getAttribute('data-donate-copy') || '';
        if (!addr) return;
        copyTextToClipboard(addr, 'Адрес скопирован', true);
        copyBtn.classList.add('is-copied');
        clearTimeout(copyBtn._copyTimer);
        copyBtn._copyTimer = setTimeout(() => copyBtn.classList.remove('is-copied'), 1800);
      });
    }
    const donateCloseBtn = $('#donate-close-btn');
    if (donateCloseBtn && donateSheet) {
      donateCloseBtn.addEventListener('click', () => { donateSheet.hidden = true; });
    }

    const messagesEl = $('#messages');
    if (messagesEl) {
      messagesEl.addEventListener('scroll', () => {
        const near = messagesEl.scrollHeight - messagesEl.scrollTop - messagesEl.clientHeight < 140;
        messagesEl.dataset.stickBottom = near ? '1' : '0';
      }, { passive: true });
    }
    const msgInput = $('#message-input');
    if (msgInput) {
      msgInput.addEventListener('focus', () => {
        setTimeout(() => {
          updateAppHeight();
          const box = $('#messages');
          if (box && box.dataset.stickBottom === '1') box.scrollTop = box.scrollHeight;
        }, 260);
      });
    }
    if (window.visualViewport) {
      window.visualViewport.addEventListener('resize', updateAppHeight);
      window.visualViewport.addEventListener('scroll', updateAppHeight);
    }
    window.addEventListener('resize', updateAppHeight);
    window.addEventListener('orientationchange', () => setTimeout(updateAppHeight, 200));

    document.addEventListener('keydown', (e) => {
      if (e.key === 'Escape') {
        if (!$('#msg-action-sheet').hidden) closeMessageActions();
        if (!$('#install-sheet').hidden) closeInstallSheet(false);
        if (!$('#new-chat-sheet').hidden) closeNewChatSheet();
        if (!$('#miniapp-sheet').hidden) closeMiniApp();
      }
    });
  }

  function openNewChatSheet() {
    $('#new-chat-user').value = '';
    $('#new-chat-title-input').value = '';
    $('#new-chat-username').value = '';
    $('#new-chat-error').textContent = '';
    $('#new-chat-sheet').hidden = false;
    state.newChatMode = 'direct';
    setNewChatMode('direct');
  }
  function closeNewChatSheet() { $('#new-chat-sheet').hidden = true; }

  function openChatByUser(user) {
    const u = normalizeUser(user);
    if (!u) return;
    const jid = u.includes('@') ? bare(u) : userJid(u);
    ensureChat(jid, { type: isMucJid(jid) ? 'group' : 'direct', name: local(jid) });
    renderChats();
    openChat(jid);
  }

  // ---------- Тема ----------
  function applyTheme() {
    const root = document.documentElement;
    if (state.theme === 'system') root.removeAttribute('data-theme');
    else root.setAttribute('data-theme', state.theme);
    const dark = state.theme === 'dark' || (state.theme === 'system' && window.matchMedia('(prefers-color-scheme: dark)').matches);
    const meta = $('meta[name="theme-color"]');
    if (meta) meta.setAttribute('content', dark ? '#111111' : '#F7F7F8');
    $$('#theme-segmented button').forEach((btn) => {
      const active = btn.dataset.themeChoice === state.theme;
      btn.classList.toggle('is-active', active);
      btn.setAttribute('aria-checked', String(active));
    });
  }

  // ---------- Установка PWA / iOS ----------
  const ua = navigator.userAgent || '';
  const isIOS = /iPad|iPhone|iPod/.test(ua) || (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1);
  const isStandalone = window.navigator.standalone === true || window.matchMedia('(display-mode: standalone)').matches || window.matchMedia('(display-mode: fullscreen)').matches;
  const isIOSSafari = isIOS && /Safari\//.test(ua) && !/(CriOS|FxiOS|EdgiOS|OPiOS|YaBrowser|Yandex|GSA|Telegram|Instagram|FBAN|FBAV|Line\/|MicroMessenger)/i.test(ua);

  let deferredPrompt = null;
  window.addEventListener('beforeinstallprompt', (e) => { e.preventDefault(); deferredPrompt = e; });
  window.addEventListener('appinstalled', () => { deferredPrompt = null; toast('Hydra установлена'); });

  function setInstallSheetMode(mode) {
    const title = $('#install-title');
    const subtitle = $('#install-subtitle');
    const steps = $('#install-steps');
    const ok = $('#install-ok');
    steps.hidden = false;
    steps.innerHTML = '';
    if (mode === 'ios-safari') {
      title.textContent = 'Установить веб-версию для iOS';
      subtitle.textContent = 'Hydra работает как приложение: иконка на экране «Домой» и полноэкранный режим.';
      steps.innerHTML = `
        <li><span class="step-num">1</span><span class="step-text">Нажмите <b>«Поделиться»</b> <svg class="inline-icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M12 16V4"/><path d="m8 8 4-4 4 4"/><path d="M20 12v7a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2v-7"/></svg> в панели Safari</span></li>
        <li><span class="step-num">2</span><span class="step-text">Выберите <b>«На экран „Домой“»</b></span></li>
        <li><span class="step-num">3</span><span class="step-text">Нажмите <b>«Добавить»</b> — Hydra появится на домашнем экране</span></li>`;
      ok.textContent = 'Понятно';
    } else if (mode === 'ios-other') {
      title.textContent = 'Откройте сайт в Safari';
      subtitle.textContent = 'Установка на экран «Домой» на iPhone и iPad доступна только из Safari. Скопируйте адрес и откройте его в Safari.';
      steps.hidden = true;
      ok.textContent = 'Понятно';
    } else if (mode === 'chromium') {
      title.textContent = 'Установить Hydra';
      subtitle.textContent = 'Веб-версия установится как приложение: иконка на домашнем экране и отдельное окно.';
      steps.hidden = true;
      ok.textContent = 'Установить';
    } else {
      title.textContent = 'Установить Hydra';
      subtitle.textContent = 'Добавьте веб-версию на домашний экран или установите приложение через меню браузера.';
      steps.hidden = true;
      ok.textContent = 'Понятно';
    }
  }

  function openInstallSheet(manual = false) {
    if (isStandalone) { toast('Hydra уже установлена'); return; }
    let mode = 'other';
    if (isIOS) mode = isIOSSafari ? 'ios-safari' : 'ios-other';
    else if (deferredPrompt) mode = 'chromium';
    setInstallSheetMode(mode);
    const sheet = $('#install-sheet');
    sheet.hidden = false;
    sheet.dataset.manual = manual ? '1' : '0';
  }
  function closeInstallSheet(snooze = false) {
    $('#install-sheet').hidden = true;
    if (snooze) localStorage.setItem(INSTALL_SNOOZE_KEY, String(Date.now()));
  }
  function maybeShowInstallBanner() {
    if (isStandalone) return;
    const force = new URLSearchParams(location.search).get('install') === '1';
    if (!isIOS && !force) return;
    const snoozedAt = Number(localStorage.getItem(INSTALL_SNOOZE_KEY) || 0);
    if (!force && snoozedAt && Date.now() - snoozedAt < INSTALL_SNOOZE_MS) return;
    setTimeout(() => { if ($('#install-sheet').hidden) openInstallSheet(false); }, 700);
  }

  // Высота приложения следует за visualViewport (iOS/Android клавиатура),
  // чтобы поле ввода и список сообщений не уезжали под клавиатуру.
  function updateAppHeight() {
    const vv = window.visualViewport;
    const h = Math.max(240, Math.round((vv && vv.height) || window.innerHeight || document.documentElement.clientHeight || 0));
    if (h > 0) document.documentElement.style.setProperty('--app-height', h + 'px');
    if (state.chatId) {
      updateChatMessagesPadding();
      const box = $('#messages');
      if (box && box.dataset.stickBottom === '1') box.scrollTop = box.scrollHeight;
    }
  }

  // ---------- Init ----------
  async function init() {
    updateAppHeight();
    applyTheme();
    window.matchMedia('(prefers-color-scheme: dark)').addEventListener('change', applyTheme);
    bindEvents();
    renderProfile();
    renderCatalog();
    loadCatalog();
    $('#display-mode-value').textContent = isStandalone ? 'Установлено (PWA)' : 'Браузер';

    if (isIOS) {
      $('#install-card-sub').textContent = isStandalone
        ? 'Hydra уже установлена на экран «Домой»'
        : (isIOSSafari ? 'Safari → Поделиться → На экран «Домой»' : 'Откройте сайт в Safari, чтобы установить');
    }

    const session = currentSession();
    if (session && session.user && session.pass) {
      // показываем приложение сразу, подключаемся в фоне
      onSignedIn();
      setStatus('Подключение...', false);
      try {
        await xmpp.connect({ jid: userJid(session.user), password: session.pass });
        setStatus('Подключено', false);
        // После реального подключения догружаем аватары (в т.ч. свой
        // серверный/дефолтный) и перерисовываем профиль/список чатов.
        renderProfile();
        renderChats();
        if (state.chatId) renderMessages();
      } catch (e) {
        // Logout/disconnect rejects the in-flight connect on purpose; don't
        // paint an error status over the login screen in that case.
        if (xmpp.status !== 'offline') setStatus((e && e.message) || 'Ошибка подключения', true);
        // не выкидываем сессию автоматически, чтобы пользователь видел ошибку и мог выйти/повторить
      }
    } else {
      showScreen('login');
      $('#island').hidden = true;
      setAuthMode('login');
    }
  }

  // Service worker
  if ('serviceWorker' in navigator && (location.protocol === 'https:' || location.hostname === 'localhost' || location.hostname === '127.0.0.1')) {
    window.addEventListener('load', () => {
      navigator.serviceWorker.register('./sw.js').catch(() => {});
    });
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init);
  else init();
})();
