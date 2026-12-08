// Database backup & restore. index.db holds the irreplaceable state — users,
// shares, albums, favorites, photo EXIF/GPS and the (slow-to-rebuild) OCR text —
// with no export path before this. We use `VACUUM INTO`, SQLite's online-backup
// primitive: it writes a consistent, compacted snapshot even while the DB is live
// with WAL, so no downtime and no torn copy.
package main

import (
	"compress/gzip"
	"database/sql"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"
)

func dbPath() string { return env("FILEHUB_DB", "/opt/filehub/index.db") }

// sqlQuote escapes a path for inlining into a VACUUM INTO statement. The path is
// always server-controlled (temp/backup dir), never user input, but be safe anyway.
func sqlQuote(s string) string { return "'" + strings.ReplaceAll(s, "'", "''") + "'" }

// vacuumInto writes a consistent snapshot of the live DB to an empty destination.
func vacuumInto(dst string) error {
	if db == nil {
		return fmt.Errorf("db not ready")
	}
	_, err := db.Exec("VACUUM INTO " + sqlQuote(dst))
	return err
}

// handleBackup streams a fresh consistent snapshot as a download (admin only).
func handleBackup(w http.ResponseWriter, r *http.Request) {
	dir, err := os.MkdirTemp(filepath.Dir(dbPath()), ".filehub-backup-*")
	if err != nil {
		http.Error(w, "could not prepare backup", http.StatusInternalServerError)
		return
	}
	defer os.RemoveAll(dir)
	tmp := filepath.Join(dir, "index.db")
	if err := vacuumInto(tmp); err != nil {
		http.Error(w, "backup failed: "+err.Error(), http.StatusInternalServerError)
		return
	}
	f, err := os.Open(tmp)
	if err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	defer f.Close()
	name := "filehub-backup-" + time.Now().Format("2006-01-02") + ".db"
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Content-Disposition", `attachment; filename="`+name+`"`)
	if st, e := f.Stat(); e == nil {
		w.Header().Set("Content-Length", strconv.FormatInt(st.Size(), 10))
	}
	io.Copy(w, f)
}

// handleRestore accepts an uploaded .db (raw request body), validates it, and
// STAGES it as <db>.restore. Swapping a live SQLite file in place is unsafe (the
// server holds it open), so the actual swap happens on the next startup via
// applyPendingRestore. Responds telling the admin to restart.
func handleRestore(w http.ResponseWriter, r *http.Request) {
	const maxRestoreBytes int64 = 2 << 30 // current DB is well below this; protects rootfs
	if r.ContentLength > maxRestoreBytes {
		http.Error(w, "backup too large", http.StatusRequestEntityTooLarge)
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxRestoreBytes)
	stage := dbPath() + ".restore"
	out, err := os.CreateTemp(filepath.Dir(stage), ".restore-*.db")
	if err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	tmp := out.Name()
	defer os.Remove(tmp)
	if _, err := io.Copy(out, r.Body); err != nil {
		out.Close()
		http.Error(w, "upload failed: "+err.Error(), http.StatusInternalServerError)
		return
	}
	syncErr := out.Sync()
	closeErr := out.Close()
	if syncErr != nil || closeErr != nil {
		http.Error(w, "could not save database", http.StatusInternalServerError)
		return
	}
	if err := validateSQLite(tmp); err != nil {
		http.Error(w, "not a valid filehub database: "+err.Error(), http.StatusBadRequest)
		return
	}
	if err := os.Rename(tmp, stage); err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	log.Printf("filehub: restore staged at %s — will apply on next restart", stage)
	writeJSON(w, map[string]any{"ok": true, "staged": true, "message": "База принята. Перезапусти сервер, чтобы применить восстановление."})
}

// validateSQLite opens path read-only and runs a quick integrity check so we never
// stage a corrupt/foreign file over the live DB.
func validateSQLite(path string) error {
	uri := url.URL{Scheme: "file", Path: filepath.ToSlash(path), RawQuery: "mode=ro&immutable=1"}
	d, err := sql.Open("sqlite", uri.String())
	if err != nil {
		return err
	}
	defer d.Close()
	var res string
	if err := d.QueryRow("PRAGMA integrity_check").Scan(&res); err != nil {
		return err
	}
	if res != "ok" {
		return fmt.Errorf("integrity_check: %s", res)
	}
	for _, query := range []string{
		`SELECT name,path,source,isdir,size,mtime FROM files LIMIT 0`,
		`SELECT id,name,created FROM albums LIMIT 0`,
		`SELECT username,pwhash,role,created FROM users LIMIT 0`,
	} {
		rows, err := d.Query(query)
		if err != nil {
			return fmt.Errorf("incompatible FileHub table schema: %w", err)
		}
		rows.Close()
	}
	var admin string
	if err := d.QueryRow(`SELECT username FROM users WHERE role='admin'
		AND length(pwhash)=60 AND substr(pwhash,1,4) IN ('$2a$','$2b$','$2y$') LIMIT 1`).Scan(&admin); err != nil || admin == "" {
		return fmt.Errorf("missing FileHub administrator")
	}
	return nil
}

// applyPendingRestore runs BEFORE initSearch opens the DB. If a validated restore
// file is staged, it replaces index.db (and drops the stale -wal/-shm) so the
// server comes up on the restored data.
func applyPendingRestore(path string) error {
	stage := path + ".restore"
	if _, err := os.Stat(stage); os.IsNotExist(err) {
		return nil
	} else if err != nil {
		return err
	}
	if err := validateSQLite(stage); err != nil {
		return fmt.Errorf("invalid staged database: %w", err)
	}
	if _, err := os.Stat(path); err == nil {
		if err := snapshotBeforeRestore(path); err != nil {
			return err
		}
	} else if !os.IsNotExist(err) {
		return err
	}
	for _, suffix := range []string{"-wal", "-shm"} {
		if err := os.Remove(path + suffix); err != nil && !os.IsNotExist(err) {
			return err
		}
	}
	if err := os.Rename(stage, path); err != nil {
		return err
	}
	log.Printf("filehub: restore applied from staged backup")
	return nil
}

