package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"fmt"
	"image"
	"image/jpeg"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// A JPEG with a fixed-width comment lets two different originals share a size.
func fixtureJPEG(t *testing.T, revision byte) []byte {
	t.Helper()
	var buf bytes.Buffer
	if err := jpeg.Encode(&buf, image.NewGray(image.Rect(0, 0, 48, 32)), nil); err != nil {
		t.Fatal(err)
	}
	b := buf.Bytes()
	out := append([]byte{0xff, 0xd8, 0xff, 0xfe, 0, 3, revision}, b[2:]...)
	if _, err := jpeg.Decode(bytes.NewReader(out)); err != nil {
		t.Fatal(err)
	}
	return out
}

func seedPhoto(t *testing.T, f *receiptFixture, rel string, body []byte, total int) string {
	t.Helper()
	dir, name := filepath.Split(rel)
	enc := func(s string) string { return base64.StdEncoding.EncodeToString([]byte(s)) }
	md := "filename " + enc(name) + ",source " + enc("T") + ",path " + enc(strings.TrimSuffix(dir, "/"))
	r := f.call("POST", "/files/", "writer", nil, map[string]string{"Upload-Length": strconv.Itoa(total), "Upload-Metadata": md})
	if r.Code != 201 {
		t.Fatalf("create %d", r.Code)
	}
	loc, err := url.Parse(r.Header().Get("Location"))
	if err != nil {
		t.Fatal(err)
	}
	if rr := f.patch(loc.Path, "0", body); rr.Code != 204 {
		t.Fatalf("write %d", rr.Code)
	}
	return loc.Path
}

func replaceJPEGRetainingTime(t *testing.T, path string, body []byte) {
	t.Helper()
	st, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(path, body, 0600); err != nil {
		t.Fatal(err)
	}
	if err = os.Chtimes(path, st.ModTime(), st.ModTime()); err != nil {
		t.Fatal(err)
	}
}

func TestReceiptSameMetadataDifferentJPEG(t *testing.T) {
	f := newReceiptFixture(t)
	a, b := fixtureJPEG(t, 1), fixtureJPEG(t, 2)
	loc := seedPhoto(t, f, "img.jpg", a, len(a))
	replaceJPEGRetainingTime(t, filepath.Join(f.root, "img.jpg"), b)
	f.restart(t)
	if r := f.call("GET", receiptURL(loc), "writer", nil, nil); r.Code != 410 {
		t.Errorf("status confirmed stale bytes: HTTP %d", r.Code)
	}
	if r := f.patch(loc, strconv.Itoa(len(a)), nil); r.Code != 404 || r.Header().Get("X-Filehub-SHA256") != "" {
		t.Errorf("retry confirmed stale bytes: HTTP %d", r.Code)
	}
}

func TestReceiptVerificationBusy(t *testing.T) {
	f := newReceiptFixture(t)
	a := fixtureJPEG(t, 1)
	loc := seedPhoto(t, f, "img.jpg", a, len(a))
	func() {
		slots := make(chan struct{}, 1)
		slots <- struct{}{}
		old := uploadPreflightReads
		uploadPreflightReads = slots
		defer func() { uploadPreflightReads = old }()
		if r := f.call("GET", receiptURL(loc), "other", nil, nil); r.Code != 404 {
			t.Fatal("owner check must run first")
		}
		if r := f.call("GET", receiptURL(loc), "writer", nil, nil); r.Code != 503 {
			t.Fatalf("busy status %d", r.Code)
		}
		if r := f.patch(loc, strconv.Itoa(len(a)), nil); r.Code != 503 || r.Header().Get("X-Filehub-SHA256") != "" {
			t.Fatalf("busy finalization %d", r.Code)
		}
	}()
	if r := f.call("GET", receiptURL(loc), "writer", nil, nil); r.Code != 200 {
		t.Fatalf("receipt did not recover: %d", r.Code)
	}
}

