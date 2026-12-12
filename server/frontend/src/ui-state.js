// Display the suffix even when the middle of a long filename is ellipsized.
export function fileLabel(name, isDir = false) {
  const match = !isDir && /(.+?)(\.(?:tar\.)?[a-z0-9]{1,10})$/i.exec(name);
  return match ? [match[1], match[2]] : [name, ''];
}

// Prefer a scan-friendly list for documents and a grid for media folders.
// An explicit user choice always wins.
export function fileView(preference, entries, thumbnailKind) {
  if (preference === 'list' || preference === 'grid') return preference;
  if (!entries.length) return 'list';
  let media = 0;
  for (const item of entries) {
    const kind = thumbnailKind(item);
    if (kind === 'image' || kind === 'video') media++;
  }
  return media > entries.length / 2 ? 'grid' : 'list';
}

export function smartRule({from, to, kind, query, place, radiusKm}) {
  return {
    from:from || '', to:to || '', kind:kind || 'all', query:(query || '').trim(),
    ...(place ? {lat:place.lat, lon:place.lon, radiusKm} : {}),
  };
}

export function ruleIssue(rule) {
  if (rule.from && rule.to && rule.from > rule.to) return 'smartDateOrder';
  if ('lat' in rule && !(Number.isFinite(rule.radiusKm) && rule.radiusKm >= 0.1 && rule.radiusKm <= 20000)) return 'smartInvalidRadius';
  if (!rule.from && !rule.to && !rule.query && rule.kind === 'all' && !('lat' in rule)) return 'smartNeedRule';
  return '';
}

export function deviceStatus(device) {
  if (device.stale) return 'deviceStale';
  if (!device.auto) return 'deviceDisabled';
  if (device.errors > 0) return 'deviceReview';
  if (device.pending > 0) return 'devicePending';
  // A server connection alone cannot establish that the phone was scanned.
  if (!device.checkedAt || device.total < 0 || device.confirmed < 0 || device.pending < 0 || device.errors < 0) return 'deviceUnknown';
  if (device.total !== device.confirmed) return 'deviceReview';
  return device.total === 0 ? 'deviceEmpty' : 'deviceConfirmed';
}

export function secondCoverage(device) {
  if (!device.secondAt || !(device.secondChecked > 0) || !(device.second >= 0 && device.second <= device.secondChecked)) return null;
  return {confirmed: device.second, checked: device.secondChecked};
}

export function originalBackupStatus(health) {
  if (['copying','checking','running'].includes(health?.state)) return 'checkingOriginalBackup';
  if (health?.state === 'error') return 'backupState.error';
  if (!health || health.state !== 'ok') return 'unverifiedOriginalBackup';
  if (health.stale) return 'staleOriginalBackup';
  if (health.stale !== false || !(health.completed > 0 || health.lastSuccessfulCompleted > 0)) return 'unverifiedOriginalBackup';
  return health.checksumVerified ? 'verifiedOriginalBackup' : 'backupCompleted';
}

export function backupSummary(view, locale, t, health) {
  if (!view?.settings) return t('statusUnavailable');
  const run = view.lastRun;
  if (run?.state === 'running') return t('backupState.running');
  if (!view.settings.enabled) {
    if (health?.state && health.state !== 'unconfigured') {
      const completed = health.lastSuccessfulCompleted || (health.state === 'ok' ? health.completed : 0);
      const date = completed ? new Date(completed * 1000).toLocaleString(locale, {month:'short', day:'numeric', hour:'2-digit', minute:'2-digit'}) : '';
      return [t(originalBackupStatus(health)), date].filter(Boolean).join(' · ');
    }
    return t(view.legacyDatabaseSnapshots ? 'backupLegacyShort' : 'backupNotScheduled');
  }
  if (!run?.state || run.state === 'idle' || !view.lastRunMatchesSettings) return t('backupWaiting');
  const date = run.completed ? new Date(run.completed * 1000).toLocaleString(locale, {month:'short', day:'numeric', hour:'2-digit', minute:'2-digit'}) : '';
  return [t('backupState.' + run.state), date].filter(Boolean).join(' · ');
}
