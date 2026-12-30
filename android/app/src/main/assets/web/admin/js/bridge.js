// window.carapaceAndroid (AdminBridge.kt) when the page runs in the app; browser fallbacks
// otherwise (the mock server, tests), so the page works in both.

const A = globalThis.carapaceAndroid ?? null;

export const inApp = !!A;

export function openUrl(url) {
  if (A) A.openUrl(url);
  else window.open(url, '_blank', 'noopener,noreferrer');
}

export async function copy(text) {
  if (A) { A.copy(text); return true; }
  try { await navigator.clipboard.writeText(text); return true; } catch { return false; }
}

/** True if a share sheet was shown (in the app, or the Web Share API). */
export async function share(text) {
  if (A) { A.share(text); return true; }
  if (navigator.share) {
    try { await navigator.share({ text }); return true; } catch { return false; }
  }
  return false;
}

/** The Android side of the setup checklist, or null outside the app. */
export function checklist() {
  if (!A) return null;
  try { return JSON.parse(A.checklist()); } catch { return null; }
}

export function action(name) {
  if (!A) return false;
  switch (name) {
    case 'battery': A.openBatterySettings(); return true;
    case 'notifications': A.openNotificationSettings(); return true;
    case 'developer': A.openDeveloperOptions(); return true;
    default: return false;
  }
}

export function stopServer() {
  if (!A) return false;
  A.stopServer();
  return true;
}

export function startServer() {
  if (!A) return false;
  A.startServer();
  return true;
}
