<script>
  import { onMount, untrack } from 'svelte';
  import { smartRule, ruleIssue } from './ui-state.js';
  import Icon from './Icon.svelte';

  let {t, format, album, photoThumb, close, saved, removed} = $props();
  const initial = untrack(() => album);
  let dialog;
  let name = $state(initial.name || ''), query = $state(initial.query || '');
  let from = $state(initial.from || ''), to = $state(initial.to || ''), kind = $state(initial.kind || 'all');
  let place = $state(initial.lat != null && initial.lon != null ? {lat:initial.lat, lon:initial.lon} : null);
  let radiusKm = $state(initial.radiusKm ?? 5), picking = $state(false), placeQuery = $state('');
  let places = $state.raw(null), placesError = $state(false);
  let preview = $state.raw(null), previewError = $state(false), revision = $state(0);
  let deleting = $state(false), busy = $state(false), error = $state('');
  const rule = $derived(smartRule({from,to,query,kind,place,radiusKm}));
  const issue = $derived(ruleIssue(rule));
  const results = $derived.by(() => {
    const term = placeQuery.trim().toLowerCase();
    const matches = [];
    for (const p of places || []) {
      if (!term || p.path.toLowerCase().includes(term)) matches.push(p);
      if (matches.length === 60) break;
    }
    return matches;
  });

  const controller = new AbortController();
  onMount(() => {
    dialog.showModal();
    return () => controller.abort();
  });

  async function pick() {
    picking = true;
    if (places) return;
    placesError = false;
    try {
      const response = await fetch('/api/photos/places', {signal:controller.signal});
      if (!response.ok) throw new Error();
      places = (await response.json()).places || [];
    } catch { placesError = true; }
  }

  async function post(action, body, signal = controller.signal) {
    const response = await fetch('/api/smart-albums/' + action, {
      method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify(body), signal,
    });
    if (!response.ok) throw new Error(String(response.status));
    return action === 'delete' ? null : response.json();
  }

  $effect(() => {
    revision;
    preview = null;
    previewError = false;
    if (issue || deleting) return;
    const filters = rule;
    const request = new AbortController();
    const timer = setTimeout(async () => {
      try {
        const data = await post('preview', filters, request.signal);
        if (!request.signal.aborted) preview = data;
      } catch { if (!request.signal.aborted) previewError = true; }
    }, 350);
    return () => {clearTimeout(timer);request.abort();};
  });

  async function submit(event) {
    event.preventDefault();
    if (busy || (!deleting && (!name.trim() || issue))) return;
    busy = true;
    error = '';
    try {
      if (deleting) {
        await post('delete', {id:initial.id});
        if (!controller.signal.aborted) removed();
      } else {
        const body = {...rule, name:name.trim(), id:initial.id};
        const {id} = await post('save', body);
        if (!controller.signal.aborted) saved({...body,id,smart:true});
      }
    } catch (reason) { error = deleting ? 'smartDeleteError' : reason.message === '409' ? 'smartLimit' : 'smartSaveError'; }
    finally { busy = false; }
  }
</script>

