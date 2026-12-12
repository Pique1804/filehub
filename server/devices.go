package main

import (
	"encoding/json"
	"net/http"
	"regexp"
	"strings"
	"time"
)

// These are the phone's last observations, not authorizations to remove files.
// -1 means "not measured". The second-copy proof covers only the checked set.
type deviceReport struct {
	ID            string `json:"id"`
	Name          string `json:"name"`
	Auto          bool   `json:"auto"`
	Total         int    `json:"total"`
	Confirmed     int    `json:"confirmed"`
	Pending       int    `json:"pending"`
	Errors        int    `json:"errors"`
	CheckedAt     int64  `json:"checkedAt"`
	LastSync      int64  `json:"lastSync"`
	Second        int    `json:"second"`
	SecondChecked int    `json:"secondChecked"`
	SecondAt      int64  `json:"secondAt"`
}

type deviceSummary struct {
	deviceReport
	Username string `json:"username"`
	SeenAt   int64  `json:"seenAt"`
	Stale    bool   `json:"stale"`
}

var validDeviceID = regexp.MustCompile(`^[a-zA-Z0-9_-]{8,96}$`)

func (d deviceReport) valid(now int64) bool {
	if !validDeviceID.MatchString(d.ID) || d.Name == "" || !personalLabel(d.Name, 96) {
		return false
	}
	for _, n := range []int{d.Total, d.Confirmed, d.Pending, d.Errors, d.Second, d.SecondChecked} {
		if n < -1 || n > 100_000_000 {
			return false
		}
	}
	for _, ts := range []int64{d.CheckedAt, d.LastSync, d.SecondAt} {
		if ts < 0 || ts > now+86400 {
			return false
		}
	}
	if d.Total >= 0 && (d.Confirmed > d.Total || d.Pending > d.Total) {
		return false
	}
	if d.Second > d.SecondChecked || d.SecondChecked > 0 && d.SecondAt == 0 {
		return false
	}
	return true
}

func handleDeviceReport(w http.ResponseWriter, r *http.Request) {
	owner, ok := personalOwner(w, r)
	if !ok {
		return
	}
	d := deviceReport{Total: -1, Confirmed: -1, Pending: -1, Errors: -1, Second: -1, SecondChecked: -1}
	if !readPersonalJSON(w, r, &d) {
		return
	}
	d.Name = strings.TrimSpace(d.Name)
	now := time.Now().Unix()
	if !d.valid(now) {
		http.Error(w, "invalid device report", 400)
		return
	}
	// Store only allowlisted aggregate fields, never filenames, identifiers of
	// individual photos, or credentials from the incoming JSON.
	payload, err := json.Marshal(d)
	if err != nil {
		personalError(w)
		return
	}
	result, err := db.ExecContext(r.Context(), `INSERT INTO device_reports(owner_id,device_id,report,seen_at)
 SELECT ?,?,?,? WHERE EXISTS(SELECT 1 FROM device_reports WHERE owner_id=? AND device_id=?)
 OR (SELECT COUNT(*) FROM device_reports WHERE owner_id=?)<32
 ON CONFLICT(owner_id,device_id) DO UPDATE SET report=excluded.report,seen_at=excluded.seen_at`,
		owner, d.ID, string(payload), now, owner, d.ID, owner)
	if err != nil {
		personalError(w)
		return
	}
	if n, _ := result.RowsAffected(); n == 0 {
		http.Error(w, "device limit reached", 409)
		return
	}
	writeJSON(w, map[string]any{"ok": true, "seenAt": now})
}

func handleDevices(w http.ResponseWriter, r *http.Request) {
	owner, ok := personalOwner(w, r)
	if !ok {
		return
	}
	account, _ := requestProfile(r)
	rows, err := db.QueryContext(r.Context(), `SELECT u.username,d.report,d.seen_at FROM device_reports d
 JOIN users u ON u.account_id=d.owner_id WHERE d.owner_id=? OR ? ORDER BY d.seen_at DESC,u.username,d.device_id`,
		owner, account.role == "admin" && account.folders == nil)
	if err != nil {
		personalError(w)
		return
	}
	defer rows.Close()
	devices := []deviceSummary{}
	now := time.Now().Unix()
	for rows.Next() {
		var rec deviceSummary
		var payload string
		if rows.Scan(&rec.Username, &payload, &rec.SeenAt) != nil || json.Unmarshal([]byte(payload), &rec.deviceReport) != nil {
			personalError(w)
			return
		}
		rec.Stale = now-rec.SeenAt > 48*3600 || rec.CheckedAt == 0 || now-rec.CheckedAt > 48*3600
		devices = append(devices, rec)
	}
	if rows.Err() != nil {
		personalError(w)
		return
	}
	writeJSON(w, map[string]any{"devices": devices})
}

func handleDeviceRemove(w http.ResponseWriter, r *http.Request) {
	owner, ok := personalOwner(w, r)
	if !ok {
		return
	}
	account, _ := requestProfile(r)
	var body struct {
		ID       string `json:"id"`
		Username string `json:"username"`
	}
	if !readPersonalJSON(w, r, &body) {
		return
	}
	if !validDeviceID.MatchString(body.ID) {
		http.Error(w, "invalid device", 400)
		return
	}
	if body.Username == "" {
		body.Username = account.username
	}
	result, err := db.ExecContext(r.Context(), `DELETE FROM device_reports WHERE device_id=? AND owner_id=(
 SELECT account_id FROM users WHERE username=? AND (account_id=? OR ?))`, body.ID, body.Username, owner, account.role == "admin" && account.folders == nil)
	if err != nil {
		personalError(w)
		return
	}
	if n, _ := result.RowsAffected(); n == 0 {
		http.NotFound(w, r)
		return
	}
	writeJSON(w, map[string]bool{"ok": true})
}
