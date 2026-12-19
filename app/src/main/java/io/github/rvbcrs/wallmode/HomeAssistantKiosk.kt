package io.github.rvbcrs.wallmode

/**
 * Home Assistant kiosk mode without a custom card: asks the frontend to hide its sidebar
 * (Home Assistant persists that choice itself) and hides the dashboard header inside
 * `hui-root`, re-applying when Home Assistant re-renders the dashboard.
 */
internal object HomeAssistantKiosk {
    const val SCRIPT = """
(function () {
  if (window.__wallmodeKiosk) return;
  window.__wallmodeKiosk = true;
  var css = '.header{display:none!important}#view{padding-top:0!important;min-height:100vh!important}';
  var root = null;
  function deep(el, sel, depth) {
    if (!el || depth > 16) return null;
    var scopes = el.shadowRoot ? [el.shadowRoot, el] : [el];
    for (var i = 0; i < scopes.length; i++) { var f = scopes[i].querySelector(sel); if (f) return f; }
    var kids = (el.shadowRoot ? Array.prototype.slice.call(el.shadowRoot.children) : []).concat(Array.prototype.slice.call(el.children));
    for (var j = 0; j < kids.length; j++) { var x = deep(kids[j], sel, depth + 1); if (x) return x; }
    return null;
  }
  function apply() {
    var ha = document.querySelector('home-assistant');
    if (!ha) return;
    if (localStorage.getItem('dockedSidebar') !== '"always_hidden"') {
      ha.dispatchEvent(new CustomEvent('hass-dock-sidebar', { detail: { dock: 'always_hidden' }, bubbles: true, composed: true }));
    }
    if (!root || !root.isConnected) root = deep(ha, 'hui-root', 0);
    if (root && root.shadowRoot && !root.shadowRoot.getElementById('wallmode-kiosk')) {
      var style = document.createElement('style');
      style.id = 'wallmode-kiosk';
      style.textContent = css;
      root.shadowRoot.appendChild(style);
    }
  }
  apply();
  setInterval(apply, 1000);
})();
"""
}
