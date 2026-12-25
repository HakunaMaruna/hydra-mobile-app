(function () {
  function block() {
    if (window.__HYDRA_GATE_BLOCKED__) return;
    window.__HYDRA_GATE_BLOCKED__ = true;
    document.documentElement.innerHTML = '<head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Откройте в Hydra</title></head><body style="margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:#111318;color:#fff;font-family:-apple-system,BlinkMacSystemFont,Segoe UI,Roboto,sans-serif;text-align:center;padding:24px"><div><h2 style="margin:0 0 10px">Мини-приложение доступно только в Hydra</h2><p style="margin:0;color:#A9ABB1">Откройте эту ссылку в приложении Hydra.</p></div></body>';
  }
  if (!window.Hydra || typeof window.Hydra !== 'object') {
    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', block);
    else block();
  }
})();
