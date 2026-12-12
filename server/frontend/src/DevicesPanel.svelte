<script>
  import { onMount } from 'svelte';
  import { deviceStatus, secondCoverage, originalBackupStatus } from './ui-state.js';
  import Icon from './Icon.svelte';

  let {t, locale, format, admin} = $props();
  let serverBackup = $state(null);
  let devices = $state(null), busy = $state(false), error = $state(''), removing = $state(null);
  const controller = new AbortController();
  const {signal} = controller;
  const number = value => Number.isSafeInteger(value) && value >= 0 ? format.number(value) : '—';
  const date = value => value > 0 ? new Date(value * 1000).toLocaleString(locale, {dateStyle:'medium',timeStyle:'short'}) : '—';

  async function load() {
    if (busy) return;
    busy = true;
    try {
      const response = await fetch('/api/devices', {cache:'no-store',signal});
      if (!response.ok) throw new Error();
      const data = await response.json();
      devices = data.devices || [];
      serverBackup = data.serverBackup || null;
      error = '';
    } catch { if (!signal.aborted) error = 'devicesFailed'; }
    finally { busy = false; }
  }

  async function forget({id, username}) {
    busy = true;
    try {
      const r = await fetch('/api/devices/remove', {method:'POST', signal,
        headers:{'Content-Type':'application/json'}, body:JSON.stringify({id, username})});
      if (!r.ok) throw new Error();
      devices = devices.filter(d => d.id !== id || d.username !== username);
      removing = null;
      error = '';
    } catch { if (!signal.aborted) error = 'deviceForgetFailed'; }
    finally { busy = false; }
  }

  onMount(() => {
    void load();
    const timer = setInterval(() => {
      if (!document.hidden && !removing) void load();
    }, 60000);
    return () => {clearInterval(timer); controller.abort();};
  });
</script>

<div class="devices">
  <header>
    <div><h2>{t('myDevices')}</h2><p>{t(admin ? 'devicesAdminHelp' : 'devicesHelp')}</p></div>
    <button type="button" disabled={busy} onclick={load}>{t('videoLibraryRefresh')}</button>
  </header>
  {#if error}
    <p class="error" role="alert">{t(error)}</p>
  {:else if devices === null}
    <p role="status">{t('loading')}</p>
  {:else if !devices.length}
    <div class="blank"><Icon name="upload" size={28}/><strong>{t('devicesEmpty')}</strong><p>{t('devicesHowTo')}</p></div>
  {/if}

  {#if admin && !error && serverBackup?.state && serverBackup.state !== 'unconfigured'}
    <aside class="copy">
      <Icon name="storage" size={22}/>
      <div>
        <strong>{t('serverBackup')} · {t(originalBackupStatus(serverBackup))}</strong>
        <p>{date(serverBackup.completed)}{#if serverBackup.files >= 0} · {t('serverBackupCount',{n:number(serverBackup.files)})}{/if}</p>
        <p>{t('serverBackupScope')}</p>
      </div>
    </aside>
  {/if}

  {#each devices || [] as device (JSON.stringify([device.username,device.id]))}
    {@const state = deviceStatus(device)}
    {@const coverage = secondCoverage(device)}
    <article>
      <header>
        <div>
          <h3>{device.name}</h3>
          <p>{#if admin}{device.username} · {/if}{t('deviceSeen')} {date(device.seenAt)}</p>
        </div>
        <strong class="status" class:ok={!error && state === 'deviceConfirmed'}
          class:attention={error || state === 'deviceReview' || state === 'deviceStale'}>
          {t(error ? 'statusUnavailable' : state)}
        </strong>
      </header>
      <dl>
        <div><dt>{t('deviceTotal')}</dt><dd>{number(device.total)}</dd></div>
        <div><dt>{t('deviceReceipts')}</dt><dd>{number(device.confirmed)}</dd></div>
        <div><dt>{t('deviceQueue')}</dt><dd>{number(device.pending)}</dd></div>
        <div><dt>{t('deviceErrors')}</dt><dd class:failed={device.errors > 0}>{number(device.errors)}</dd></div>
      </dl>
      <div class="dates">
        <p>{t('deviceScan')} <strong>{date(device.checkedAt)}</strong></p>
        <p>{t('deviceSync')} <strong>{date(device.lastSync)}</strong></p>
      </div>
      <div class="copy">
        <Icon name="storage" size={20}/>
        <div>
          <strong>{t('deviceSecond')}</strong>
          <p>{coverage ? t('deviceSecondSubset',{n:number(coverage.confirmed), total:number(coverage.checked), date:date(device.secondAt)}) : t('deviceSecondUnknown')}</p>
        </div>
      </div>
      <footer>
        {#if removing?.id === device.id && removing.username === device.username}
          <p>{t('deviceForgetHelp')}</p>
          <button type="button" disabled={busy} onclick={()=>removing=null}>{t('cancel')}</button>
          <button type="button" class="danger" disabled={busy} onclick={()=>forget(device)}>{t('deviceForget')}</button>
        {:else}
          <p>{t('deviceTroubleshoot')}</p>
          <button type="button" class="quiet" disabled={busy} onclick={()=>removing=device}>{t('deviceForget')}</button>
        {/if}
      </footer>
    </article>
  {/each}
</div>

<style>
  .devices{display:grid;gap:16px;min-width:0}
  h2,h3,p,dd,dl{margin:0}
  h2,h3{font-size:18px;letter-spacing:-.3px}
  header,footer,.dates{display:flex;align-items:center;justify-content:space-between;gap:10px;flex-wrap:wrap}
  header>div,footer p{flex:1 1 200px;min-width:0;overflow-wrap:anywhere}
  p,dt{font-size:13px;color:var(--muted)}
  p strong{color:var(--text);font-weight:550}
  .error,.failed,button.danger{color:var(--err)}
  button{border:1px solid var(--border);background:var(--panel);color:var(--accent-deep);min-height:44px;padding:8px 14px;border-radius:10px;cursor:pointer;font-weight:600}
  button:hover{background:var(--panel2)}
  .quiet{background:none;border-color:transparent;font-size:13px;color:var(--text2)}
  article,.blank{background:var(--panel);border:1px solid var(--border);padding:20px;border-radius:16px;display:grid;gap:16px;min-width:0}
  .blank{text-align:center;justify-items:center;gap:8px;padding:40px 20px}
  .blank p{max-width:48ch}
  .status{font-size:13px;background:var(--panel2);color:var(--text2);border-radius:8px;padding:6px 10px}
  .status.ok{background:var(--green-soft);color:var(--green-deep)}
  .status.attention{color:var(--err)}
  dl{display:grid;grid-template-columns:repeat(4,1fr);gap:14px;padding-block:16px;border-block:1px solid var(--divider)}
  dd{font-size:22px;font-weight:650;font-variant-numeric:tabular-nums}
  .copy{display:flex;align-items:center;gap:12px;padding:12px;background:var(--panel2);border-radius:10px}
  .copy :global(svg){color:var(--accent-deep)}
  @media(max-width:760px){dl{grid-template-columns:repeat(2,minmax(0,1fr))}article{padding:14px}footer{gap:4px}dd{font-size:20px}}
</style>
