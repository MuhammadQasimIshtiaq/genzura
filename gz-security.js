/* Gupzy — client-side defence-in-depth (loaded first on every app page).
   1. Links that open a new tab always get rel="noopener noreferrer" (stops reverse-tabnabbing).
   2. Links with a dangerous scheme (javascript:, vbscript:, data: without download) are blocked,
      even if user-generated content slipped one into the page.
   3. Same for forms posting to a non-https / javascript: action. */
(function () {
  'use strict';
  var OK = { 'http:': 1, 'https:': 1, 'mailto:': 1, 'tel:': 1, 'blob:': 1, 'sms:': 1, 'intent:': 1, 'market:': 1 };
  function proto(h) {
    try { return new URL(h, location.href).protocol; } catch (e) { return 'javascript:'; }
  }
  function hard(a) {
    if (a.target === '_blank') {
      var r = (a.getAttribute('rel') || '').toLowerCase().split(/\s+/);
      if (r.indexOf('noopener') < 0) r.push('noopener');
      if (r.indexOf('noreferrer') < 0) r.push('noreferrer');
      a.setAttribute('rel', r.join(' ').trim());
    }
  }
  function scan(root) {
    if (!root || !root.querySelectorAll) return;
    var l = root.querySelectorAll('a[target="_blank"]');
    for (var i = 0; i < l.length; i++) hard(l[i]);
  }
  document.addEventListener('click', function (e) {
    var a = e.target && e.target.closest ? e.target.closest('a[href]') : null;
    if (!a) return;
    var h = a.getAttribute('href') || '';
    var p = proto(h);
    if (!OK[p] && !(p === 'data:' && a.hasAttribute('download'))) {
      e.preventDefault(); e.stopImmediatePropagation(); return;
    }
    hard(a);
  }, true);
  document.addEventListener('submit', function (e) {
    var f = e.target, act = f && f.getAttribute ? f.getAttribute('action') : null;
    if (act && proto(act) !== 'https:' && proto(act) !== 'http:') { e.preventDefault(); e.stopImmediatePropagation(); }
  }, true);
  try {
    new MutationObserver(function (ms) {
      for (var i = 0; i < ms.length; i++) for (var j = 0; j < ms[i].addedNodes.length; j++) {
        var n = ms[i].addedNodes[j];
        if (n.nodeType === 1) { if (n.matches && n.matches('a[target="_blank"]')) hard(n); scan(n); }
      }
    }).observe(document.documentElement, { childList: true, subtree: true });
  } catch (e) {}
  if (document.readyState !== 'loading') scan(document); else document.addEventListener('DOMContentLoaded', function () { scan(document); });
})();