// Use real TUS state on disk. A stale ledger must not confirm an unrelated file.
// Each scenario uses a fresh database and a separate Kotlin process.
func TestAndroidPhotoRecovery(t *testing.T) {
	cp := os.Getenv("FILEHUB_UPLOADER_TEST_CLASSPATH")
	if cp == "" {
		t.Skip("build uploader-jvm first")
	}
	const name = "кадр.1.jpg"
	const dest = "Photos/" + name
	const conflict = "Photos/кадр.1 (1).jpg"
	a, b := fixtureJPEG(t, 1), fixtureJPEG(t, 2)
	for _, tc := range []struct {
		mode, seed, folder, want string
		creates, patches         int32
	}{
		{"lost-ack", "", "Photos", dest, 1, 1},
		{"restart", dest, "Photos", dest, 0, 0},
		{"partial", dest, "Photos", dest, 0, 1},
		{"partial-root", name, "", name, 0, 1},
		{"partial-wrong", "Photos/old/" + name, "Photos", dest, 1, 1},
		{"busy", dest, "Photos", dest, 0, 0},
		{"subfolder", "Photos/old/" + name, "Photos", dest, 1, 1},
		{"wrong-name", "Photos/old.jpg", "Photos", dest, 1, 1},
		{"root", dest, "", name, 1, 1},
		{"changed-local", dest, "Photos", conflict, 1, 1},
		{"changed-server", dest, "Photos", conflict, 1, 1},
		{"conflict", conflict, "Photos", conflict, 0, 0},
	} {
		t.Run(tc.mode, func(t *testing.T) {
			f := newReceiptFixture(t)
			input := filepath.Join(t.TempDir(), name)
			if err := os.WriteFile(input, a, 0600); err != nil {
				t.Fatal(err)
			}
			loc, hash := "", ""
			files := map[string][]byte{}
			if tc.seed != "" {
				payload := a
				hash = fmt.Sprintf("%x", sha256.Sum256(a))
				if strings.HasPrefix(tc.mode, "partial") {
					payload = a[:len(a)/2]
					hash = ""
				} else {
					files[tc.seed] = a
				}
				if tc.mode == "conflict" {
					seedPhoto(t, f, dest, b, len(b))
					files[dest] = b
				}
				loc = seedPhoto(t, f, tc.seed, payload, len(a))
				if tc.mode == "changed-local" {
					replaceJPEGRetainingTime(t, input, b)
				}
				if tc.mode == "changed-server" {
					replaceJPEGRetainingTime(t, filepath.Join(f.root, tc.seed), b)
					files[tc.seed] = b
				}
				f.restart(t)
			}
			var creates, patches atomic.Int32
			var lost atomic.Bool
			var busy atomic.Bool
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if tc.mode == "busy" && r.URL.Path == "/api/backup/status" && busy.CompareAndSwap(false, true) {
					w.Header().Set("X-Filehub-Backup", "1")
					http.Error(w, "busy", http.StatusServiceUnavailable)
					return
				}
				if r.Method == "POST" && r.URL.Path == "/files/" {
					creates.Add(1)
				}
				if r.Method == "PATCH" {
					patches.Add(1)
				}
				if tc.mode == "lost-ack" && r.Method == "PATCH" && lost.CompareAndSwap(false, true) {
					rr := httptest.NewRecorder()
					f.mux.ServeHTTP(rr, r)
					if rr.Code != 204 || rr.Header().Get("X-Filehub-SHA256") == "" {
						t.Error("expected final receipt")
					}
					conn, _, e := w.(http.Hijacker).Hijack()
					if e != nil {
						t.Error(e)
						return
					}
					conn.Close()
					return
				}
				f.mux.ServeHTTP(w, r)
			}))
			defer srv.Close()
			ctx, cancel := context.WithTimeout(context.Background(), 25*time.Second)
			defer cancel()
			cmd := exec.CommandContext(ctx, "java", "-cp", cp, "com.filehub.backup.PhotoRecovery", input, loc, hash, tc.folder, tc.want)
			cmd.Env = append(os.Environ(), "FILEHUB_TEST_URL="+srv.URL, "FILEHUB_TEST_COOKIE="+signSession("writer"))
			out, err := cmd.CombinedOutput()
			if err != nil || !bytes.Contains(out, []byte("PASS photo")) {
				t.Fatalf("Kotlin: %v %s", err, out)
			}
			if tc.mode == "busy" && !busy.Load() {
				t.Fatal("did not test verification pressure")
			}
			if creates.Load() != tc.creates || patches.Load() != tc.patches || (tc.mode == "lost-ack" && !lost.Load()) {
				t.Fatalf("uploads=%d chunks=%d", creates.Load(), patches.Load())
			}
			files[tc.want] = a
			if tc.mode == "changed-local" {
				files[tc.want] = b
			}
			err = filepath.WalkDir(f.root, func(path string, d os.DirEntry, e error) error {
				if e != nil || d.IsDir() {
					return e
				}
				rel, e := filepath.Rel(f.root, path)
				if e != nil {
					return e
				}
				data, e := os.ReadFile(path)
				if e != nil {
					return e
				}
				want, ok := files[rel]
				if !ok || !bytes.Equal(want, data) {
					return fmt.Errorf("unexpected file or contents: %s", rel)
				}
				delete(files, rel)
				return nil
			})
			if err != nil || len(files) != 0 {
				t.Fatalf("storage check %v missing=%d", err, len(files))
			}
			t.Logf("%s uploads=%d chunks=%d", strings.TrimSpace(string(out)), creates.Load(), patches.Load())
		})
	}
}
