package main

import (
	"database/sql"
	"encoding/json"
	"errors"
	"math"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// A rule never grants access to media. Resolve it over the caller's current
// timeline on every read so folders, removals and new photos take effect.
type smartRule struct {
	ID       int64    `json:"id"`
	Name     string   `json:"name"`
	From     string   `json:"from"`
	To       string   `json:"to"`
	Query    string   `json:"query"`
	Kind     string   `json:"kind"`
	Lat      *float64 `json:"lat,omitempty"`
	Lon      *float64 `json:"lon,omitempty"`
	RadiusKM *float64 `json:"radiusKm,omitempty"`
}

type smartSummary struct {
	smartRule
	Count       int    `json:"count"`
	CoverSource string `json:"coverSource"`
	CoverPath   string `json:"coverPath"`
}
type smartFilter struct {
	rule       smartRule
	start, end int64
	needle     string
}

func (rule smartRule) compile(preview bool) (smartFilter, bool) {
	rule.Name = strings.TrimSpace(rule.Name)
	rule.Query = strings.TrimSpace(rule.Query)
	if rule.Kind == "" {
		rule.Kind = "all"
	}
	f := smartFilter{rule: rule, needle: strings.ToLower(rule.Query)}
	if (!preview && rule.Name == "") || !personalLabel(rule.Name, 96) || !personalLabel(rule.Query, 160) || rule.ID < 0 {
		return f, false
	}
	if rule.Kind != "all" && rule.Kind != "photo" && rule.Kind != "video" {
		return f, false
	}
	if rule.From != "" {
		from, err := time.ParseInLocation(time.DateOnly, rule.From, time.Local)
		if err != nil {
			return f, false
		}
		f.start = from.Unix()
	}
	if rule.To != "" {
		to, err := time.ParseInLocation(time.DateOnly, rule.To, time.Local)
		if err != nil {
			return f, false
		}
		f.end = to.AddDate(0, 0, 1).Unix()
		if rule.From != "" && f.end <= f.start {
			return f, false
		}
	}
	if rule.Lat != nil || rule.Lon != nil || rule.RadiusKM != nil {
		if rule.Lat == nil || rule.Lon == nil || rule.RadiusKM == nil || math.Abs(*rule.Lat) > 90 || math.Abs(*rule.Lon) > 180 || *rule.RadiusKM < 0.1 || *rule.RadiusKM > 20000 {
			return f, false
		}
	}
	return f, rule.From != "" || rule.To != "" || rule.Query != "" || rule.Kind != "all" || rule.Lat != nil
}

type smartPoint struct{ lat, lon float64 }
type smartGPS map[photoMetaID]smartPoint

func readSmartGPS(r *http.Request) (smartGPS, error) {
	rows, err := db.QueryContext(r.Context(), `SELECT source,path,lat,lon FROM photo_meta WHERE
 lat BETWEEN -90 AND 90 AND lon BETWEEN -180 AND 180 AND (lat<>0 OR lon<>0)`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	gps := smartGPS{}
	for rows.Next() {
		var key photoMetaID
		var point smartPoint
		if err := rows.Scan(&key.source, &key.path, &point.lat, &point.lon); err != nil {
			return nil, err
		}
		gps[key] = point
	}
	return gps, rows.Err()
}

func (f smartFilter) matches(p Photo, gps smartGPS) bool {
	if f.rule.From != "" && p.ModTime < f.start || f.rule.To != "" && p.ModTime >= f.end {
		return false
	}
	if f.rule.Kind == "video" && !p.IsVideo || f.rule.Kind == "photo" && p.IsVideo {
		return false
	}
	if f.needle != "" && !strings.Contains(strings.ToLower(p.Path), f.needle) {
		return false
	}
	if f.rule.Lat == nil {
		return true
	}
	point, ok := gps[photoMetaID{p.Source, p.Path}]
	if !ok {
		return false
	}
	const rad = math.Pi / 180
	a := math.Sin((point.lat - *f.rule.Lat) * rad / 2)
	b := math.Sin((point.lon - *f.rule.Lon) * rad / 2)
	h := a*a + math.Cos(point.lat*rad)*math.Cos(*f.rule.Lat*rad)*b*b
	return 2*6371.0088*math.Asin(math.Sqrt(min(1, h))) <= *f.rule.RadiusKM
}

func handleSmartAlbums(w http.ResponseWriter, r *http.Request) {
	owner, ok := personalOwner(w, r)
	if !ok {
		return
	}
	rows, err := db.QueryContext(r.Context(), "SELECT id,rule FROM smart_albums WHERE owner_id=? ORDER BY id DESC", owner)
	if err != nil {
		personalError(w)
		return
	}
	var filters []smartFilter
	needGPS := false
	for rows.Next() {
		var rule smartRule
		var raw string
		var id int64
		if rows.Scan(&id, &raw) != nil || json.Unmarshal([]byte(raw), &rule) != nil {
			rows.Close()
			personalError(w)
			return
		}
		rule.ID = id
		f, ok := rule.compile(false)
		if !ok {
			rows.Close()
			personalError(w)
			return
		}
		filters = append(filters, f)
		needGPS = needGPS || rule.Lat != nil
	}
	rows.Close()
	if rows.Err() != nil {
		personalError(w)
		return
	}
	var gps smartGPS
	if needGPS {
		gps, err = readSmartGPS(r)
		if err != nil {
			personalError(w)
			return
		}
	}
	out := make([]smartSummary, len(filters))
	if len(out) > 0 {
		photos := profilePhotos(r)
		for i, f := range filters {
			if r.Context().Err() != nil {
				return
			}
			summary := smartSummary{smartRule: f.rule}
			for _, p := range photos {
				if !f.matches(p, gps) {
					continue
				}
				if summary.Count == 0 {
					summary.CoverSource, summary.CoverPath = p.Source, p.Path
				}
				summary.Count++
			}
			out[i] = summary
		}
	}
	writeJSON(w, map[string]any{"albums": out})
}

func smartPage(w http.ResponseWriter, r *http.Request, f smartFilter, offset, limit int) {
	var gps smartGPS
	var err error
	if f.rule.Lat != nil {
		gps, err = readSmartGPS(r)
		if err != nil {
			personalError(w)
			return
		}
	}
	list := []Photo{}
	count := 0
	for _, p := range profilePhotos(r) {
		if f.matches(p, gps) {
			if count >= offset && len(list) < limit {
				list = append(list, p)
			}
			count++
		}
	}
	writeJSON(w, map[string]any{"photos": list, "total": count, "count": count, "hasMore": offset < count-len(list)})
}

func handleSmartPhotos(w http.ResponseWriter, r *http.Request) {
	owner, ok := personalOwner(w, r)
	if !ok {
		return
	}
	q := r.URL.Query()
	id, err := strconv.ParseInt(q.Get("id"), 10, 64)
	if err != nil || id < 1 {
		http.Error(w, "bad album id", 400)
		return
	}
	offset, limit := 0, photosCap
	if q.Get("offset") != "" {
		offset, err = strconv.Atoi(q.Get("offset"))
		if err != nil || offset < 0 {
			http.Error(w, "bad offset", 400)
			return
		}
	}
	if q.Get("limit") != "" {
		limit, err = strconv.Atoi(q.Get("limit"))
		if err != nil || limit < 1 || limit > photosCap {
			http.Error(w, "bad limit", 400)
			return
		}
	}
	var raw string
	var rule smartRule
	err = db.QueryRowContext(r.Context(), "SELECT rule FROM smart_albums WHERE owner_id=? AND id=?", owner, id).Scan(&raw)
	if errors.Is(err, sql.ErrNoRows) {
		http.NotFound(w, r)
		return
	}
	if err != nil || json.Unmarshal([]byte(raw), &rule) != nil {
		personalError(w)
		return
	}
	f, ok := rule.compile(false)
	if !ok {
		personalError(w)
		return
	}
	smartPage(w, r, f, offset, limit)
}

func handleSmartPreview(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "private, no-store")
	var rule smartRule
	if !readPersonalJSON(w, r, &rule) {
		return
	}
	f, ok := rule.compile(true)
	if !ok {
		http.Error(w, "invalid smart album filter", 400)
		return
	}
	smartPage(w, r, f, 0, 12)
}

func handleSmartSave(w http.ResponseWriter, r *http.Request) {
	owner, ok := personalOwner(w, r)
	if !ok {
		return
	}
	var rule smartRule
	if !readPersonalJSON(w, r, &rule) {
		return
	}
	f, ok := rule.compile(false)
	if !ok {
		http.Error(w, "invalid smart album", 400)
		return
	}
	raw, err := json.Marshal(f.rule)
	if err != nil {
		personalError(w)
		return
	}
	id := rule.ID
	if id == 0 {
		err = db.QueryRowContext(r.Context(), `INSERT INTO smart_albums(owner_id,rule)
     SELECT ?,? WHERE (SELECT COUNT(*) FROM smart_albums WHERE owner_id=?)<32 RETURNING id`, owner, string(raw), owner).Scan(&id)
		if errors.Is(err, sql.ErrNoRows) {
			http.Error(w, "smart album limit reached", 409)
			return
		}
	} else {
		err = db.QueryRowContext(r.Context(), "UPDATE smart_albums SET rule=? WHERE id=? AND owner_id=? RETURNING id", string(raw), id, owner).Scan(&id)
		if errors.Is(err, sql.ErrNoRows) {
			http.NotFound(w, r)
			return
		}
	}
	if err != nil {
		personalError(w)
		return
	}
	writeJSON(w, map[string]int64{"id": id})
}

func handleSmartDelete(w http.ResponseWriter, r *http.Request) {
	owner, ok := personalOwner(w, r)
	if !ok {
		return
	}
	var req struct {
		ID int64 `json:"id"`
	}
	if !readPersonalJSON(w, r, &req) {
		return
	}
	result, err := db.ExecContext(r.Context(), "DELETE FROM smart_albums WHERE owner_id=? AND id=?", owner, req.ID)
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
