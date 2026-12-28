(function () {
  function block() {
    if (window.__HYDRA_GATE_BLOCKED__) return;
    window.__HYDRA_GATE_BLOCKED__ = true;
    document.documentElement.innerHTML = '<head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Откройте в Hydra</title></head><body style="margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:#111318;color:#fff;font-family:-apple-system,BlinkMacSystemFont,Segoe UI,Roboto,sans-serif;text-align:center;padding:24px"><div><h2 style="margin:0 0 10px">Мини-приложение доступно только в Hydra</h2><p style="margin:0;color:#A9ABB1">Откройте эту ссылку в приложении Hydra.</p></div></body>';
  }

  // Методы Android-моста WebMiniAppBridge. Фасад сохраняет плоский API
  // (Hydra.initData(), Hydra.mainButtonShow(), ...) и добавляет объекты
  // Hydra.MainButton / Hydra.BackButton с подпиской на события.
  var NATIVE_METHODS = [
    'getUserId', 'getChatId', 'hasPermission', 'getVpnStatus',
    'initData', 'rateApp', 'reviewApp', 'getInstalledState', 'initDataUnsafe',
    'themeParams', 'colorScheme',
    'setWidgetData', 'getWidgetData',
    'mainButtonSetText', 'mainButtonShow', 'mainButtonHide',
    'backButtonShow', 'backButtonHide', 'backButtonSetListener',
    'hapticImpact', 'hapticSelection', 'hapticNotification',
    'cloudStorageGet', 'cloudStorageSet', 'cloudStorageRemove',
    'close', 'openLink', 'log'
  ];

  function installBridge(native) {
    if (window.__HYDRA_BRIDGE_READY__) return;

    var facade = {};
    function proxy(name) {
      facade[name] = function () {
        return native[name].apply(native, arguments);
      };
    }
    for (var i = 0; i < NATIVE_METHODS.length; i++) {
      var method = NATIVE_METHODS[i];
      try {
        if (typeof native[method] === 'function') proxy(method);
      } catch (e) {}
    }
    // На случай новых методов моста, не попавших в список выше.
    try {
      Object.keys(native).forEach(function (name) {
        if (!facade[name] && typeof native[name] === 'function') proxy(name);
      });
    } catch (e) {}

    var listeners = { mainButtonClicked: [], backButtonClicked: [] };

    function normalize(type) {
      var t = String(type || '');
      if (t === 'mainButtonClick' || t === 'main_button_click' || t === 'mainButton') {
        return 'mainButtonClicked';
      }
      if (t === 'backButtonClick' || t === 'back_button_click' || t === 'backButton') {
        return 'backButtonClicked';
      }
      return t;
    }

    // DOM-подписки window.addEventListener('hydra:backButtonClicked', ...)
    // тоже включают перехват системного back (как и BackButton.onClick).
    var domBackListeners = 0;
    var origAddEventListener = window.addEventListener;
    var origRemoveEventListener = window.removeEventListener;
    function isBackDomEvent(type) {
      return type === 'hydra:backButtonClicked' || type === 'backButtonClicked';
    }
    try {
      window.addEventListener = function (type, listener, options) {
        if (isBackDomEvent(type)) {
          domBackListeners++;
          syncBackListener();
        }
        return origAddEventListener.call(window, type, listener, options);
      };
      window.removeEventListener = function (type, listener, options) {
        if (isBackDomEvent(type) && domBackListeners > 0) {
          domBackListeners--;
          syncBackListener();
        }
        return origRemoveEventListener.call(window, type, listener, options);
      };
    } catch (e) {}

    function syncBackListener() {
      try {
        if (typeof facade.backButtonSetListener === 'function') {
          var active = listeners.backButtonClicked.length > 0 || domBackListeners > 0;
          facade.backButtonSetListener(active);
        }
      } catch (e) {}
    }

    function addListener(type, cb) {
      if (typeof cb !== 'function') return;
      var t = normalize(type);
      (listeners[t] || (listeners[t] = [])).push(cb);
      if (t === 'backButtonClicked') syncBackListener();
    }

    function removeListener(type, cb) {
      var t = normalize(type);
      var arr = listeners[t];
      if (!arr) return;
      var idx = arr.indexOf(cb);
      if (idx >= 0) arr.splice(idx, 1);
      if (t === 'backButtonClicked') syncBackListener();
    }

    function dispatch(type, detail) {
      var t = normalize(type);
      var arr = (listeners[t] || []).slice();
      for (var j = 0; j < arr.length; j++) {
        try {
          arr[j](detail || {});
        } catch (e) {
          (function (err) {
            setTimeout(function () { throw err; }, 0);
          })(e);
        }
      }
      try {
        if (typeof window.dispatchEvent === 'function' && typeof CustomEvent === 'function') {
          window.dispatchEvent(new CustomEvent('hydra:' + t, { detail: detail || {} }));
        }
      } catch (e) {}
    }

    // Точка входа для нативного хоста: evaluateJavascript вызывает её при
    // клике по нативной MainButton/BackButton.
    window.__hydraNativeEvent = function (type, detail) {
      dispatch(type, detail);
    };

    var mainButton = {
      isVisible: false,
      text: '',
      show: function () {
        mainButton.isVisible = true;
        if (typeof facade.mainButtonShow === 'function') facade.mainButtonShow();
      },
      hide: function () {
        mainButton.isVisible = false;
        if (typeof facade.mainButtonHide === 'function') facade.mainButtonHide();
      },
      setText: function (text) {
        mainButton.text = text == null ? '' : String(text);
        if (typeof facade.mainButtonSetText === 'function') facade.mainButtonSetText(mainButton.text);
      },
      onClick: function (cb) {
        addListener('mainButtonClicked', cb);
      },
      offClick: function (cb) {
        removeListener('mainButtonClicked', cb);
      }
    };

    var backButton = {
      isVisible: false,
      show: function () {
        backButton.isVisible = true;
        if (typeof facade.backButtonShow === 'function') facade.backButtonShow();
      },
      hide: function () {
        backButton.isVisible = false;
        if (typeof facade.backButtonHide === 'function') facade.backButtonHide();
      },
      onClick: function (cb) {
        addListener('backButtonClicked', cb);
      },
      offClick: function (cb) {
        removeListener('backButtonClicked', cb);
      }
    };

    facade.MainButton = mainButton;
    facade.BackButton = backButton;
    facade.onEvent = function (type, cb) { addListener(type, cb); };
    facade.offEvent = function (type, cb) { removeListener(type, cb); };
    facade.onMainButtonClick = function (cb) { mainButton.onClick(cb); };
    facade.offMainButtonClick = function (cb) { mainButton.offClick(cb); };
    facade.onBackButtonClick = function (cb) { backButton.onClick(cb); };
    facade.offBackButtonClick = function (cb) { backButton.offClick(cb); };

    window.__HydraNative = native;
    window.Hydra = facade;
    window.__HYDRA_BRIDGE_READY__ = true;
  }

  var nativeBridge = (window.Hydra && typeof window.Hydra === 'object') ? window.Hydra : null;
  if (nativeBridge) {
    try { installBridge(nativeBridge); } catch (e) {}
  }

  try {
    // Ревьюер открывает приложение по одноразовой ссылке: сервер уже
    // проверил токен и поставил HttpOnly-cookie, а JS-гейт пропускаем.
    if (new URLSearchParams(window.location.search).get('hg_preview')) return;
  } catch (e) {}
  if (!window.Hydra || typeof window.Hydra !== 'object') {
    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', block);
    else block();
  }
})();
