package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"

	"golang.org/x/sys/unix"
)

// Cache only byte checks performed by this process. A restart is a cache miss.
// Neither the Android receipt nor a successful global backup is a proof.
type cleanupIdentity struct {
	Dev, Ino     uint64
	Size         int64
	Mtime, Ctime syscall.Timespec
}

func cleanupStat(info os.FileInfo, err error) (cleanupIdentity, bool) {
	if err != nil || !info.Mode().IsRegular() {
		return cleanupIdentity{}, false
	}
	st, ok := info.Sys().(*syscall.Stat_t)
	if !ok {
		return cleanupIdentity{}, false
	}
	return cleanupIdentity{uint64(st.Dev), st.Ino, info.Size(), st.Mtim, st.Ctim}, true
}

type cleanupKey struct{ User, Version, Source, Path, Hash string }
type cleanupProof struct {
	Original, Copy cleanupIdentity
	Checked        time.Time
}

var cleanupProofs = struct {
	sync.Mutex
	values map[cleanupKey]cleanupProof
}{values: make(map[cleanupKey]cleanupProof)}

func rememberCleanup(k cleanupKey, p cleanupProof) {
	cleanupProofs.Lock()
	defer cleanupProofs.Unlock()
	if len(cleanupProofs.values) >= 20000 {
		for key, old := range cleanupProofs.values {
			if time.Since(old.Checked) > 24*time.Hour {
				delete(cleanupProofs.values, key)
			}
		}
		if len(cleanupProofs.values) >= 20000 {
			for key := range cleanupProofs.values {
				delete(cleanupProofs.values, key)
				break
			}
		}
	}
	cleanupProofs.values[k] = p
}

// A short hold only covers FileHub mutations during the Android prompt.
// The independent backup remains outside the namespace of these operations.
var cleanupHolds = map[string]time.Time{} // under fileMutationMu
func cleanupHeld(full string) bool {
	now := time.Now()
	for name, until := range cleanupHolds {
		if !now.Before(until) {
			delete(cleanupHolds, name)
			continue
		}
		if name == full || strings.HasPrefix(name, full+string(os.PathSeparator)) {
			return true
		}
	}
	return false
}

type cleanupEvidence struct {
	snapshot *os.Root
	plan     backupPlan
	report   *cleanupReport
}

func (e *cleanupEvidence) close() {
	if e.snapshot != nil {
		e.snapshot.Close()
	}
}
func freshCleanup(t int64) bool {
	age := time.Since(time.Unix(t, 0))
	return t > 0 && age >= 0 && age <= 36*time.Hour
}
func (b *managedBackup) cleanupEvidence() *cleanupEvidence {
	b.mu.Lock()
	state := b.current
	b.mu.Unlock()
	if c := state.LastCopy; c != nil {
		if c.Run.State != "ok" || state.Run.State != "ok" || c.Run.SettingsRevision != state.Revision || !freshCleanup(c.Run.Completed) {
			return nil
		}
		root, err := openBackupSnapshot(c)
		if err != nil || root == nil {
			return nil
		}
		return &cleanupEvidence{snapshot: root, plan: c.Plan}
	}
	if state.Settings.Enabled {
		return nil
	}
	if proof := readCleanupReport(); proof != nil {
		return &cleanupEvidence{report: proof}
	}
	return nil
}

// Optional, administrator-generated inventory for an independently maintained,
// private mirror. No filenames or access to the private mirror are granted.
type cleanupReport struct {
	Completed int64
	Device    uint64
	Volume    string
	Hashes    map[string]int64
}

var lastReport struct {
	sync.Mutex
	id   cleanupIdentity
	data *cleanupReport
}

