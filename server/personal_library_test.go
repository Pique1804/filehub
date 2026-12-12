package main

import (
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func libraryFixture(t *testing.T) *receiptFixture {
	t.Helper()
	root := maintenanceFixture(t)
	oldSecret := authSecret
	authSecret = []byte("fixture-local-library")
	t.Cleanup(func() { authSecret = oldSecret })
	if _, err := db.Exec(`INSERT INTO users(username,role) VALUES('admin','admin'),('owner','user'),('other','user'),('reader','viewer')`); err != nil {
		t.Fatal(err)
	}
	if err := registerPersonalLibrary(http.NewServeMux()); err != nil {
		t.Fatal(err)
	}
	f := &receiptFixture{root: root, mux: http.NewServeMux()}
	if err := registerPersonalLibrary(f.mux); err != nil {
		t.Fatal(err)
	}
	f.mux.HandleFunc("/api/list", requireBrowse(handleList))
	f.mux.HandleFunc("/api/info", requireReadablePath(handleInfo))
	db.SetMaxOpenConns(1)
	return f
}

func (f *receiptFixture) library(t *testing.T, user, route, body string, want int) string {
	t.Helper()
	method := "GET"
	if body != "" {
		method = "POST"
	}
	r := f.call(method, "/api/"+route, user, []byte(body), nil)
	if r.Code != want {
		t.Fatalf("%s %s got %d instead of %d: %s", user, route, r.Code, want, r.Body.String())
	}
	if want == 200 && !json.Valid(r.Body.Bytes()) {
		t.Fatal("not json", r.Body.String())
	}
	return r.Body.String()
}

func TestLibraryDeviceVisibilityAndFreshness(t *testing.T) {
	f := libraryFixture(t)
	f.library(t, "unknown", "devices", "", 401)
	data := fmt.Sprintf(`{"id":"my-phone-1","name":"Galaxy","checkedAt":%d,"auto":true,"total":4,"confirmed":2,"pending":2,"errors":1,"private":"not stored"}`, time.Now().Unix())
	f.library(t, "owner", "devices/report", data, 200)
	f.library(t, "other", "devices/report", `{"id":"my-phone-1","name":"Other"}`, 200)
	check := func(user string, n int) []deviceSummary {
		var response struct {
			Devices []deviceSummary `json:"devices"`
		}
		result := f.library(t, user, "devices", "", 200)
		if json.Unmarshal([]byte(result), &response) != nil || len(response.Devices) != n || strings.Contains(result, "not stored") {
			t.Fatal(result)
		}
		return response.Devices
	}
	check("reader", 0)
	check("admin", 2)
	if d := check("owner", 1)[0]; d.Name != "Galaxy" || d.Stale || d.Second != -1 || d.Confirmed != 2 || d.SeenAt <= 0 || d.Username != "owner" {
		t.Fatal(d)
	}
	if !check("other", 1)[0].Stale {
		t.Fatal("unmeasured device shown as fresh")
	}
	f.library(t, "owner", "devices/report", strings.Replace(data, "Galaxy", "Renamed", 1), 200)
	if d := check("owner", 1)[0]; d.Name != "Renamed" {
		t.Fatal(d)
	}
	if _, err := db.Exec("UPDATE device_reports SET seen_at=1"); err != nil {
		t.Fatal(err)
	}
	if !check("owner", 1)[0].Stale {
		t.Fatal("old report shown as fresh")
	}
	remove := `{"id":"my-phone-1","username":"owner"}`
	f.library(t, "other", "devices/remove", remove, 404)
	f.library(t, "admin", "devices/remove", remove, 200)
	check("owner", 0)
	check("admin", 1)
}

func TestLibraryDeviceReportBounds(t *testing.T) {
	f := libraryFixture(t)
	for _, s := range []string{`{}`, `{"id":"test-0001","name":"Device","total":2,"confirmed":3}`, `{"id":"test-0001","name":"Device","checkedAt":2222222222222}`, `{"id":"test-0001","name":"Device","second":7,"secondChecked":4}`, `{"id":"test-0001","name":"Device"}{}`} {
		f.library(t, "owner", "devices/report", s, 400)
	}
	for i := 0; i < 32; i++ {
		f.library(t, "owner", "devices/report", fmt.Sprintf(`{"id":"phone-%03d","name":"phone"}`, i), 200)
	}
	f.library(t, "owner", "devices/report", `{"id":"phone-888","name":"phone"}`, 409)
	f.library(t, "owner", "devices/report", `{"id":"phone-001","name":"phone"}`, 200)
}

func TestServerCopySummaryIsSeparateAndPrivate(t *testing.T) {
	f := libraryFixture(t)
	status := filepath.Join(t.TempDir(), "status.json")
	t.Setenv("FILEHUB_ORIGINAL_BACKUP_STATUS", status)
	if err := os.WriteFile(status, []byte(`{"files":18,"completed":1,"state":"ok","checksumVerified":true,"destination":"private/path","databaseSnapshot":"night.db"}`), 0600); err != nil {
		t.Fatal(err)
	}
	public := f.library(t, "owner", "devices", "", 200)
	if strings.Contains(public, "serverBackup") {
		t.Fatal(public)
	}
	f.mux.HandleFunc("/api/backup/health", requireAuth((&managedBackup{}).health))
	health := f.library(t, "owner", "backup/health", "", 200)
	if !strings.Contains(health, `"stale":true`) || strings.Contains(health, "private/path") || strings.Contains(health, "night.db") || strings.Contains(health, `"files"`) {
		t.Fatal(health)
	}
	admin := f.library(t, "admin", "devices", "", 200)
	if !strings.Contains(admin, `"files":18`) || !strings.Contains(admin, `"stale":true`) ||
		strings.Contains(admin, "private/path") || strings.Contains(admin, "night.db") {
		t.Fatal(admin)
	}
}

func setSmartPhotos(t *testing.T) {
	t.Helper()
	date := time.Date(2026, 8, 7, 23, 59, 59, 0, time.Local)
	photoCacheMu.Lock()
	photoCacheList = []Photo{
		{Source: "T", Name: "end.mp4", Path: "Other/end.mp4", ModTime: date.Unix() + 1, IsVideo: true},
		{Source: "T", Name: "sun.jpg", Path: "Trip/sun.jpg", ModTime: date.Unix()},
		{Source: "T", Name: "moon.jpg", Path: "Trip/moon.jpg", ModTime: date.Unix() - 5},
		{Source: "T", Name: "private.jpg", Path: "Other/private.jpg", ModTime: date.Unix() - 10},
	}
	photoCacheAt = time.Now().Unix()
	photoCacheMu.Unlock()
	if _, err := db.Exec(`INSERT INTO photo_meta(source,path,lat,lon,taken) VALUES('T','Trip/moon.jpg',52.00,104.00,1),('T','Trip/sun.jpg',54,105,1)`); err != nil {
		t.Fatal(err)
	}
}

func TestSmartAlbumsDynamicAndScoped(t *testing.T) {
	f := libraryFixture(t)
	setSmartPhotos(t)
	filter := `{"name":"Август","from":"2026-08-07","to":"2026-08-07","kind":"photo"}`
	if result := f.library(t, "owner", "smart-albums/preview", filter, 200); !strings.Contains(result, `"count":3`) {
		t.Fatal(result)
	}
	if result := f.library(t, "owner", "smart-albums/save", filter, 200); !strings.Contains(result, `"id":1`) {
		t.Fatal(result)
	}
	if result := f.library(t, "admin", "smart-albums", "", 200); !strings.Contains(result, `"albums":[]`) {
		t.Fatal(result)
	}
	f.library(t, "other", "smart-albums/photos?id=1", "", 404)
	f.library(t, "other", "smart-albums/save", `{"id":1,"name":"x","kind":"video"}`, 404)
	f.library(t, "other", "smart-albums/delete", `{"id":1}`, 404)
	if _, err := db.Exec(`UPDATE users SET folder_access='{"folders":[{"source":"T","path":"Trip"}]}' WHERE username='owner'`); err != nil {
		t.Fatal(err)
	}
	if result := f.library(t, "owner", "smart-albums", "", 200); !strings.Contains(result, `"count":2`) || !strings.Contains(result, `"coverPath":"Trip/sun.jpg"`) {
		t.Fatal(result)
	}
	for i, photo := range []string{"sun.jpg", "moon.jpg"} {
		result := f.library(t, "owner", fmt.Sprintf("smart-albums/photos?id=1&limit=1&offset=%d", i), "", 200)
		if strings.Contains(result, "private") || !strings.Contains(result, photo) || !strings.Contains(result, fmt.Sprintf(`"hasMore":%t`, i == 0)) {
			t.Fatal(result)
		}
	}
	photoCacheMu.Lock()
	photoCacheList = append(photoCacheList, Photo{Source: "T", Name: "added.jpg", Path: "Trip/added.jpg", ModTime: photoCacheList[1].ModTime})
	photoCacheMu.Unlock()
	if result := f.library(t, "owner", "smart-albums/photos?id=1", "", 200); !strings.Contains(result, `"count":3`) || !strings.Contains(result, "added.jpg") {
		t.Fatal(result)
	}
	f.library(t, "owner", "smart-albums/save", `{"id":1,"name":"Байкал","query":"TRIP","lat":52,"lon":104.01,"radiusKm":2}`, 200)
	if result := f.library(t, "owner", "smart-albums/photos?id=1", "", 200); !strings.Contains(result, `"count":1`) || !strings.Contains(result, "moon.jpg") {
		t.Fatal(result)
	}
	f.library(t, "owner", "smart-albums/delete", `{"id":1}`, 200)
	f.library(t, "owner", "smart-albums/photos?id=1", "", 404)
}

func TestSmartFilterValidationAndPreview(t *testing.T) {
	f := libraryFixture(t)
	for _, bad := range []string{`{}`, `{"to":"2026-02-29"}`, `{"lat":42}`, `{"from":"2025-02-02","to":"2025-01-01"}`, `{"lat":0,"lon":1,"radiusKm":-1}`, `{"kind":"other"}`} {
		f.library(t, "reader", "smart-albums/preview", bad, 400)
	}
	f.library(t, "reader", "smart-albums/save", `{"kind":"video"}`, 400)
	setSmartPhotos(t)
	if result := f.library(t, "reader", "smart-albums/preview", `{"kind":"video"}`, 200); !strings.Contains(result, `"count":1`) || !strings.Contains(result, "end.mp4") {
		t.Fatal(result)
	}
	photoCacheMu.Lock()
	photoCacheList = make([]Photo, 35)
	photoCacheMu.Unlock()
	result := f.library(t, "owner", "smart-albums/preview", `{"kind":"photo"}`, 200)
	if strings.Count(result, `"isVideo":`) != 12 || !strings.Contains(result, `"count":35`) {
		t.Fatal(result)
	}
}

func TestPersonalLibraryNotInheritedOnRecreation(t *testing.T) {
	f := libraryFixture(t)
	f.library(t, "owner", "smart-albums/save", `{"name":"My clips","kind":"video"}`, 200)
	f.library(t, "owner", "devices/report", `{"id":"my-phone","name":"Private"}`, 200)
	if _, err := db.Exec(`DELETE FROM users WHERE username='owner';INSERT INTO users(username,role) VALUES('owner','user')`); err != nil {
		t.Fatal(err)
	}
	for _, table := range []string{"smart_albums", "device_reports"} {
		var count int
		if e := db.QueryRow("SELECT count(*) FROM " + table).Scan(&count); e != nil || count != 0 {
			t.Fatal(e, count)
		}
	}
}

func TestOfflineListRevisionAndDigest(t *testing.T) {
	f := libraryFixture(t)
	filename := filepath.Join(f.root, "ticket.txt")
	var previous string
	for _, data := range []string{"first", "other"} {
		if err := os.WriteFile(filename+"-incoming", []byte(data), 0600); err != nil {
			t.Fatal(err)
		}
		if err := os.Rename(filename+"-incoming", filename); err != nil {
			t.Fatal(err)
		}
		info := f.library(t, "owner", "info?source=T&path=ticket.txt&hash=1", "", 200)
		var d struct{ Revision, SHA256 string }
		if json.Unmarshal([]byte(info), &d) != nil || d.Revision == "" || d.Revision == previous || d.SHA256 != fmt.Sprintf("%x", sha256.Sum256([]byte(data))) {
			t.Fatal(info)
		}
		if result := f.library(t, "owner", "list?source=T&revisions=1", "", 200); !strings.Contains(result, d.Revision) {
			t.Fatal(result)
		}
		if result := f.library(t, "owner", "list?source=T", "", 200); strings.Contains(result, d.Revision) {
			t.Fatal(result)
		}
		previous = d.Revision
	}
}
