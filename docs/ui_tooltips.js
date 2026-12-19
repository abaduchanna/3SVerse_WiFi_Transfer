/* Auto hover-tooltips: puts a title on every button/link, incl. dynamically added ones. */
(function () {
  if (window.__uiTooltipsInstalled) return;
  window.__uiTooltipsInstalled = true;
  function label(el) {
    var t = el.getAttribute('aria-label') || el.innerText || el.textContent || el.value || '';
    t = String(t).replace(/\s+/g, ' ').trim();
    if (!t && el.querySelector) {
      var im = el.querySelector('img[alt]');
      if (im) t = String(im.getAttribute('alt') || '').replace(/\s+/g, ' ').trim();
      if (!t) {
        var sv = el.querySelector('svg[aria-label], svg title');
        if (sv) t = String(sv.getAttribute('aria-label') || sv.textContent || '').replace(/\s+/g, ' ').trim();
      }
    }
    if (!t) t = (el.tagName === 'A' || el.getAttribute('role') === 'link') ? 'Open link' : 'Button';
    return t.slice(0, 120);
  }
  function apply() {
    var els = document.querySelectorAll('button, a, [role="button"], [role="link"], input[type="button"], input[type="submit"], input[type="reset"], input[type="checkbox"], input[type="radio"], input[type="file"], select');
    for (var i = 0; i < els.length; i++) {
      var el = els[i];
      if (!el.hasAttribute('title')) {
        var t = label(el);
        if (t) el.setAttribute('title', t);
      }
    }
  }
  function run() { try { apply(); } catch (e) {} }
  run();
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', run);
  window.addEventListener('load', run);
  try {
    var mo = new MutationObserver(function () { run(); });
    mo.observe(document.documentElement, { childList: true, subtree: true });
  } catch (e) {}
})();
