# Preparing Android phone cleanup

On Android 11 or later open **Photos → Free up space**. Auto-upload schedules preparation for selected albums on an unmetered network while charging. **Prepare now** checks outstanding uploads with receipts manually. The first pass reads contents and may take minutes. Completed batches survive closing the dialog. FileHub never initiates deletion in the background.

**Quick cleanup** checks SHA-256 on the phone and on the server and requires matching content in a recent independent backup on a different filesystem. Use a physically separate disk. Different filesystem identifiers alone cannot prove physical separation. New uploads have to wait for that backup. **Full check** is an explicit alternative that rereads phone and server bytes and can work with just one server copy. Use it only if the resulting loss of redundancy is acceptable.

The prepared list is an estimate. It is scoped to the account and destination and expires after 23 hours. At confirmation the server validates up to 500 revisions using a process-local cache of byte checks (24 hours), filesystem identity and nanosecond change times. A restart clears this cache. Changed or unavailable selections require a new check. The app scans MediaStore again for version, generation, size, date, name, album and favourite changes. If a single selected item cannot be confirmed the app submits no deletion. Android asks for the final decision.

FileHub temporarily blocks moving, trashing and replacing selected originals through its file operations for two minutes. Other programs, storage administrators and server restarts are outside this hold. Cancel a delayed prompt and recheck. Silent corruption, edits outside MediaStore or changes during Android confirmation may escape detection. Keep independent backups and verify restores.

## Server configuration

A successful FileHub-managed snapshot from the current settings within the last 36 hours enables preparation. Each file must be included in that snapshot on another volume. A global success status alone is insufficient.

For a legacy private mirror maintained by original-backup.py, an administrator can opt in to a digest inventory. Use only a trusted, root-controlled mirror that retains prior contents. Run the following after a successful verified copy using Python 3.11 or newer. Use absolute paths and keep the output directory root-owned and unwritable by the service.

```sh
python3 -IB server/scripts/cleanup-report.py /path/to/private-mirror /var/lib/filehub-backup-reports/cleanup.json --group filehub
```

The default inventory is /var/lib/filehub-backup-reports/cleanup.json. Set FILEHUB_CLEANUP_REPORT to override it. The parent of the private mirror must be on the same volume as that mirror and accessible for a directory stat by FileHub. FILEHUB_ORIGINAL_BACKUP_STATUS must point to a trusted summary containing state, checksumVerified and completed for the same successful run. The default summary is /var/lib/filehub-backup-reports/status.json. Generate a new report per backup. The optional report contains content hashes and lengths, no filenames. Keep it private. The server relies on the administrator retaining these bytes until the report expires. Invalidate the summary before taking the mirror offline or altering its contents.
