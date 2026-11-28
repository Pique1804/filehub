package main

import (
	"compress/gzip"
	"database/sql"
	"io"
	"os"
	"path/filepath"
	"testing"
	"time"
)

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
