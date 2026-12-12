<script>
  import { onMount, untrack } from 'svelte';
  import Icon from './Icon.svelte';

  let {t, disks, folder, personal, choose, create, close} = $props();
  const fixed = untrack(() => folder.source ? {...folder} : null);
  const root = untrack(() => personal?.path || '');
  let source = $state(untrack(() => fixed?.source || personal?.source || disks[0]?.name || ''));
  let path = $state(fixed?.path ?? root);
  let entries = $state.raw(null), failed = $state(false), revision = $state(0);
  let dialog;
  onMount(() => dialog.showModal());

  $effect(() => {
    revision;
    if (fixed || !source) return;
    const controller = new AbortController();
    const {signal} = controller;
    entries = null;
    failed = false;
    fetch('/api/list?' + new URLSearchParams({source,path}), {signal})
      .then(response => {
        if (!response.ok) throw new Error();
        return response.json();
      })
      .then(data => {
        if (!signal.aborted) entries = data.entries.filter(e=>e.isDir);
      })
      .catch(() => { if (!signal.aborted) failed = true; });
    return () => controller.abort();
  });
  function start(directory) {
    // Restore interaction with the file inputs while this click still has user activation.
    dialog.close();
    choose({source,path},directory);
  }
  const ready = $derived(!!source && (fixed || !!entries));
</script>

<dialog bind:this={dialog} onclose={close} aria-labelledby="upload-dialog-title">
  <header>
    <h2 id="upload-dialog-title">{t(fixed ? 'upload' : 'uploadDestination')}</h2>
    <button type="button" aria-label={t('close')} onclick={close}><Icon name="close"/></button>
  </header>
  {#if !fixed && !personal}
    <select aria-label={t('storages')} bind:value={source} onchange={()=>path=''}>
      {#each disks as disk (disk.name)}<option value={disk.name}>{disk.name}</option>{/each}
    </select>
  {/if}
  <div class="path">
    {#if !fixed && path !== root}
      <button type="button" aria-label={t('back')} onclick={()=>path=path.split('/').slice(0,-1).join('/')}><Icon name="back"/></button>
    {/if}
    <strong>{source}:/{path}</strong>
  </div>
  {#if !fixed}
    <section aria-label={t('uploadDestination')}>
      {#if failed}
        <p role="alert">{t('destinationFolderReadFailed')} <button type="button" onclick={()=>revision++}>{t('retry')}</button></p>
      {:else if !entries}
        <p role="status">{t('loading')}</p>
      {:else}
        {#each entries as entry (entry.name)}
          <button type="button" onclick={()=>path=path ? path+'/'+entry.name : entry.name}>
            <Icon name="folder"/><span>{entry.name}</span><Icon name="chevron_right" size={16}/>
          </button>
        {:else}
          <p>{t('uploadNoSubfolders')}</p>
        {/each}
      {/if}
    </section>
  {/if}
  <footer>
    <button type="button" disabled={!ready} onclick={()=>start(false)}><Icon name="upload"/>{t('uploadFiles')}</button>
    <button type="button" disabled={!ready} title={t('uploadFolderPickerHint')} onclick={()=>start(true)}><Icon name="folder"/>{t('uploadFolder')}</button>
    {#if fixed}<button type="button" onclick={create}><Icon name="add"/>{t('createFolder')}</button>{/if}
  </footer>
</dialog>

<style>
  dialog{width:min(440px,94vw);max-height:90dvh;padding:18px;border-radius:20px;border:1px solid var(--border);background:var(--panel);color:var(--text)}
  dialog::backdrop{background:#07102188}
  header,.path,button{display:flex;align-items:center;gap:10px}
  header{justify-content:space-between;margin-bottom:12px}
  h2{margin:0;font-size:20px}
  button,select{min-height:44px;background:transparent;color:inherit;border:none;border-radius:10px;padding:8px 10px;cursor:pointer}
  button:hover,select{background:var(--panel2)}
  .path{color:var(--muted);margin:12px 0;overflow-wrap:anywhere}
  select,footer button,section button{width:100%}
  section{max-height:36dvh;overflow:auto;overscroll-behavior:contain;border-block:1px solid var(--border)}
  span{flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;text-align:left}
  p{color:var(--muted)}
  footer{display:grid;gap:6px;margin-top:12px}
  footer button{font-weight:550}
  footer button:first-child{background:#1164cb;color:white}
  footer button:first-child:hover{background:#0957b4}
</style>
