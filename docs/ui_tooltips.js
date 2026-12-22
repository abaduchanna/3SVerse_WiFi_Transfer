/* 3SVerse accessible tooltips. Developed by www.3SVerse.com
 * - plain-language tip on every button, link, field, switch and tab
 * - shows on hover (400 ms) AND keyboard focus; Esc dismisses; tap/long-press on touch
 * - aria-describedby wiring for screen readers; the native title is removed so it never doubles up
 * - author override: data-tip="..." (or an existing title="..." with real wording)
 * - honours prefers-reduced-motion; contrast >= 4.5:1 in light and dark; works on dynamic DOM
 */
(function () {
  if (window.__3svTips) return;
  window.__3svTips = true;

  var COMMON = {
    'ok': 'Confirm and close this window.', 'cancel': 'Close this without making any change.',
    'close': 'Close this window.', 'save': 'Save your changes.', 'save changes': 'Save your changes.',
    'start': 'Begin now.', 'stop': 'Stop right now. Work already done is kept.',
    'pause': 'Pause now. You can continue where it stopped.', 'resume': 'Continue from where it paused.',
    'retry': 'Try the failed items again.', 'refresh': 'Reload with the latest data.',
    'reset': 'Put this back to its default.', 'clear': 'Empty this field or list.',
    'delete': 'Delete this. It cannot be undone.', 'remove': 'Remove this item. Nothing else is deleted.',
    'add': 'Add a new item.', 'edit': 'Change this item.', 'copy': 'Copy to the clipboard.',
    'download': 'Download this to your computer.', 'upload': 'Send a file from your computer.',
    'export': 'Save the results to a file.', 'import': 'Load data from a file.',
    'search': 'Find matching items.', 'next': 'Go to the next step.', 'back': 'Go back one step.',
    'previous': 'Go back to the previous one.', 'settings': 'Change how this behaves.',
    'options': 'Change how this behaves.', 'help': 'Get help for this screen.',
    'sign in': 'Sign in to your account.', 'log in': 'Sign in to your account.', 'login': 'Sign in to your account.',
    'sign out': 'Sign out of your account.', 'log out': 'Sign out of your account.',
    'menu': 'Open the menu.', 'more': 'Show more options.', 'send': 'Send it now.', 'submit': 'Send your answers.',
    'print': 'Print this.', 'open': 'Open this.', 'apply': 'Apply your changes.', 'update': 'Check for the latest version.',
    'install': 'Install this on your device.', 'buy now': 'Go to checkout.', 'get started': 'Start using it.',
    'learn more': 'Read more about this.', 'dark mode': 'Switch to the dark look.', 'light mode': 'Switch to the light look.',
    'select all': 'Tick every item.', 'sync': 'Update this device with the latest data.',
    'share': 'Send a link or copy to someone.', 'schedule': 'Pick a date and time to run this.',
    'publish': 'Make this live.', 'preview': 'See how it will look before it goes live.'
  };

  var css = '.tsv-tip{position:fixed;z-index:2147483647;max-width:min(280px,calc(100vw - 16px));padding:7px 10px;' +
    'border-radius:8px;font:500 12.5px/1.4 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;pointer-events:none;' +
    'background:#111827;color:#f9fafb;border:1px solid #374151;box-shadow:0 6px 20px rgba(0,0,0,.35);' +
    'opacity:0;transform:translateY(2px);transition:opacity .12s ease,transform .12s ease}' +
    '.tsv-tip.on{opacity:1;transform:none}' +
    '@media (prefers-color-scheme:dark){.tsv-tip{background:#f3f4f6;color:#111827;border-color:#d1d5db}}' +
    '@media (prefers-reduced-motion:reduce){.tsv-tip{transition:none;transform:none}}';
  var st = document.createElement('style'); st.textContent = css; (document.head || document.documentElement).appendChild(st);

  var tip = null, cur = null, timer = null, uid = 0;

  function clean(t) { return String(t || '').replace(/\s+/g, ' ').trim(); }

  function nameOf(el) {
    var t = el.getAttribute('aria-label');
    if (!t && el.getAttribute('aria-labelledby')) {
      var n = document.getElementById(el.getAttribute('aria-labelledby'));
      t = n && n.textContent;
    }
    if (!t && el.labels && el.labels[0]) t = el.labels[0].textContent;
    if (!t) t = el.placeholder || (el.value && /^(button|submit|reset)$/.test(el.type) && el.value) || '';
    if (!t) t = el.innerText || el.textContent || '';
    if (!t) {
      var im = el.querySelector && el.querySelector('img[alt]'); if (im) t = im.getAttribute('alt');
      var sv = el.querySelector && el.querySelector('svg[aria-label],svg title'); if (sv) t = sv.getAttribute('aria-label') || sv.textContent;
    }
    return clean(t).replace(/[….]+$/, '').slice(0, 80);
  }

  function describe(el) {
    var own = el.getAttribute('data-tip');
    if (own) return clean(own);
    var name = nameOf(el), key = name.toLowerCase();
    if (COMMON[key]) return COMMON[key];
    var tag = el.tagName, type = (el.getAttribute('type') || '').toLowerCase(), role = el.getAttribute('role');
    if (tag === 'A' || role === 'link') return name ? 'Open: ' + name + '.' : 'Open this link.';
    if (type === 'checkbox' || role === 'switch' || role === 'checkbox') return name ? 'Turn on or off: ' + name + '.' : 'Turn this on or off.';
    if (type === 'radio') return name ? 'Choose: ' + name + '.' : 'Choose this option.';
    if (tag === 'SELECT') return name ? 'Pick an option for ' + name.toLowerCase() + '.' : 'Pick an option.';
    if (type === 'file') return 'Pick a file from your computer.';
    if (type === 'range') return name ? 'Drag to set ' + name.toLowerCase() + '.' : 'Drag to change the value.';
    if (type === 'number') return name ? 'Type a number for ' + name.toLowerCase() + '.' : 'Type a number.';
    if (type === 'password') return 'Type your password. It is hidden as you type.';
    if (type === 'email') return 'Type your email address.';
    if (tag === 'TEXTAREA' || tag === 'INPUT') return name ? 'Type here: ' + name.toLowerCase() + '.' : 'Type here.';
    if (role === 'tab') return name ? 'Show the ' + name + ' tab.' : 'Show this tab.';
    return name ? 'Click to ' + name.charAt(0).toLowerCase() + name.slice(1) + '.' : 'Click this button.';
  }

  var SEL = 'button,a[href],[role="button"],[role="link"],[role="tab"],[role="switch"],[role="checkbox"],' +
    'input:not([type="hidden"]),select,textarea,summary,[data-tip]';

  function prep(el) {
    if (el.__tsv) return; el.__tsv = 1;
    var tx = describe(el); if (!tx) return;
    var t = el.getAttribute('title');
    // keep authored wording only if it says more than the visible label
    if (t && clean(t).toLowerCase() !== nameOf(el).toLowerCase() && clean(t).length > 3) tx = clean(t);
    el.removeAttribute('title');
    el.setAttribute('data-tsv-title', tx);
    if (!el.getAttribute('aria-label') && !nameOf(el)) el.setAttribute('aria-label', tx);
  }

  function ensureTip() {
    if (tip) return tip;
    tip = document.createElement('div'); tip.className = 'tsv-tip'; tip.setAttribute('role', 'tooltip');
    tip.id = 'tsv-tip-' + (++uid); document.body.appendChild(tip); return tip;
  }

  function show(el) {
    prep(el);
    var tx = el.getAttribute('data-tsv-title'); if (!tx || !document.body) return;
    var t = ensureTip(); t.textContent = tx; cur = el;
    el.__prevDesc = el.getAttribute('aria-describedby'); el.setAttribute('aria-describedby', t.id);
    var r = el.getBoundingClientRect(), tw = t.offsetWidth, th = t.offsetHeight;
    var x = Math.max(8, Math.min(innerWidth - tw - 8, r.left + r.width / 2 - tw / 2));
    var y = r.bottom + 8; if (y + th > innerHeight - 8) y = Math.max(8, r.top - th - 8);
    t.style.left = x + 'px'; t.style.top = y + 'px'; t.classList.add('on');
  }

  function hide() {
    clearTimeout(timer);
    if (tip) tip.classList.remove('on');
    if (cur) {
      if (cur.__prevDesc) cur.setAttribute('aria-describedby', cur.__prevDesc); else cur.removeAttribute('aria-describedby');
      cur = null;
    }
  }

  function target(e) { return e.target && e.target.closest ? e.target.closest(SEL) : null; }
  function arm(e, ms) { var el = target(e); if (!el || el === cur) return; hide(); prep(el); timer = setTimeout(function () { show(el); }, ms); }

  document.addEventListener('mouseover', function (e) { arm(e, 400); }, true);
  document.addEventListener('mouseout', function (e) { if (target(e)) hide(); }, true);
  document.addEventListener('focusin', function (e) { arm(e, 400); }, true);
  document.addEventListener('focusout', hide, true);
  document.addEventListener('keydown', function (e) { if (e.key === 'Escape') hide(); }, true);
  document.addEventListener('scroll', hide, true);
  document.addEventListener('pointerdown', function (e) {
    if (e.pointerType === 'touch' || e.pointerType === 'pen') {
      var el = target(e); if (el) { hide(); prep(el); timer = setTimeout(function () { show(el); setTimeout(hide, 2600); }, 450); }
    } else hide();
  }, true);
  document.addEventListener('pointerup', function (e) { if (e.pointerType === 'touch') clearTimeout(timer); }, true);

  function sweep() { try { var n = document.querySelectorAll(SEL); for (var i = 0; i < n.length; i++) prep(n[i]); } catch (e) {} }
  sweep();
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', sweep);
  try { new MutationObserver(function () { sweep(); }).observe(document.documentElement, { childList: true, subtree: true }); } catch (e) {}
})();
