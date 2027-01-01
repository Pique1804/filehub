# Changelog

## 1.40.34

- Android 11 and later can prepare phone cleanup during charging on an unmetered network after auto-upload. Open the list from local storage or choose Prepare now.
- Quick cleanup requires verified file contents on a separate volume. FileHub checks up to 500 selected revisions in one request before the Android prompt. Use Full check explicitly for single-copy verification.
- Upgrade the official Linux and Android 1.40.33 pair together. See [cleanup requirements](docs/cleanup.md) before enabling quick cleanup.

## 1.40.33

- The Linux installer supports upgrading the official 1.40.32 server and Android package together.

- On this day opens from the selected photo and keeps its place when the timeline refreshes. Hold to pause, swipe to navigate or pull down to close. Failed frames offer retry and skip.
- Saving files to the device shows progress and the actual outcome for each file. Retry failed saves without downloading successful files again.
- Confirm permanent deletion by name. When the server cannot confirm a trash operation, refresh the list before trying again.
- Files, recent items, memories and search distinguish load failures from empty results. Cached listings show their age and search keeps partial matches when one index is unavailable.

## 1.40.32

- FileHub checks the stored file contents before replaying an upload confirmation. This catches changes even when the file size and timestamp match.
- Android checks the destination before resuming an interrupted photo upload and rechecks the local file after a restart. Files with the same name and different contents are kept separately.
- A busy server can defer verification without losing the upload receipt. The app can retry without resending the completed file.

## 1.40.31 (Android)

- A new photo or a tap on **Sync now** can start a transfer while an earlier attempt is waiting to retry. Active transfers keep running. Wi-Fi and battery settings still apply.
- **Sync now** retries pending files from the current account and selected albums. The photo panel shows when the next automatic retry is due and refreshes the counts if a transfer finishes with copy checks still pending.

## 1.40.30

- See the last sync, pending files and errors for each phone in My devices. Enable reports separately for each Android account. The server's backup job and checks of individual phone files are shown separately.
- Pin a folder for offline use on Android. Refresh over unmetered Wi-Fi, set a storage limit and keep saved copies when a file disappears from the server.
- Preview and save private smart albums by date, location, media type or path on Android and the web. Results follow changes to the timeline and current folder access.
- Improve dark mode contrast and photo backup status, keep file actions clear of row menus, and simplify navigation and backup settings. The web file browser adapts to narrow screens and keeps extensions visible.

## 1.40.29

- Cross-volume moves verify the staged copy and stop on changes to the source. Files added while a folder is moving are preserved.
- Failed restores to personal folders keep the original trash entry available for another attempt.
- Web uploads verify the server's SHA-256 before leaving the queue. Separate files with the same name, size and timestamp keep separate queue entries. Older partial web transfers may restart once.
- Retry saving a fully transferred file after a disk error or after making space within a personal quota, without uploading all its bytes again.
- Refresh the loaded photo timeline when another device deletes photos or uploads more than one page.
- Android keeps batch actions tied to the selected paths, skips retries for unavailable media and lets you review more cleanup candidates while protecting favorites.

## 1.40.28

- Keep login attempts bounded while allowing new users to sign in even when the limiter is full.
- Allow the OCR worker to read the pending queue with one available database connection.
- Remove stale photo and share metadata when trash is permanently purged. Keep retained file versions under their own policy.
- Close trash and stop connection polling when leaving the web session. Keep the Android photo dialog open as more photos load.
- Put the public `install.sh` beside each packaged release archive. Add a regression test for restoring a database over an existing installation.

## 1.40.27

- Fix SQLite connection contention in albums and OCR status. Keep trashed items out of active photo jobs, public album covers and favorites.
- Harden resumable upload ownership, PDF previews, password change throttling and trusted proxy client addresses.
- Fix actions on the photo map, malformed web routes, clipboard fallback, preview shortcuts and fractional profile quotas.
- Keep Android sessions across proxy cookie changes, recover background transfers on Android 12+, and load photo viewer pages on demand.
- Drain HTTP requests during shutdown and use private space beside the database for manual exports.
- Add opt-in retention via `FILEHUB_VERSION_RETENTION_DAYS`. Existing version history is retained by default.

## 1.40.26

- Generate thumbnails for camera JPEGs up to 200 megapixels, including high-resolution Samsung photos.
- Include the image decoder in the default Docker Compose build.
- The installer includes the existing signed Android 1.40.25 APK.

## 1.40.25

- Fix Android background photo backup failing on Android 12+ (including Samsung One UI) when `BackupWorker` runs while the app is closed and `setForeground` throws `ForegroundServiceStartNotAllowedException`.

## 1.40.24

- Automatically refresh the web Photos timeline in the background when new uploads arrive (every 5 seconds and on tab focus) without resetting loaded scroll pages.
- Wake the server media worker immediately after TUS upload completion and pre-warm the grid thumbnail right away instead of sleeping up to 5 seconds.
- Increase concurrent Android photo upload lanes from 2 to 4.

## 1.40.23

- Allow Android manual and background photo backup over trusted home Wi-Fi HTTP
  (direct local subnet without a proxy), while keeping HTTPS required on untrusted
  or mobile networks.
- Show immediate sync status feedback when tapping Sync now in the Android gallery.
- Checkpoint SQLite WAL hourly and compress daily database snapshots with gzip
  while keeping rotation compatible with existing `.db` backups.
