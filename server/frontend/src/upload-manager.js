import Uppy from '@uppy/core';
import Tus from '@uppy/tus';
import { createUploadSession } from './upload-session.js';
import { checkExistingUpload } from './upload-preflight.js';
import { uploadFileReader, uploadParentPath } from './file-operations.js';

export function createUploadManager(account, onchange, oncomplete, onResumeUnavailable = () => {}) {
  let alive = true;
  let sequence = 0;
  const sessions = new Map();
  const preflights = new Map();
  const uppy = new Uppy({autoProceed:true, allowMultipleUploadBatches:true,
    onBeforeFileAdded:file => ({...file,id:file.meta.uploadKey,tus:sessions.get(file.meta.uploadKey).tus})})
    .use(Tus, {endpoint:'/files/', limit:3, chunkSize:8*1024*1024, withCredentials:true,
      fileReader:uploadFileReader, retryDelays:[0,1000,3000,5000,10000], removeFingerprintOnSuccess:true,
      onShouldRetry(error, attempt, options, defaultRetry) {
        if (/ERR_FILEHUB_LOCAL_READ|ERR_FILEHUB_NOT_PUBLISHED|ERR_PERSONAL_QUOTA/.test(error.message)) return false;
        if (error.originalResponse?.getStatus() === 507) return false;
        if (error.originalResponse?.getBody()?.includes('ERR_UNEXPECTED_EOF')) return attempt === 0;
        return defaultRetry(error, attempt, options);
      },
      allowedMetaFields:['filename','source','path']});
  uppy.addPreProcessor(async ids => {
    let next = 0;
    async function checkFiles() {
      while (alive && next < ids.length) {
        const id = ids[next++];
        const file = uppy.getFile(id);
        if (!file || file.progress.uploadComplete) continue;
        const session = sessions.get(id);
        const controller = new AbortController();
        const timeout = setTimeout(() => controller.abort(), 5 * 60 * 1000);
        preflights.set(id, controller);
        try {
          const receipt = await checkExistingUpload(file.data, file.meta.source, file.meta.path, controller.signal, session.digest);
          if (alive && !controller.signal.aborted && receipt && uppy.getFile(id)?.data === file.data) {
            uppy.emit('upload-success', file, {status: 200, body: receipt});
          }
        } catch {
          // Old servers, unavailable preflight or a failed local read use TUS as usual.
        } finally {
          clearTimeout(timeout);
          if (preflights.get(id) === controller) preflights.delete(id);
        }
        if (alive && uppy.getFile(id) && !uppy.getFile(id).progress.uploadComplete) {
          try { await session.prepareResume(); } catch { /* No usable saved session. */ }
        }
      }
    }
    await Promise.all(Array.from({length: Math.min(ids.length, 3)}, checkFiles));
  });
  uppy.on('file-removed', file => {
    preflights.get(file.id)?.abort();
    sessions.get(file.id)?.cancel();
    sessions.delete(file.id);
  });
  uppy.on('state-update', (_, state) => {if(alive)onchange(Object.values(state.files).map(file => ({
    id:file.id,name:file.name,pct:Math.round(file.progress.percentage || 0),error:file.error || '',
    quotaError:typeof file.error === 'string' && file.error.includes('ERR_PERSONAL_QUOTA'),
    paused:file.isPaused,done:file.progress.uploadComplete,started:!!file.progress.uploadStarted,
    source:file.meta.source,path:file.meta.path,size:file.size,uploaded:file.progress.bytesUploaded || 0
  })));});
  uppy.on('upload-success', file => {if(alive)oncomplete(file);});
  uppy.on('complete', ({successful = []}) => {
    if (!alive) return;
    for (const file of successful) {
      const current = uppy.getFile(file.id);
      if (current?.progress.uploadComplete && current.data === file.data) uppy.removeFile(file.id);
    }
  });
  return {
    account,
    add(files,source,basePath) {
      let rejected = 0;
      for (const selection of files) {
        const file = selection.file ?? selection;
        const path = uploadParentPath(basePath, file, selection.relativePath);
        if (path === null) {
          rejected++;
          continue;
        }
        const id='upload-'+(++sequence);
        try {
          sessions.set(id,createUploadSession(file,account,source,path,() => {if(alive)onResumeUnavailable();}));
          uppy.addFile({id,name:file.name,type:file.type,data:file,meta:{filename:file.name,source,path,uploadKey:id}});
        } catch {
          sessions.delete(id);
          rejected++;
        }
      }
      return rejected;
    },
    toggle:id => uppy.pauseResume(id), retry:id => uppy.retryUpload(id),
    retryFailed:() => uppy.retryAll(),
    remove:id => uppy.removeFile(id),
    destroy() {alive=false;for(const controller of preflights.values())controller.abort();uppy.cancelAll();uppy.destroy();}
  };
}
