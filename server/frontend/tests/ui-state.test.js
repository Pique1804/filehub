import test from 'node:test';
import assert from 'node:assert/strict';
import { fileLabel, fileView, smartRule, ruleIssue, secondCoverage, deviceStatus, backupSummary } from '../src/ui-state.js';

test('folder names and hidden files stay intact, long file labels keep their suffix', () => {
  assert.deepEqual(fileLabel('.profile'), ['.profile','']);
  assert.deepEqual(fileLabel('Отчёт за год.2025.csv'), ['Отчёт за год.2025','.csv']);
  assert.deepEqual(fileLabel('project.tar.gz'), ['project','.tar.gz']);
  assert.deepEqual(fileLabel('project.tar.gz',true), ['project.tar.gz','']);
});

test('automatic density respects explicit overrides and prefers grids for media', () => {
  const f = (items,pref) => fileView(pref,items,kind=>kind);
  assert.equal(f(['image','video','document']), 'grid');
  assert.equal(f(['image','folder','document']), 'list');
  assert.equal(f(['document'],'grid'), 'grid');
  assert.equal(f(['image'],'list'), 'list');
});

test('a smart rule keeps coordinates of zero and never reuses a disabled location', () => {
  const args={query:'   ',place:{lat:0,lon:0},radiusKm:0.1};
  const rule=smartRule(args);
  assert.deepEqual(rule,{from:'',to:'',kind:'all',query:'',lat:0,lon:0,radiusKm:0.1});
  assert.equal(ruleIssue(rule),'');
  assert.equal(ruleIssue({...rule,radiusKm:undefined}),'smartInvalidRadius');
  assert.equal(ruleIssue(smartRule({...args,place:null})),'smartNeedRule');
  assert.equal(ruleIssue({...rule,from:'2026-04-04',to:'2026-04-03'}),'smartDateOrder');
  assert.equal(ruleIssue(smartRule({kind:'video'})),'');
});

test('device status distinguishes connectivity, scan and server confirmation', () => {
  const d={auto:true,checkedAt:1,errors:0,pending:0,total:10,confirmed:10};
  assert.equal(deviceStatus(d),'deviceConfirmed');
  assert.equal(deviceStatus({...d,stale:true}),'deviceStale');
  assert.equal(deviceStatus({...d,auto:false}),'deviceDisabled');
  assert.equal(deviceStatus({...d,checkedAt:0}),'deviceUnknown');
  assert.equal(deviceStatus({...d,total:-1}),'deviceUnknown');
  assert.equal(deviceStatus({...d,pending:3,errors:1}),'deviceReview');
  assert.equal(deviceStatus({...d,pending:3}),'devicePending');
  assert.equal(deviceStatus({...d,confirmed:2}),'deviceReview');
});

test('second disk coverage describes the checked sample only', () => {
  const d={secondChecked:3,second:2,secondAt:1,total:100};
  assert.deepEqual(secondCoverage(d),{confirmed:2,checked:3});
  for(const field of [{secondAt:0},{secondChecked:0},{second:-1},{second:4}]) {
    assert.equal(secondCoverage({...d,...field}),null);
  }
});

test('a successful backup from older settings is not attributed to the current setup', () => {
  const view={settings:{enabled:true},lastRun:{state:'ok'},lastRunMatchesSettings:false};
  const label=v=>backupSummary(v,'ru',key=>key);
  assert.equal(label(view),'backupWaiting');
  assert.equal(label({...view,lastRunMatchesSettings:true}),'backupState.ok');
  assert.equal(label({...view,settings:{enabled:false}}),'backupNotScheduled');
  assert.equal(label(null),'statusUnavailable');
});
