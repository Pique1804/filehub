package main

import (
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"unicode"
	"unicode/utf8"
)

// Personal preferences live outside the shared album and share tables.
// account_id survives a session renewal but is never reused on re-registration.
func registerPersonalLibrary(mux *http.ServeMux) error {
	tx, err := db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err = initShareOwners(tx); err != nil {
		return err
	}
	_, err = tx.Exec(`CREATE TABLE IF NOT EXISTS smart_albums(
   id INTEGER PRIMARY KEY AUTOINCREMENT, owner_id TEXT NOT NULL, rule TEXT NOT NULL);
   CREATE INDEX IF NOT EXISTS smart_album_owner ON smart_albums(owner_id,id);
   CREATE TABLE IF NOT EXISTS device_reports(
   owner_id TEXT NOT NULL, device_id TEXT NOT NULL, report TEXT NOT NULL,
   seen_at INTEGER NOT NULL, PRIMARY KEY(owner_id,device_id));
   CREATE TRIGGER IF NOT EXISTS filehub_forget_personal_library AFTER DELETE ON users BEGIN
     DELETE FROM smart_albums WHERE owner_id=OLD.account_id;
     DELETE FROM device_reports WHERE owner_id=OLD.account_id;
   END;`)
	if err != nil {
		return err
	}
	if err = tx.Commit(); err != nil {
		return err
	}
	mux.HandleFunc("GET /api/devices", requireBrowse(handleDevices))
	mux.HandleFunc("/api/devices/report", requireBrowseMutation(handleDeviceReport))
	mux.HandleFunc("/api/devices/remove", requireBrowseMutation(handleDeviceRemove))
	mux.HandleFunc("GET /api/smart-albums", requireBrowse(handleSmartAlbums))
	mux.HandleFunc("GET /api/smart-albums/photos", requireBrowse(handleSmartPhotos))
	mux.HandleFunc("/api/smart-albums/preview", requireBrowseMutation(handleSmartPreview))
	mux.HandleFunc("/api/smart-albums/save", requireBrowseMutation(handleSmartSave))
	mux.HandleFunc("/api/smart-albums/delete", requireBrowseMutation(handleSmartDelete))
	return nil
}

func personalOwner(w http.ResponseWriter, r *http.Request) (string, bool) {
	w.Header().Set("Cache-Control", "private, no-store")
	acct, ok := requestProfile(r)
	var id string
	if !ok || db.QueryRowContext(r.Context(), `SELECT account_id FROM users WHERE username=? AND session_version=?`, acct.username, acct.version).Scan(&id) != nil || id == "" {
		http.Error(w, "account unavailable", http.StatusUnauthorized)
		return "", false
	}
	return id, true
}

func readPersonalJSON(w http.ResponseWriter, r *http.Request, value any) bool {
	d := json.NewDecoder(http.MaxBytesReader(w, r.Body, 8192))
	if d.Decode(value) != nil || d.Decode(new(any)) != io.EOF {
		http.Error(w, "invalid request", http.StatusBadRequest)
		return false
	}
	return true
}

func personalLabel(s string, maxRunes int) bool {
	return utf8.RuneCountInString(s) <= maxRunes && strings.IndexFunc(s, unicode.IsControl) < 0
}

func personalError(w http.ResponseWriter) {
	http.Error(w, "personal library unavailable", http.StatusServiceUnavailable)
}