- Add Content-Security-Policy and X-Frame-Options headers for the web SPA,
  a GitHub CI workflow, a root `Makefile`, and an optional `caddy` HTTPS profile
  in `compose.yaml`.

## 1.40.22

- Revoke album links in the web gallery and Android. Share albums again if
  their links were created by an earlier release.
- Android background photo backup requires a trusted HTTPS connection. Manual
  file access and uploads remain available over trusted home HTTP.
- FileHub preserves a consistent SQLite snapshot before restoring the catalogue
  and asks for recovery if a configured installation loses its database.
- The Linux installer checks storage identity and supports upgrading official
  1.40.20 and 1.40.21 installations. The archive includes the English setup guide,
  FAQ and Android screenshot gallery.

## 1.40.21 · installer revision 1

- Open the private setup link printed at the end of installation.
- Select multiple disks with checkboxes, expand their folder trees and see
  when more folders are available by scrolling.
- Choose an existing or empty photo folder, or finish setup without photos.
- Add disks and photo folders later from the storage settings.
- Configure the optional photo search service for your own host and network.

## 1.40.21

- Refresh Android photo libraries with more than 50,000 items. Large refreshes preserve the last complete cache until every page arrives.
- Offline downloads wait for network access and automatically retry temporary failures. A retry starts the download from the beginning.

## 1.40.20

- Install the Linux server, embedded web app and signed Android APK from one verified archive.
- Upgrade an official Linux 1.40.1 installation with a disk-space check and a private SQLite recovery snapshot.
- Build a Compose image with optional LibreOffice previews and libvips image processing.
- Browse web photos with adjustable tile density. Search by photo content when local indexing is enabled.
- Restore or permanently delete selected trash items, sort lists by headers, and move or copy files by dragging or using keyboard shortcuts.
- See file owners, backup status and storage quota information where supported.

## Android 1.40.14

- A Downloads screen in Files and Videos shows the offline download queue, bytes received and failures.
- Offline saves continue when leaving the player. You can cancel a transfer or retry it from Downloads.
- Open saved videos in the native player without contacting the server. Saved documents can open in a compatible app on the device.

## Android 1.40.13

- Movie and series artwork, descriptions and manual TMDB matching in the video catalog.
- Administrator-only TMDB configuration in native Settings.
- Touch-friendly photo selection, move to a folder, add to an album and confirmed trash actions.

## Web and server updates

- User invitations, folder permissions and personal upload destinations enforced across clients.
- File lists and tiles with previews and menus in folders, recent files and search.
- Trigram filename search and type, extension, date, size and storage filters.
- Photo context menus and multi-selection, with places inside Photos.
- Movie and series library with viewing progress, local artwork and optional TMDB lookups.
- Dedicated settings page, compact storage shortcuts and document previews.

## Android 1.40.8

- Size the immersive playback window to the whole display so the app's tabs
  and background cannot show around its edges.

## 1.40.7

- Use the entire screen for video. Controls appear over the picture and hide
  automatically. Double tap either side to skip, or pick an episode from its
  season without leaving the player.
- Set playback speed and picture sizing. Android exposes audio and subtitle
  selection when the player can read those tracks.

## 1.40.6

- Use a dedicated video player in the web and Android apps. Browse episodes,
  switch to the next episode, seek through AVI and resume across devices.
- Use local posters and NFO descriptions, with video frames as artwork when
  no poster exists. Server operators can opt in to TVmaze series lookups by
  setting `FILEHUB_TVMAZE=1` in the server environment.

## 1.40.5

- Browse movies and series in the Videos section on web and Android. Choose
  existing folders for the library and continue watching across devices.
- Open AVI and other legacy videos through the compatible stream when FFmpeg
  is available on the server.

## 1.40.4

- Switch the web and Android interface among English, Russian and the system
  language. An Android device check confirmed that a running backup continues
  through a language change.
- Configure scheduled server backups from the web settings, including the folders,
  destination and schedule. Backups are opt-in.
- Review verified Android backup files before cleanup and select the files to
  remove. The system confirmation preserves all originals on cancel and
  removes only selected files on confirmation.
- Install Filehub with Docker Compose using ordinary host folders.
- Filter file search by storage, type, size and modification date.
- Reuse a verified upload of the same file to the same folder. The web also
  explains how to resume after reloading, and administrators can cancel incomplete
  transfers.
- Upload folder trees, choose a destination storage, and retry the failed items
  from a batch.
- Receive files through upload-only links with a size limit and expiration.
- Review the largest folders, storage usage categories and exact file duplicates.
- Keep files uploaded by Windows Explorer when WebDAV cannot change optional
  Windows file properties.

## Android 1.40.3

- Retain file and photo tabs and page the local photo timeline.
- Refresh cached screens after backup and photo permission changes.
- Fix preview memory use and cache closing on Android 8 and 9.

[Compatibility and verification](docs/release-verification-android-1.40.3.md)

## Server 1.40.2 and the media update

- Browse geotagged photos on the Places map in the web and Android clients.
- Browse large photo timelines in pages and zoom photos in the web viewer.
- Search for text recognized in photos and manage pausable web uploads.

[Usage](docs/maps-and-media.md) · [Verification](docs/release-verification-1.40.2.md)

## 1.40.1

- Install from ready-made Linux packages and configure storage from the setup wizard.
- Use the optional Proxmox storage adapter to attach existing filesystems.
- Apply the account, original-file and backup-receipt fixes included in this preview.

[Installation](docs/installation.md) · [Verification](docs/release-verification-1.40.1.md)