func snapshotBeforeRestore(path string) error {
	uri := url.URL{Scheme: "file", Path: filepath.ToSlash(path), RawQuery: "mode=rw"}
	current, err := sql.Open("sqlite", uri.String())
	if err != nil {
		return err
	}
	defer current.Close()
	current.SetMaxOpenConns(1)
	snapshot, err := os.CreateTemp(filepath.Dir(path), ".pre-restore-*.db")
	if err != nil {
		return err
	}
	tmp := snapshot.Name()
	defer os.Remove(tmp)
	if err := snapshot.Close(); err != nil {
		return err
	}
	if _, err := current.Exec("VACUUM INTO " + sqlQuote(tmp)); err != nil {
		return err
	}
	var busy, frames, checkpointed int
	if err = current.QueryRow("PRAGMA wal_checkpoint(TRUNCATE)").Scan(&busy, &frames, &checkpointed); err != nil {
		return err
	}
	if busy != 0 || frames != checkpointed {
		return fmt.Errorf("database could not checkpoint before restore")
	}
	if err = current.Close(); err != nil {
		return err
	}
	if err = validateSQLite(tmp); err != nil {
		return fmt.Errorf("invalid pre-restore snapshot: %w", err)
	}
	return os.Rename(tmp, path+".pre-restore")
}

// checkpointWAL folds WAL frames back into the main database file so the -wal
// file stays bounded between full reindexes.
func checkpointWAL() {
	if db == nil {
		return
	}
	dbWriteMu.Lock()
	defer dbWriteMu.Unlock()
	if _, err := db.Exec(`PRAGMA wal_checkpoint(TRUNCATE);`); err != nil {
		log.Printf("filehub: wal checkpoint: %v", err)
	}
}

func walCheckpointSweep(interval time.Duration) {
	if interval <= 0 {
		interval = time.Hour
	}
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for range ticker.C {
		checkpointWAL()
	}
}

// backupSweep writes a daily snapshot to the backup dir (big disk by default) and
// keeps the newest keepN. Mirrors the trash-sweep goroutine.
func backupSweep(enabled func() bool) {
	dir := env("FILEHUB_BACKUP_DIR", filepath.Join(filepath.Dir(env("FILEHUB_DB", "/var/lib/filehub/index.db")), "db-backups"))
	const keepN = 7
	time.Sleep(20 * time.Minute) // let boot-time reindex/prewarm settle first
	for enabled() {
		runDailyBackup(dir, keepN)
		time.Sleep(24 * time.Hour)
	}
}

func compressFileGzip(src, dst string) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()

	out, err := os.OpenFile(dst, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return err
	}
	gz := gzip.NewWriter(out)
	if _, err := io.Copy(gz, in); err != nil {
		gz.Close()
		out.Close()
		return err
	}
	if err := gz.Close(); err != nil {
		out.Close()
		return err
	}
	if err := out.Sync(); err != nil {
		out.Close()
		return err
	}
	return out.Close()
}

func runDailyBackup(dir string, keepN int) {
	if db == nil {
		return
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		log.Printf("filehub: backup dir: %v", err)
		return
	}
	dayPrefix := "filehub-" + time.Now().Format("2006-01-02")
	dst := filepath.Join(dir, dayPrefix+".db.gz")
	legacyDst := filepath.Join(dir, dayPrefix+".db")
	if _, err := os.Stat(dst); err == nil {
		return // already have today's compressed snapshot
	}
	if _, err := os.Stat(legacyDst); err == nil {
		return // already have today's legacy snapshot
	}

	checkpointWAL()

	rawTmp := filepath.Join(dir, dayPrefix+".raw.tmp")
	gzTmp := dst + ".tmp"
	os.Remove(rawTmp)
	os.Remove(gzTmp)
	defer os.Remove(rawTmp)

	if err := vacuumInto(rawTmp); err != nil {
		log.Printf("filehub: daily backup failed: %v", err)
		return
	}
	if err := compressFileGzip(rawTmp, gzTmp); err != nil {
		log.Printf("filehub: backup compress failed: %v", err)
		os.Remove(gzTmp)
		return
	}
	if err := os.Rename(gzTmp, dst); err != nil {
		log.Printf("filehub: backup rename: %v", err)
		os.Remove(gzTmp)
		return
	}
	log.Printf("filehub: daily backup written to %s", dst)
	rotateBackups(dir, keepN)
}

func isDailyBackupName(name string) bool {
	if !strings.HasPrefix(name, "filehub-") {
		return false
	}
	return strings.HasSuffix(name, ".db") || strings.HasSuffix(name, ".db.gz")
}

func rotateBackups(dir string, keepN int) {
	if keepN <= 0 {
		return
	}
	ents, err := os.ReadDir(dir)
	if err != nil {
		return
	}
	var names []string
	for _, e := range ents {
		if !e.IsDir() && isDailyBackupName(e.Name()) {
			names = append(names, e.Name())
		}
	}
	// Sort by date stem so mixed legacy .db and compressed .db.gz rotate chronologically.
	sort.Slice(names, func(i, j int) bool {
		si := strings.TrimSuffix(names[i], ".gz")
		sj := strings.TrimSuffix(names[j], ".gz")
		if si != sj {
			return si < sj
		}
		return names[i] < names[j]
	})
	for i := 0; i < len(names)-keepN; i++ {
		os.Remove(filepath.Join(dir, names[i]))
	}
}
