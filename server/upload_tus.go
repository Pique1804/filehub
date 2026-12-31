// TUS resumable uploads via embedded tusd v2. Finished blobs are moved into
// <source>/<path>/<filename> using the metadata the browser sends.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"github.com/tus/lockfile"
	"github.com/tus/tusd/v2/pkg/filelocker"
	"github.com/tus/tusd/v2/pkg/filestore"
	tusd "github.com/tus/tusd/v2/pkg/handler"
)

// moveFile renames, falling back to copy+remove across filesystems (EXDEV).
func moveFile(src, dst string) error {
	if err := os.Rename(src, dst); err == nil {
		return nil
	}
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.CreateTemp(filepath.Dir(dst), ".filehub-move-*")
	if err != nil {
		return err
	}
	tmp := out.Name()
	defer os.Remove(tmp)
	if st, statErr := in.Stat(); statErr == nil {
		out.Chmod(st.Mode().Perm())
	}
	if _, err := io.Copy(out, in); err != nil {
		out.Close()
		return err
	}
	if err := out.Close(); err != nil {
		return err
	}
	if err := os.Rename(tmp, dst); err != nil {
		return err
	}
	return os.Remove(src)
}

func registerTUS(mux *http.ServeMux, stagingDir string) error {
	if err := os.MkdirAll(stagingDir, 0o755); err != nil {
		return err
	}
	store := filestore.New(stagingDir)
	locker := filelocker.New(stagingDir)
	composer := tusd.NewStoreComposer()
	store.UseIn(composer)
	composer.UseCore(quotaFileStore{FileStore: store})
	locker.UseIn(composer)

	onFinish := func(hook tusd.HookEvent) (tusd.HTTPResponse, error) {
		return finishTUSUpload(hook, stagingDir)
	}
	onCreate := func(hook tusd.HookEvent) (tusd.HTTPResponse, tusd.FileInfoChanges, error) {
		account, ok := requestProfile(&http.Request{Header: hook.HTTPRequest.Header})
		if !ok || account.role == "viewer" {
			return tusd.HTTPResponse{}, tusd.FileInfoChanges{}, fmt.Errorf("write access required")
		}
		md := tusd.MetaData{}
		for k, v := range hook.Upload.MetaData {
			md[k] = v
		}
		if account.folders != nil {
			if _, allowed := account.folders.uploadDirectory(md["source"], md["path"]); !allowed || badName(md["filename"]) {
				return tusd.HTTPResponse{}, tusd.FileInfoChanges{}, tusdDestinationDenied
			}
		}
		md["fh_owner"] = account.username
		md["fh_scope_version"] = account.version
		info := hook.Upload
		info.MetaData = md
		if encoded, err := json.Marshal(info); err != nil || len(encoded) > maxTUSInfoBytes-(8<<10) {
			return tusd.HTTPResponse{}, tusd.FileInfoChanges{}, tusd.NewError("ERR_METADATA_SIZE", "upload metadata is too large", http.StatusBadRequest)
		}
		return tusd.HTTPResponse{}, tusd.FileInfoChanges{MetaData: md}, nil
	}

	handler, err := tusd.NewHandler(tusd.Config{
		BasePath:                  "/files/",
		MaxSize:                   maxUploadBytes(),
		StoreComposer:             composer,
		DisableDownload:           true,
		DisableConcatenation:      true,
		PreFinishResponseCallback: onFinish,
		PreUploadCreateCallback:   onCreate,
	})
	if err != nil {
		return err
	}
	mux.HandleFunc("/api/backup/status", requireBrowse(uploadReceiptHandler(stagingDir)))
	mux.HandleFunc("/api/upload/preflight", requireUploadMutation(handleUploadPreflight))
	mux.HandleFunc("GET /api/profile/quota", requireBrowse(handlePersonalQuota))
	registerPartialUploads(mux, stagingDir)
	retry := handler.Middleware(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		retryTUSPublication(w, r, stagingDir)
	}))
	mux.Handle("/files/", authorizeTUS(stagingDir, http.StripPrefix("/files/", handler), retry))
	mux.Handle("/files", authorizeTUS(stagingDir, http.StripPrefix("/files", handler), retry))
	quotaTUSDirectory = stagingDir
	return nil
}

type quotaFileStore struct{ filestore.FileStore }

