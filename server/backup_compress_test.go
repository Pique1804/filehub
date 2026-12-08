package main

import (
	"bytes"
	"compress/gzip"
	"database/sql"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestRestorePreservesTheExistingWALDatabase(t *testing.T) {
	path := filepath.Join(t.TempDir(), "index.db")
	t.Setenv("FILEHUB_DB", path)
	previous := db
	t.Cleanup(func() { db = previous })
	var err error
	db, err = sql.Open("sqlite", "file:"+path+"?_pragma=journal_mode(WAL)")
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if _, err := db.Exec(`CREATE TABLE files(name,path,source,isdir,size,mtime);
		CREATE TABLE albums(id,name,created);
		CREATE TABLE users(username,pwhash,role,created);
		INSERT INTO users VALUES('fixture', '$2b$' || hex(zeroblob(28)), 'admin', 0);
		INSERT INTO albums VALUES(1,'backup',0)`); err != nil {
		t.Fatal(err)
	}
	backup := httptest.NewRecorder()
	handleBackup(backup, httptest.NewRequest(http.MethodGet, "/api/admin/backup", nil))
	if backup.Code != http.StatusOK {
		t.Fatalf("backup failed: %d %s", backup.Code, backup.Body)
	}
	if _, err := db.Exec("UPDATE albums SET name='current' WHERE id=1"); err != nil {
		t.Fatal(err)
	}
	restore := httptest.NewRecorder()
	handleRestore(restore, httptest.NewRequest(http.MethodPost, "/api/admin/restore", bytes.NewReader(backup.Body.Bytes())))
	if restore.Code != http.StatusOK {
		t.Fatalf("restore staging failed: %d %s", restore.Code, restore.Body)
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	if err := applyPendingRestore(path); err != nil {
		t.Fatal(err)
	}
	for file, want := range map[string]string{path: "backup", path + ".pre-restore": "current"} {
		check, err := sql.Open("sqlite", "file:"+file+"?mode=ro")
		if err != nil {
			t.Fatal(err)
		}
		var got string
		err = check.QueryRow("SELECT name FROM albums WHERE id=1").Scan(&got)
		check.Close()
		if err != nil || got != want {
			t.Fatalf("%s: got %q (%v), want %q", file, got, err, want)
		}
	}
	if _, err := os.Stat(path + ".restore"); !os.IsNotExist(err) {
		t.Fatalf("staged database was not consumed: %v", err)
	}
}

func TestRunDailyBackupCompressesAndValidates(t *testing.T) {
	dir := t.TempDir()
	dbFile := filepath.Join(dir, "index.db")
	origDB := db
	var err error
	db, err = sql.Open("sqlite", "file:"+filepath.ToSlash(dbFile)+"?_pragma=journal_mode(WAL)")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		db.Close()
		db = origDB
	})
	if _, err := db.Exec(`CREATE TABLE sample(id INTEGER PRIMARY KEY, val TEXT); INSERT INTO sample(val) VALUES('ok');`); err != nil {
		t.Fatal(err)
	}

	backupDir := filepath.Join(dir, "backups")
	runDailyBackup(backupDir, 7)

	dst := filepath.Join(backupDir, "filehub-"+time.Now().Format("2006-01-02")+".db.gz")
	f, err := os.Open(dst)
	if err != nil {
		t.Fatalf("expected compressed backup at %s: %v", dst, err)
	}
	defer f.Close()

	gz, err := gzip.NewReader(f)
	if err != nil {
		t.Fatal(err)
	}
	defer gz.Close()

	restored := filepath.Join(dir, "restored.db")
	out, err := os.Create(restored)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := io.Copy(out, gz); err != nil {
		out.Close()
		t.Fatal(err)
	}
	out.Close()

	checkDB, err := sql.Open("sqlite", "file:"+filepath.ToSlash(restored)+"?mode=ro")
	if err != nil {
		t.Fatal(err)
	}
	defer checkDB.Close()
	var got string
	if err := checkDB.QueryRow(`SELECT val FROM sample WHERE id=1`).Scan(&got); err != nil || got != "ok" {
		t.Fatalf("restored DB value = %q, err = %v", got, err)
	}
}

func TestRotateBackupsHandlesMixedFormats(t *testing.T) {
	dir := t.TempDir()
	for _, name := range []string{
		"filehub-2026-11-20.db",
		"filehub-2026-11-21.db",
		"filehub-2026-11-22.db.gz",
		"filehub-2026-11-23.db.gz",
		"unrelated.txt",
	} {
		if err := os.WriteFile(filepath.Join(dir, name), []byte("x"), 0o600); err != nil {
			t.Fatal(err)
		}
	}

	rotateBackups(dir, 2)

	for _, gone := range []string{"filehub-2026-11-20.db", "filehub-2026-11-21.db"} {
		if _, err := os.Stat(filepath.Join(dir, gone)); !os.IsNotExist(err) {
			t.Fatalf("expected %s to be pruned", gone)
		}
	}
	for _, kept := range []string{"filehub-2026-11-22.db.gz", "filehub-2026-11-23.db.gz", "unrelated.txt"} {
		if _, err := os.Stat(filepath.Join(dir, kept)); err != nil {
			t.Fatalf("expected %s to remain: %v", kept, err)
		}
	}
}
