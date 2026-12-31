package main

import (
	"crypto/sha256"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestMoveRejectsTreeChangesBeforePublication(t *testing.T) {
	for _, change := range []string{"added", "edited", "replaced", "appended"} {
		t.Run(change, func(t *testing.T) {
			root := t.TempDir()
			src, dst := filepath.Join(root, "origin"), filepath.Join(root, "target")
			if err := os.Mkdir(src, 0700); err != nil {
				t.Fatal(err)
			}
			file := filepath.Join(src, "first")
			write := func(name, data string) {
				t.Helper()
				if err := os.WriteFile(name, []byte(data), 0600); err != nil {
					t.Fatal(err)
				}
			}
			write(file, "original")
			plan, err := captureMove(src)
			if err != nil {
				t.Fatal(err)
			}
			// Inject the external write after the staged copy has been made.
			err = copyPathBeforePublish(src, dst, func(staged string) error {
				switch change {
				case "added":
					write(filepath.Join(src, "late"), "new")
				case "edited":
					write(file, "modified")
					if err := os.Chtimes(file, time.Time{}, plan[1].source.ModTime()); err != nil {
						t.Fatal(err)
					}
				case "replaced":
					replacement := filepath.Join(root, "replacement")
					write(replacement, "original")
					if err := os.Rename(replacement, file); err != nil {
						t.Fatal(err)
					}
				case "appended":
					write(file, "original plus new bytes")
				}
				return plan.verify(src, staged)
			}, false)
			if !errors.Is(err, errMoveChanged) {
				t.Fatalf("changed source published: %v", err)
			}
			if _, err := os.Stat(dst); !os.IsNotExist(err) {
				t.Fatalf("unexpected destination after conflict: %v", err)
			}
			if _, err := os.Stat(file); err != nil {
				t.Fatal(err)
			}
		})
	}
}

func TestMoveCleanupPreservesLateEntries(t *testing.T) {
	base := t.TempDir()
	src, dst := filepath.Join(base, "origin"), filepath.Join(base, "target")
	if err := os.Mkdir(src, 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(src, "a"), []byte("first"), 0600); err != nil {
		t.Fatal(err)
	}
	plan, err := captureMove(src)
	if err != nil {
		t.Fatal(err)
	}
	if err := copyPathBeforePublish(src, dst, func(staged string) error { return plan.verify(src, staged) }, false); err != nil {
		t.Fatal(err)
	}
	late := filepath.Join(src, "late")
	if err := os.WriteFile(late, []byte("new"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := plan.removeCopied(src, dst); !errors.Is(err, errMoveChanged) {
		t.Fatalf("expected move conflict, got %v", err)
	}
	if data, err := os.ReadFile(late); err != nil || string(data) != "new" {
		t.Fatalf("late data lost: %q, %v", data, err)
	}
}

func TestMoveKeepsChangedBytesWithSameTimestamp(t *testing.T) {
	base := t.TempDir()
	src, dst := filepath.Join(base, "origin"), filepath.Join(base, "target")
	if err := os.WriteFile(src, []byte("first"), 0600); err != nil {
		t.Fatal(err)
	}
	plan, err := captureMove(src)
	if err != nil {
		t.Fatal(err)
	}
	if err := copyPathBeforePublish(src, dst, func(staged string) error { return plan.verify(src, staged) }, false); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(src, []byte("other"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Chtimes(src, time.Time{}, plan[0].source.ModTime()); err != nil {
		t.Fatal(err)
	}
	if err := plan.removeCopied(src, dst); !errors.Is(err, errMoveChanged) {
		t.Fatalf("expected move conflict, got %v", err)
	}
	if data, err := os.ReadFile(src); err != nil || string(data) != "other" {
		t.Fatalf("changed file lost: %q, %v", data, err)
	}
}

func TestMoveRecoveryWhenSourceNameIsReused(t *testing.T) {
	base := t.TempDir()
	src := filepath.Join(base, "original")
	old := filepath.Join(base, ".filehub-move-123", "original")
	if err := os.Mkdir(filepath.Dir(old), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(src, []byte("new"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(old, []byte("held"), 0600); err != nil {
		t.Fatal(err)
	}
	if !errors.Is(restoreMoveSource(old, src, errMoveChanged), errMoveChanged) {
		t.Fatal("expected conflict")
	}
	for name, want := range map[string]string{"original": "new", "FileHub-recovery-123": "held"} {
		if data, err := os.ReadFile(filepath.Join(base, name)); err != nil || string(data) != want {
			t.Fatalf("missing %s: %q, %v", name, data, err)
		}
	}
}

func TestCrossVolumeMoveKeepsUploadReceiptCurrent(t *testing.T) {
	origin := maintenanceFixture(t)
	destination, err := os.MkdirTemp("/dev/shm", "filehub-move-")
	if err != nil {
		t.Skipf("independent test volume unavailable: %v", err)
	}
	t.Cleanup(func() { os.RemoveAll(destination) })
	originInfo, err := backupDirectoryInfo(origin)
	if err != nil {
		t.Fatal(err)
	}
	destInfo, err := backupDirectoryInfo(destination)
	if err != nil {
		t.Fatal(err)
	}
	if originInfo.Device == destInfo.Device {
		t.Skip("temporary source and destination use one volume")
	}
	byName["TARGET"] = destination

	for _, movePath := range []string{"file.jpg", "folder"} {
		t.Run(movePath, func(t *testing.T) {
			const original = "fixture-upload"
			rel := movePath
			if movePath == "folder" {
				rel = "folder/кадр.jpg"
				if err := os.Mkdir(filepath.Join(origin, movePath), 0o700); err != nil {
					t.Fatal(err)
				}
			}
			path := filepath.Join(origin, rel)
			if err := os.WriteFile(path, []byte(original), 0o600); err != nil {
				t.Fatal(err)
			}
			if err := os.Chtimes(path, time.Time{}, time.Unix(1700000000, 123456789)); err != nil {
				t.Fatal(err)
			}
			st, err := os.Stat(path)
			if err != nil {
				t.Fatal(err)
			}
			receipt := uploadReceipt{Source: "T", Path: rel, Size: st.Size(), Modified: st.ModTime().UnixNano(), SHA256: fmt.Sprintf("%x", sha256.Sum256([]byte(original)))}
			if current, err := receiptCurrent(t.Context(), receipt); err != nil || !current {
				t.Fatal("fixture receipt was not current before the move")
			}
			req := httptest.NewRequest(http.MethodPost, "/api/move?source=T&path="+movePath+"&destSource=TARGET", nil)
			res := httptest.NewRecorder()
			handleMove(res, req)
			if res.Code != http.StatusOK {
				t.Fatalf("move status = %d, body = %s", res.Code, res.Body)
			}
			if current, err := receiptCurrent(t.Context(), receipt); err != nil || !current {
				t.Fatal("upload receipt stopped resolving to its original revision after the move")
			}
			if _, err := os.Stat(path); !errors.Is(err, os.ErrNotExist) {
				t.Fatalf("old path stat error = %v, want path absent", err)
			}
			copied, err := os.ReadFile(filepath.Join(destination, rel))
			if err != nil || string(copied) != original {
				t.Fatalf("destination contents = %q, error = %v", copied, err)
			}
		})
	}
}
