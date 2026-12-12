import test from 'node:test';
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {setTimeout as delay} from 'node:timers/promises';
import {defaultOptions} from 'tus-js-client';
import {createUploadManager} from '../src/upload-manager.js';
import {createUploadSession} from '../src/upload-session.js';

const hash = data => createHash('sha256').update(data).digest('hex');
const file = data => new File([data], 'photo.jpg', {lastModified:100});
const origin = 'https://example.invalid', uploadUrl = origin + '/files/0000000000000001';
const session = (data = 'AAAA') => createUploadSession(file(data), 'owner', 'A', 'photos', () => {});
const response = (status, headers) => ({
  getStatus:() => status, getHeader:key => headers[key] ?? null, getBody:() => '',
  getUnderlyingObject:() => ({getResponseHeader:key => headers[key] ?? null}),
});
const request = method => ({getURL:() => uploadUrl, getMethod:() => method});
const full = {'Upload-Offset':'4','Upload-Length':'4'};
const receipt = data => ({'X-Filehub-Path':'photos/photo.jpg','X-Filehub-SHA256':hash(data)});

test.beforeEach(t => {
  globalThis.location = {origin};
  t.after(() => { delete globalThis.location; });
});

test('only an exact local revision can resume an interrupted upload', async t => {
  const saved = [];
  t.mock.method(defaultOptions.urlStorage, 'addUpload', async (key, item) => saved.push({key,item}));
  t.mock.method(defaultOptions.urlStorage, 'findUploadsByFingerprint',
    async key => saved.filter(entry => entry.key === key).map(entry => entry.item));
  await session().tus.urlStorage.addUpload('old-row', {uploadUrl});
  const same = session(), other = session('BBBB');
  await same.prepareResume();
  await other.prepareResume();
  assert.equal((await same.tus.urlStorage.findUploadsByFingerprint('new-row'))[0].uploadUrl, uploadUrl);
  assert.deepEqual(await other.tus.urlStorage.findUploadsByFingerprint('old-row'), []);
});

test('zero-byte files and final chunks require a matching server confirmation', async () => {
  const check = session().tus.onAfterResponse;
  await check(request('PATCH'), response(204, {'Upload-Offset':'2'}));
  for (const invalid of [{}, receipt('BBBB'), {'X-Filehub-SHA256':hash('AAAA')}]) {
    await assert.rejects(check(request('PATCH'),response(204,{...full,...invalid})), /NOT_PUBLISHED/);
  }
  await check(request('PATCH'),response(204,{...full,...receipt('AAAA')}));
  const empty = session('').tus.onAfterResponse;
  await assert.rejects(empty(request('POST'),response(201,{})), /NOT_PUBLISHED/);
  await empty(request('POST'),response(201,receipt('')));
});

test('quota after the last byte keeps the same session for an empty PATCH retry', async t => {
  const check = session().tus.onAfterResponse;
  const retry = t.mock.method(globalThis, 'fetch', async (url, options) => {
    assert.equal(url, uploadUrl);
    assert.equal(options.method, 'PATCH');
    assert.equal(options.body.byteLength, 0);
    assert.equal(options.headers['Upload-Offset'], '4');
    assert.equal(options.headers['Tus-Resumable'], '1.0.0');
    return new Response(null,{status:204,headers:receipt('AAAA')});
  });
  await assert.rejects(check(request('HEAD'),response(507,{})), /PERSONAL_QUOTA/);
  await check(request('HEAD'),response(200,full));
  assert.equal(retry.mock.callCount(),1);
});

test('Uppy keeps the failed row and uploads the other file with identical metadata', async t => {
  const sent = [], completed = [], calls = [];
  let queue = [], allowRetry = false;
  t.mock.method(defaultOptions.httpStack, 'createRequest', (method, url) => {
    const headers = {};
    return {
      getMethod:() => method, getURL:() => url, getUnderlyingObject:() => ({}),
      setHeader(key,value) {headers[key]=value;}, getHeader:key => headers[key] ?? null,
      setProgressHandler() {}, async abort() {},
      async send(body) {
        calls.push(method);
        if (method === 'POST') return response(201,{Location:uploadUrl});
        if (method === 'HEAD') return response(200,full);
        const bytes = await body.text();
        sent.push(bytes);
        if (bytes === 'AAAA') return response(500,{});
        return response(204,{...full,...receipt(bytes)});
      },
    };
  });
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    if (url === '/api/upload/preflight') return new Response(null, {status:204});
    assert.equal(url,uploadUrl);
    assert.equal(options.method,'PATCH');
    return allowRetry ? new Response(null,{status:204,headers:receipt('AAAA')}) : new Response(null,{status:500});
  });
  const manager = createUploadManager('owner', rows => {queue = rows;}, item => completed.push(item.id));
  t.after(() => manager.destroy());
  assert.equal(manager.add([file('AAAA'),file('BBBB')],'A','photos'),0);
  assert.equal(new Set(queue.map(row => row.id)).size,2);
  const deadline = Date.now()+3000;
  while (Date.now()<deadline && !(queue.length===1 && queue[0].error && completed.length===1)) await delay(10);
  assert.deepEqual(sent.sort(),['AAAA','BBBB']);
  assert.equal(completed.length,1);
  assert.equal(queue.length,1);
  assert.match(queue[0].error,/NOT_PUBLISHED/);
  allowRetry = true;
  await manager.retry(queue[0].id);
  assert.equal(completed.length,2);
  assert.equal(calls.filter(method => method==='POST').length,2);
  assert.equal(sent.length,2);
  assert.ok(queue.every(row => row.done));
});