func readCleanupReport() *cleanupReport {
	path := os.Getenv("FILEHUB_CLEANUP_REPORT")
	if path == "" {
		path = "/var/lib/filehub-backup-reports/cleanup.json"
	}
	if !filepath.IsAbs(path) {
		return nil
	}
	file, err := os.OpenFile(path, os.O_RDONLY|unix.O_NONBLOCK|unix.O_NOFOLLOW, 0)
	if err != nil {
		return nil
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Size() > 64<<20 || info.Mode().Perm()&0022 != 0 {
		return nil
	}
	st, ok := info.Sys().(*syscall.Stat_t)
	if !ok || st.Uid != 0 {
		return nil
	}
	id, ok := cleanupStat(info, nil)
	if !ok {
		return nil
	}
	lastReport.Lock()
	defer lastReport.Unlock()
	if lastReport.id != id || lastReport.data == nil {
		var next cleanupReport
		data, err := io.ReadAll(io.LimitReader(file, 64<<20))
		if err != nil || json.Unmarshal(data, &next) != nil || next.Device == 0 || len(next.Hashes) == 0 {
			return nil
		}
		if after, ok := cleanupStat(file.Stat()); !ok || after != id {
			return nil
		}
		lastReport.id, lastReport.data = id, &next
	}
	report := lastReport.data
	if !filepath.IsAbs(report.Volume) {
		return nil
	}
	volume, err := os.Stat(report.Volume)
	if err != nil || !volume.IsDir() {
		return nil
	}
	identity, ok := volume.Sys().(*syscall.Stat_t)
	if !ok || uint64(identity.Dev) != report.Device {
		return nil
	}
	if !freshCleanup(report.Completed) {
		return nil
	}
	status := os.Getenv("FILEHUB_ORIGINAL_BACKUP_STATUS")
	if status == "" {
		status = "/var/lib/filehub-backup-reports/status.json"
	}
	raw, err := os.ReadFile(status)
	var summary struct {
		State            string
		ChecksumVerified bool
		Completed        int64
	}
	if err != nil || json.Unmarshal(raw, &summary) != nil || summary.State != "ok" || !summary.ChecksumVerified || summary.Completed != report.Completed {
		return nil
	}
	return report
}

func (e *cleanupEvidence) identity(source string, item fileReceipt, live cleanupIdentity) (cleanupIdentity, bool) {
	if e.report != nil {
		// A report covers retained content by digest, regardless of renamed paths.
		return cleanupIdentity{Dev: e.report.Device, Size: item.Size}, e.report.Device != live.Dev && e.report.Hashes[item.SHA256] == item.Size
	}
	rel := fmt.Sprintf("sources/%x/%s", sha256.Sum256([]byte(source)), item.Path)
	id, ok := cleanupStat(e.snapshot.Lstat(rel))
	return id, ok && id.Size == item.Size && id.Dev != live.Dev && id.Dev == e.plan.Destination.Device
}
func (e *cleanupEvidence) check(ctx context.Context, key cleanupKey, item fileReceipt, full string, prepare bool) bool {
	live, ok := cleanupStat(os.Lstat(full))
	if !ok || live.Size != item.Size {
		return false
	}
	copyID, ok := e.identity(key.Source, item, live)
	if !ok {
		return false
	}
	cleanupProofs.Lock()
	proof, found := cleanupProofs.values[key]
	cleanupProofs.Unlock()
	// Leave at least 23 hours on the server proof for a new Android cache entry.
	ageLimit := 24 * time.Hour
	if prepare {
		ageLimit = 45 * time.Minute
	}
	if found && proof.Original == live && proof.Copy == copyID && time.Since(proof.Checked) < ageLimit {
		return true
	}
	if !prepare {
		return false
	}
	file, err := os.OpenFile(full, os.O_RDONLY|unix.O_NONBLOCK|unix.O_NOFOLLOW, 0)
	if err != nil {
		return false
	}
	defer file.Close()
	if id, ok := cleanupStat(file.Stat()); !ok || id != live {
		return false
	}
	matched, err := verifyFileReader(file, backupHashReader{ctx, file}, item.Size, item.SHA256)
	if err != nil || !matched {
		return false
	}
	if e.snapshot != nil && verifyBackupReceipt(ctx, e.snapshot, e.plan, key.Source, item) != "confirmed" {
		return false
	}
	if id, ok := cleanupStat(os.Lstat(full)); !ok || id != live {
		return false
	}
	if id, ok := e.identity(key.Source, item, live); !ok || id != copyID {
		return false
	}
	rememberCleanup(key, cleanupProof{live, copyID, time.Now()})
	return true
}

func (b *managedBackup) cleanup(prepare bool) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		acct, ok := requestProfile(r)
		if !ok || acct.role == "viewer" {
			http.Error(w, "forbidden", 403)
			return
		}
		var req receiptManifest
		limit, action := 500, "cleanup/confirm"
		if prepare {
			limit, action = 20, "cleanup/prepare"
		}
		if json.NewDecoder(http.MaxBytesReader(w, r.Body, 2<<20)).Decode(&req) != nil || len(req.Items) == 0 || len(req.Items) > limit {
			http.Error(w, "bad manifest", 400)
			return
		}
		select {
		case backupProofSlots <- struct{}{}:
			defer func() { <-backupProofSlots }()
		default:
			http.Error(w, "busy", 503)
			return
		}
		if !prepare {
			fileMutationMu.Lock()
			defer fileMutationMu.Unlock()
		}
		e := b.cleanupEvidence()
		if e == nil {
			http.Error(w, "independent backup unavailable", 409)
			return
		}
		defer e.close()
		keys := []string{}
		paths := []string{}
		seen := map[string]bool{}
		for _, item := range req.Items {
			if r.Context().Err() != nil {
				return
			}
			if item.Key == "" || seen[item.Key] || len(item.Key) > 128 || item.Size <= 0 || len(item.Path) > 4096 || !filepath.IsLocal(item.Path) || filepath.Clean(item.Path) != item.Path || protectedRelativePath(item.Path) || len(item.SHA256) != 64 {
				http.Error(w, "bad receipt", 400)
				return
			}
			seen[item.Key] = true
			if _, err := hex.DecodeString(item.SHA256); err != nil {
				http.Error(w, "bad digest", 400)
				return
			}
			if !acct.folders.canWrite(req.Source, item.Path, false) {
				continue
			}
			full, ok := acct.folders.readPath(req.Source, item.Path)
			if !ok {
				continue
			}
			if resolved, err := filepath.EvalSymlinks(full); err != nil || resolved != full {
				continue
			}
			item.SHA256 = strings.ToLower(item.SHA256)
			key := cleanupKey{acct.username, acct.version, req.Source, item.Path, item.SHA256}
			if e.check(r.Context(), key, item, full, prepare) {
				paths = append(paths, full)
				keys = append(keys, item.Key)
			}
		}
		if !prepare {
			if len(keys) != len(req.Items) || r.Context().Err() != nil {
				keys = []string{}
			} else {
				now := time.Now()
				for path, expiry := range cleanupHolds {
					if !expiry.After(now) {
						delete(cleanupHolds, path)
					}
				}
				if len(cleanupHolds)+len(paths) > 5000 {
					http.Error(w, "busy", 503)
					return
				}
				for _, path := range paths {
					cleanupHolds[path] = now.Add(2 * time.Minute)
				}
			}
		}
		writeJSON(w, map[string]any{"action": action, "confirmed": keys})
	}
}