<dialog bind:this={dialog} onclose={close} oncancel={e=>{if (busy) e.preventDefault();}} aria-labelledby="smart-title">
  <form onsubmit={submit}>
    <header>
      <h2 id="smart-title">{t(deleting ? 'smartDelete' : initial.id ? 'smartEdit' : 'smartAlbum')}</h2>
      <button type="button" aria-label={t('close')} onclick={close} disabled={busy}><Icon name="close"/></button>
    </header>
    {#if deleting}
      <p>{t('smartDeleteHelp',{name:initial.name})}</p>
    {:else}
      <p>{t('smartHelp')}</p>
      <fieldset disabled={busy}>
        <label>{t('albumName')}<input bind:value={name} maxlength="96" required placeholder={t('smartExample')}/></label>
        <div class="pair">
          <label>{t('dateFrom')}<input type="date" bind:value={from}/></label>
          <label>{t('dateTo')}<input type="date" bind:value={to}/></label>
        </div>
        <div class="pair">
          <label>{t('smartMedia')}<select bind:value={kind}>
            <option value="all">{t('smartAll')}</option>
            <option value="photo">{t('photos')}</option>
            <option value="video">{t('searchVideos')}</option>
          </select></label>
          <label>{t('smartQuery')}<input maxlength="160" bind:value={query} placeholder="DCIM/Camera"/></label>
        </div>
        <div class="location">
          <button type="button" aria-expanded={picking} onclick={()=>picking ? picking=false : pick()}>
            <Icon name="map" size={18}/>{place ? place.lat.toFixed(4) + ', ' + place.lon.toFixed(4) : t('smartPick')}
          </button>
          {#if place}
            <button type="button" aria-label={t('remove')} onclick={()=>{place=null;picking=false;}}><Icon name="close" size={18}/></button>
            <label>{t('smartRadius')}<input type="number" step="any" min="0.1" max="20000" required bind:value={radiusKm}/></label>
          {/if}
        </div>
        {#if picking}
          {#if placesError}
            <button type="button" onclick={pick}>{t('retry')}</button>
          {:else if !places}
            <p>{t('loading')}</p>
          {:else if !places.length}
            <p>{t('mapEmpty')}</p>
          {:else}
            <label>{t('smartPickHelp')}<input type="search" bind:value={placeQuery} placeholder={t('smartQuery')}/></label>
            <div class="places">
              {#each results as item}
                <button type="button" title={item.path} onclick={()=>{place=item;picking=false;}}>
                  <img loading="lazy" src={photoThumb(item)} alt=""/><span>{item.name || item.path}</span>
                </button>
              {:else}
                <p>{t('smartNoMatch')}</p>
              {/each}
            </div>
          {/if}
        {/if}
      </fieldset>
      <section aria-live="polite">
        {#if issue}<p>{t(issue)}</p>
        {:else if previewError}<p>{t('smartPreviewError')} <button type="button" onclick={()=>revision++}>{t('retry')}</button></p>
        {:else if preview}
          <strong>{t('photoAndVideoCount',{n:format.number(preview.count)})}</strong>
          <div class="preview">{#each preview.photos || [] as item}<img src={photoThumb(item)} alt=""/>{/each}</div>
        {:else}<p>{t('loading')}</p>{/if}
      </section>
    {/if}
    {#if error}<p role="alert">{t(error)}</p>{/if}
    <footer>
      {#if initial.id && !deleting}
        <button type="button" class="danger" disabled={busy} onclick={()=>{deleting=true;error='';}}>{t('delete')}</button>
      {/if}
      <button type="button" disabled={busy} onclick={()=>{if(deleting){deleting=false;error='';}else close();}}>{t('cancel')}</button>
      <button type="submit" class="commit" class:remove={deleting} disabled={busy || (!deleting && (!name.trim() || !!issue))}>{t(deleting ? 'delete' : 'save')}</button>
    </footer>
  </form>
</dialog>

<style>
  dialog{width:min(540px,95vw);max-height:92dvh;background:var(--panel);color:var(--text);border:1px solid var(--border);border-radius:20px;padding:0}
  dialog::backdrop{background:#07102188}
  form,fieldset,label{display:grid;gap:12px;min-width:0}
  form{padding:18px}
  fieldset,h2,p{border:none;margin:0;padding:0}
  header,footer,.location,.preview{display:flex;align-items:center;gap:8px;flex-wrap:wrap}
  header{justify-content:space-between}
  h2{font-size:19px}
  p{color:var(--muted);font-size:14px;line-height:1.45;overflow-wrap:anywhere}
  label{font-size:13px;font-weight:600;gap:5px}
  .pair{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:10px}
  input,select,button{background:var(--panel2);border:1px solid var(--border);border-radius:10px;color:inherit;min-height:42px;padding:8px 10px;font:inherit}
  input,select{width:100%;min-width:0;font-size:16px;font-weight:400}
  button{display:inline-flex;align-items:center;justify-content:center;gap:6px;cursor:pointer;font-size:14px}
  button:hover{border-color:var(--accent)}
  .location label{display:flex;align-items:center}
  .location input{width:95px}
  .places{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:6px;max-height:150px;overflow:auto}
  .places button{justify-content:start;padding:4px}
  .places span{white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
  section{padding-block:10px;border-block:1px solid var(--border);font-size:14px}
  img{width:44px;height:44px;object-fit:cover;border-radius:6px}
  .preview{display:grid;grid-template-columns:repeat(6,1fr);gap:4px}
  .preview img{margin-top:5px;width:100%;height:auto;aspect-ratio:1}
  footer{justify-content:flex-end}
  .commit{background:#1164cb;color:white}
  .remove{background:#b52532}
  .danger,[role=alert]{color:var(--err);margin-right:auto}
  button:disabled{opacity:.55;cursor:default}
  @media(max-width:420px){form{padding:12px}button,input,select{padding-inline:6px}}
</style>
