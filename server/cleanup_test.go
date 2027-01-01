package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// Exercise preparation and a 500-file confirmation on separate disposable volumes.
func TestCleanupPreparedSelection(t *testing.T) {
	dst, err := os.MkdirTemp("/dev/shm", "filehub-cleanup-")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(dst) })
	original := t.TempDir()
	sources := byName
	byName = map[string]string{"disk": original}
	prior := cleanupHolds
	cleanupHolds = map[string]time.Time{}
	t.Cleanup(func() { byName = sources; cleanupHolds = prior })
	dest, err := backupDirectoryInfo(dst)
	if err != nil {
		t.Fatal(err)
	}
	plan := backupPlan{Instance: strings.Repeat("a", 32), Destination: dest, Folders: []backupResolvedFolder{{backupFolder: backupFolder{Source: "disk", Path: "Camera"}}}}
	run := backupRun{State: "ok", Completed: time.Now().Unix(), Snapshot: "snapshot-20261121T150000123456Z"}
	backup := &managedBackup{current: backupPreferences{Run: run, LastCopy: &backupCopy{Plan: plan, Run: run}}}
	folder := filepath.Join(dst, managedBackupDirectory, plan.Instance, run.Snapshot, fmt.Sprintf("sources/%x", sha256.Sum256([]byte("disk"))))
	for _, d := range []string{folder, original} {
		if err := os.MkdirAll(filepath.Join(d, "Camera"), 0700); err != nil {
			t.Fatal(err)
		}
	}
	var items []fileReceipt
	for i := range 500 {
		body := []byte(fmt.Sprintf("test-%03d", i))
		rel := fmt.Sprintf("Camera/%d.jpg", i)
		for _, d := range []string{folder, original} {
			if err := os.WriteFile(filepath.Join(d, rel), body, 0600); err != nil {
				t.Fatal(err)
			}
		}
		items = append(items, fileReceipt{Key: fmt.Sprint(i), Path: rel, Size: int64(len(body)), SHA256: fmt.Sprintf("%x", sha256.Sum256(body))})
	}
	account := profileIdentity{username: "test", role: "user"}
	call := func(prepare bool, items []fileReceipt, code, want int) {
		t.Helper()
		body, _ := json.Marshal(receiptManifest{Source: "disk", Items: items})
		r := withProfile(httptest.NewRequest("POST", "/", bytes.NewReader(body)), account)
		w := httptest.NewRecorder()
		backup.cleanup(prepare)(w, r)
		var reply struct{ Confirmed []string }
		if w.Code != code || (code == 200 && (json.Unmarshal(w.Body.Bytes(), &reply) != nil || len(reply.Confirmed) != want)) {
			t.Fatalf("status %d confirmed %d, want %d/%d", w.Code, len(reply.Confirmed), code, want)
		}
	}
	call(false, items, 200, 0)
	call(true, items, 400, 0)
	call(true, []fileReceipt{items[0], items[0]}, 400, 0)
	for n := 0; n < 500; n += 20 {
		call(true, items[n:n+20], 200, 20)
	}
	account.username = "other"
	call(false, items[:1], 200, 0)
	account.username = "test"
	account.role = "viewer"
	call(false, items[:1], 403, 0)
	account.role = "user"
	account.folders = &folderAccess{}
	call(false, items[:1], 200, 0)
	account.folders = nil
	start := time.Now()
	call(false, items, 200, 500)
	t.Log("500 prepared files, local HTTP handler", time.Since(start))
	if !cleanupHeld(filepath.Join(original, "Camera")) || cleanupHeld(filepath.Join(original, "Camera2")) {
		t.Fatal("hold scope")
	}
	if _, err := deleteFileToTrashRecord("disk", "Camera"); !os.IsPermission(err) {
		t.Fatal("parent deletion not blocked")
	}
	for k := range cleanupHolds {
		cleanupHolds[k] = time.Now().Add(-time.Second)
	}
	if cleanupHeld(original) {
		t.Fatal("expired hold")
	}
	for i, dir := range []string{original, folder} {
		file := filepath.Join(dir, items[i].Path)
		info, err := os.Stat(file)
		if err != nil {
			t.Fatal(err)
		}
		if err = os.WriteFile(file, []byte("modified"), 0600); err != nil {
			t.Fatal(err)
		}
		if err = os.Chtimes(file, info.ModTime(), info.ModTime()); err != nil {
			t.Fatal(err)
		}
		call(false, items[i:i+2], 200, 0)
		call(true, items[i:i+1], 200, 0)
	}
	if len(cleanupHolds) > 0 {
		t.Fatal("partial result must not create a hold")
	}
	backup.current.Revision++
	call(false, items[2:3], 409, 0)
	backup.current.Revision--
	backup.current.LastCopy.Run.Completed -= 37 * 3600
	call(false, items[2:3], 409, 0)
}

func TestCleanupReportContentRequired(t *testing.T) {
	item := fileReceipt{Size: 5, SHA256: strings.Repeat("a", 64)}
	e := cleanupEvidence{report: &cleanupReport{Device: 2, Hashes: map[string]int64{}}}
	live := cleanupIdentity{Dev: 1, Size: 5}
	if _, ok := e.identity("disk", item, live); ok {
		t.Fatal("missing proof")
	}
	e.report.Hashes[item.SHA256] = item.Size
	if _, ok := e.identity("disk", item, live); !ok {
		t.Fatal("valid independent copy")
	}
	live.Dev = 2
	if _, ok := e.identity("disk", item, live); ok {
		t.Fatal("same volume")
	}
	if freshCleanup(time.Now().Add(time.Hour).Unix()) || freshCleanup(time.Now().Add(-37*time.Hour).Unix()) {
		t.Fatal("invalid clock")
	}
}
