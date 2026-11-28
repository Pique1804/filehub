import test from 'node:test';
import assert from 'node:assert/strict';
import { nextSort, sortEntries } from '../src/sort-utils.js';

test('nextSort toggles existing key and defaults mtime to desc', () => {
  assert.deepEqual(nextSort({ key: 'name', order: 'asc' }, 'name'), { key: 'name', order: 'desc' });
  assert.deepEqual(nextSort({ key: 'name', order: 'asc' }, 'mtime'), { key: 'mtime', order: 'desc' });
  assert.deepEqual(nextSort({ key: 'name', order: 'asc' }, 'size'), { key: 'size', order: 'asc' });
});

test('sortEntries keeps folders first when requested and sorts stably by name', () => {
  const items = [
    { name: 'b.txt', isDir: false, size: 10, modTime: 100 },
    { name: 'Docs', isDir: true, size: 0, modTime: 50 },
    { name: 'a.txt', isDir: false, size: 20, modTime: 200 },
  ];
  const bySizeDesc = sortEntries(items, { key: 'size', order: 'desc' }, true);
  assert.deepEqual(bySizeDesc.map(i => i.name), ['Docs', 'a.txt', 'b.txt']);
});
