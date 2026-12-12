import { defaultOptions } from 'tus-js-client';
import { uploadFingerprint } from './media-utils.js';
import { uploadSHA256 } from './upload-preflight.js';

function sameServer(url) {
  try {
    const target = new URL(url, location.origin);
    return target.origin === location.origin && /^\/files\/[a-f0-9]{16,64}$/.test(target.pathname);
  } catch {
    return false;
  }
}

// Uppy uses the queue id as the default resume key. A selection needs its own
// row even when its filename, size and timestamp match another selection.
// Only reuse a saved upload after checking its destination AND local content.
export function createUploadSession(file, account, source, path, onResumeUnavailable) {
  const key = uploadFingerprint(file, account, source, path);
  const storage = defaultOptions.urlStorage;
  const controller = new AbortController();
  const { signal } = controller;
  let hash, resume = [];

  function digest() {
    return hash ??= uploadSHA256(file, signal).catch(cause => {
      hash = null;
      throw new Error('ERR_FILEHUB_LOCAL_READ', {cause});
    });
  }

  // Do potentially slow reads in the cancellable, concurrency-limited
  // preprocessor, before Uppy tries to resume an interrupted transfer.
  async function prepareResume() {
    resume = [];
    const saved = await storage.findUploadsByFingerprint(key);
    if (!saved.length) return;
    const sha256 = await digest();
    resume = saved.filter(item => item.sha256 === sha256 && sameServer(item.uploadUrl));
  }

  const urlStorage = {
    async findUploadsByFingerprint() { return resume; },
    async addUpload(_, item) {
      const sha256 = await digest();
      try { return await storage.addUpload(key, {...item, sha256}); }
      catch { return null; } // Private browsing or a full storage quota.
    },
    async removeUpload(id) {
      resume = [];
      try { await storage.removeUpload(id); } catch { /* Storage is optional. */ }
    },
  };

  async function verify(header) {
    if (!header('X-Filehub-Path') || header('X-Filehub-SHA256') !== await digest()) {
      throw new Error('ERR_FILEHUB_NOT_PUBLISHED');
    }
  }

  async function onAfterResponse(request, response) {
    const method = request.getMethod(), status = response.getStatus();
    const header = name => response.getHeader(name);
    if (method === 'HEAD') {
      if (status === 404 || status === 410) {
        onResumeUnavailable();
        return;
      }
      // tus-js-client otherwise starts a second session on most failed HEADs.
      if (status === 507) throw new Error('ERR_PERSONAL_QUOTA');
      if (status === 423) return;
      if (status !== 200 && status !== 204) throw new Error('ERR_FILEHUB_NOT_PUBLISHED');
      if (header('Upload-Length') !== String(file.size)) throw new Error('ERR_FILEHUB_NOT_PUBLISHED');
    }
    if (status < 200 || status >= 300) return;
    if (method === 'POST' && file.size === 0) return verify(header);
    if (method !== 'HEAD' && method !== 'PATCH') return;
    const offset = Number(header('Upload-Offset'));
    if (offset !== file.size) return;
    if (method === 'HEAD' && !header('X-Filehub-SHA256')) {
      // All bytes reached staging. Only the server can confirm publication.
      const url = request.getURL();
      if (!sameServer(url)) throw new Error('ERR_FILEHUB_NOT_PUBLISHED');
      const final = await fetch(url, {
        method:'PATCH', body:new Uint8Array(0), signal, redirect:'error',
        headers:{'Tus-Resumable':'1.0.0', 'Upload-Offset':String(offset),
          'Content-Type':'application/offset+octet-stream'},
      });
      if (final.status === 507) throw new Error('ERR_PERSONAL_QUOTA');
      if (!final.ok) throw new Error('ERR_FILEHUB_NOT_PUBLISHED');
      return verify(name => final.headers.get(name));
    }
    return verify(header);
  }

  return {
    digest, prepareResume, cancel:() => controller.abort(),
    tus:{urlStorage, onAfterResponse, onBeforeRequest:async request => {
      if (request.getMethod() === 'DELETE') return;
      if (request.getMethod() === 'POST') await digest();
      signal.throwIfAborted();
    }},
  };
}