func (store quotaFileStore) NewUpload(ctx context.Context, info tusd.FileInfo) (tusd.Upload, error) {
	fileMutationMu.Lock()
	defer fileMutationMu.Unlock()
	account, err := loadProfile(info.MetaData["fh_owner"])
	if err != nil || account.version != info.MetaData["fh_scope_version"] || account.role == "viewer" {
		return nil, tusdDestinationDenied
	}
	if account.folders != nil {
		if _, ok := account.folders.uploadDirectory(info.MetaData["source"], info.MetaData["path"]); !ok {
			return nil, tusdDestinationDenied
		}
		if account.personalLimit() > 0 && info.SizeIsDeferred {
			return nil, tusQuotaNeedsLength
		}
		if err := tusQuotaError(checkQuotaGrowth(ctx, account, info.Size, "")); err != nil {
			return nil, err
		}
	}
	return store.FileStore.NewUpload(ctx, info)
}

var tusdDestinationDenied = tusd.NewError("ERR_FOLDER_ACCESS", "upload is outside the personal folder", http.StatusForbidden)

func authorizeTUS(staging string, next, retry http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		account, ok := requestProfile(r)
		if !ok {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		if account.role == "viewer" {
			http.Error(w, "read-only access", http.StatusForbidden)
			return
		}
		id := strings.Trim(strings.TrimPrefix(r.URL.Path, "/files"), "/")
		if r.Header.Get("X-HTTP-Method-Override") != "" {
			http.Error(w, "unsupported upload request", http.StatusBadRequest)
			return
		}
		usesExisting := r.Method == http.MethodHead || r.Method == http.MethodPatch || r.Method == http.MethodDelete
		var info tusd.FileInfo
		if usesExisting {
			var err error
			info, err = tusUploadInfo(staging, id)
			// A lost response can be retried after the staging files have
			// been removed. Only the owner's current receipt can confirm it.
			if r.Method == http.MethodPatch && errors.Is(err, os.ErrNotExist) && uploadIDPattern.MatchString(id) && r.ContentLength <= 0 {
				retry.ServeHTTP(w, withProfile(r, account))
				return
			}
			if err != nil || info.MetaData["fh_owner"] != account.username || info.MetaData["fh_scope_version"] != account.version {
				http.NotFound(w, r)
				return
			}
		}
		if account.folders != nil {
			switch {
			case r.Method == http.MethodOptions:
			case r.Method == http.MethodPost && id == "":
				// The creation hook validates destination and stamps the owner.
			case usesExisting:
				if !ownsTUSInfo(info, account) {
					http.NotFound(w, r)
					return
				}
				if r.Method == http.MethodPatch && account.personalLimit() > 0 && info.SizeIsDeferred {
					http.Error(w, "Restart this upload with a known file size.", http.StatusLengthRequired)
					return
				}
			default:
				http.Error(w, "unsupported upload request", http.StatusForbidden)
				return
			}
		}
		r = withProfile(r, account)
		if !info.SizeIsDeferred && r.Method == http.MethodPatch {
			// tusd normally short-circuits offset == size with a 204 and
			// never calls the finish hook again, even if publication failed.
			if offset, err := strconv.ParseInt(r.Header.Get("Upload-Offset"), 10, 64); err == nil && offset == info.Size {
				retry.ServeHTTP(w, r)
				return
			}
		}
		if !info.SizeIsDeferred && r.Method == http.MethodHead {
			blob, err := os.Lstat(filepath.Join(staging, id))
			if err == nil && blob.Mode().IsRegular() && blob.Size() == info.Size {
				if _, err := readUploadReceipt(staging, id); err != nil {
					w.Header().Set("X-Filehub-Pending", "1")
					if account.personalLimit() > 0 && writeQuotaError(w, pendingTUSQuota(r.Context(), staging, info)) {
						return
					}
				}
			}
		}
		next.ServeHTTP(w, r)
	})
}

// HEAD is read-only. When the destination was written but its receipt failed,
// the same bytes must not count twice against a full quota.
func pendingTUSQuota(ctx context.Context, staging string, info tusd.FileInfo) error {
	// This is an advisory read, like the quota endpoint. The finish hook
	// enforces the limit under fileMutationMu before it can create a file.
	current, err := quotaAccount(ctx)
	if err != nil {
		return err
	}
	err = checkQuotaGrowth(ctx, current, info.Size, info.ID)
	if !errors.Is(err, errPersonalQuota) {
		return err
	}
	md := info.MetaData
	dir, ok := current.folders.uploadDirectory(md["source"], md["path"])
	if !ok || badName(md["filename"]) {
		return err
	}
	blob := filepath.Join(staging, info.ID)
	for i := 0; i < uploadNameAttempts; i++ {
		dest := filepath.Join(dir, uploadCandidateName(md["filename"], i))
		same, compareErr := filesEqual(blob, dest)
		if compareErr != nil || ctx.Err() != nil {
			break
		}
		if same {
			return nil
		}
	}
	return err
}

