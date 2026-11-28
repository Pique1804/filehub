import { preferences } from './preferences.js';

const SORT_KEYS = new Set(['name', 'size', 'mtime']);

/** Load saved folder sort settings from browser preferences. */
export function readFolderSort() {
  const savedKey = preferences.getItem('fh_sortk');
  return {
    key: SORT_KEYS.has(savedKey) ? savedKey : 'name',
    order: preferences.getItem('fh_sorto') === 'desc' ? 'desc' : 'asc',
  };
}

/** Persist folder sort settings into browser preferences. */
export function saveFolderSort({ key, order }) {
  preferences.setItem('fh_sortk', key);
  preferences.setItem('fh_sorto', order);
}

/** Compute next sort state when clicking a column/header. */
export function nextSort(current, key) {
  const order = current.key === key
    ? (current.order === 'asc' ? 'desc' : 'asc')
    : (key === 'mtime' ? 'desc' : 'asc');
  return { key, order };
}

/** Sort file/folder entries deterministically with optional folder grouping. */
export function sortEntries(items, { key, order }, foldersFirst = false) {
  const rows = items.map(item => ({ item, name: item.name.toLowerCase() }));
  rows.sort((a, b) => {
    if (foldersFirst && a.item.isDir !== b.item.isDir) return a.item.isDir ? -1 : 1;
    const byName = (a.name > b.name) - (a.name < b.name);
    const primary = key === 'size' ? a.item.size - b.item.size
      : key === 'mtime' ? a.item.modTime - b.item.modTime : byName;
    return primary * (order === 'desc' ? -1 : 1) || byName;
  });
  return rows.map(row => row.item);
}