// Retry only the commit of a fully received upload. Use the same lock as
// tusd and the cleanup worker, then re-read the authenticated staging record.
func retryTUSPublication(w http.ResponseWriter, r *http.Request, staging string) {
	id := strings.Trim(strings.TrimPrefix(r.URL.Path, "/files"), "/")
	offset, err := strconv.ParseInt(r.Header.Get("Upload-Offset"), 10, 64)
	if err != nil || offset < 0 || !uploadIDPattern.MatchString(id) {
		http.Error(w, "invalid upload offset or id", http.StatusBadRequest)
		return
	}
	if r.Header.Get("Content-Type") != "application/offset+octet-stream" {
		http.Error(w, "invalid upload content type", http.StatusUnsupportedMediaType)
		return
	}
	if n, err := io.Copy(io.Discard, io.LimitReader(r.Body, 1)); err != nil || n != 0 {
		http.Error(w, "finalization requires an empty body", http.StatusConflict)
		return
	}
	path, err := filepath.Abs(filepath.Join(staging, id+".lock"))
	if err != nil {
		http.Error(w, "upload unavailable", http.StatusServiceUnavailable)
		return
	}
	lock := lockfile.Lockfile(path)
	if err := lock.TryLock(); err != nil {
		http.Error(w, "upload busy", http.StatusLocked)
		return
	}
	defer lock.Unlock()

	account, ok := authenticateProfile(r)
	if !ok || account.role == "viewer" {
		http.NotFound(w, r)
		return
	}
	var response tusd.HTTPResponse
	if saved, readErr := readUploadReceipt(staging, id); readErr == nil {
		if !canReadUploadReceipt(account, saved) || saved.Size != offset {
			http.NotFound(w, r)
			return
		}
		current, err := receiptCurrent(r.Context(), saved)
		if err != nil {
			http.Error(w, "receipt verification unavailable", http.StatusServiceUnavailable)
			return
		}
		if !current {
			http.NotFound(w, r)
			return
		}
		response = receiptResponse(saved)
	} else {
		info, err := tusUploadInfo(staging, id)
		if err != nil || !ownsTUSInfo(info, account) {
			http.NotFound(w, r)
			return
		}
		blob := filepath.Join(staging, id)
		st, err := os.Lstat(blob)
		if err != nil || !st.Mode().IsRegular() || info.SizeIsDeferred || info.Size != offset || st.Size() != offset {
			http.Error(w, "upload offset mismatch", http.StatusConflict)
			return
		}
		info.Storage = map[string]string{"Path": blob, "InfoPath": blob + ".info"}
		event := tusd.HookEvent{Context: r.Context(), Upload: info, HTTPRequest: tusd.HTTPRequest{Header: r.Header}}
		response, err = finishTUSUpload(event, staging)
		if err != nil {
			var protocolError tusd.Error
			if errors.As(err, &protocolError) {
				http.Error(w, protocolError.Error(), protocolError.HTTPResponse.StatusCode)
			} else {
				http.Error(w, "upload publication failed", http.StatusInternalServerError)
			}
			return
		}
		log.Printf("filehub: UploadFinished id=%s size=%d retry=true", id, offset)
	}
	for key, value := range response.Header {
		w.Header().Set(key, value)
	}
	w.Header().Set("Upload-Offset", strconv.FormatInt(offset, 10))
	w.WriteHeader(http.StatusNoContent)
}

func ownsTUSInfo(upload tusd.FileInfo, account profileIdentity) bool {
	if upload.MetaData["fh_owner"] != account.username || upload.MetaData["fh_scope_version"] != account.version {
		return false
	}
	_, allowed := account.folders.uploadDirectory(upload.MetaData["source"], upload.MetaData["path"])
	return allowed
}

const maxTUSInfoBytes = 64 << 10

func tusUploadInfo(staging, id string) (tusd.FileInfo, error) {
	var upload tusd.FileInfo
	if !uploadIDPattern.MatchString(id) {
		return upload, os.ErrNotExist
	}
	path := filepath.Join(staging, id+".info")
	info, err := os.Lstat(path)
	if err != nil {
		return upload, err
	}
	if !info.Mode().IsRegular() || info.Size() > maxTUSInfoBytes {
		return upload, os.ErrInvalid
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return upload, err
	}
	if json.Unmarshal(data, &upload) != nil || upload.ID != id || upload.Size < 0 {
		return upload, os.ErrInvalid
	}
	return upload, nil
}
