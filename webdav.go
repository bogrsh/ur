package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"strings"
	"sync"
	"syscall"
	"time"
)

type Config struct {
	WebDAVURL  string `json:"webdav_url"`
	WebDAVUser string `json:"webdav_user"`
	WebDAVPass string `json:"webdav_pass"`
}

type ReadEntry struct {
	Read      bool  `json:"read"`
	UpdatedAt int64 `json:"updated_at"`
}

type FavEntry struct {
	Article   Article `json:"article"`
	Deleted   bool    `json:"deleted"`
	UpdatedAt int64   `json:"updated_at"`
}

// Отдельный клиент для WebDAV: таймаут 30с и не более 2 одновременных соединений на хост (защита от троттлинга Mail.ru)
var davHTTPClient = &http.Client{
	Timeout: 30 * time.Second,
	Transport: &http.Transport{
		MaxIdleConns:        10,
		MaxIdleConnsPerHost: 2,
		MaxConnsPerHost:     2,
		IdleConnTimeout:     60 * time.Second,
	},
}

func LoadConfig() Config {
	var cfg Config
	if _, err := os.Stat(configPath("config.json")); os.IsNotExist(err) {
		cfg = Config{}
		SaveJSON(configPath("config.json"), cfg)
		return cfg
	}
	LoadJSON(configPath("config.json"), &cfg)
	return cfg
}

func davRequest(method, fullURL, user, pass string, body []byte) ([]byte, http.Header, int, error) {
	var lastErr error
	for attempt := 0; attempt < 2; attempt++ {
		var bodyReader io.Reader
		if body != nil {
			bodyReader = bytes.NewReader(body)
		}
		req, err := http.NewRequest(method, fullURL, bodyReader)
		if err != nil {
			return nil, nil, 0, err
		}
		req.Header.Set("User-Agent", userAgentString)
		if user != "" || pass != "" {
			req.SetBasicAuth(user, pass)
		}
		resp, err := davHTTPClient.Do(req)
		if err != nil {
			lastErr = err
			var netErr net.Error
			if errors.As(err, &netErr) && netErr.Timeout() {
				time.Sleep(500 * time.Millisecond)
				continue
			}
			return nil, nil, 0, err
		}
		data, _ := io.ReadAll(io.LimitReader(resp.Body, maxBodyBytes))
		resp.Body.Close()
		return data, resp.Header, resp.StatusCode, nil
	}
	return nil, nil, 0, lastErr
}

func putWithAutoMkcol(dirURL, fileURL string, cfg Config, data []byte) error {
	_, _, code, err := davRequest("PUT", fileURL, cfg.WebDAVUser, cfg.WebDAVPass, data)
	if err == nil && (code < 200 || code >= 300) {
		_, _, _, _ = davRequest("MKCOL", dirURL + "/", cfg.WebDAVUser, cfg.WebDAVPass, nil)
		_, _, code, err = davRequest("PUT", fileURL, cfg.WebDAVUser, cfg.WebDAVPass, data)
	}
	if err != nil {
		return err
	}
	if code < 200 || code >= 300 {
		return fmt.Errorf("HTTP %d", code)
	}
	return nil
}

func syncSubsMarkdown(dirURL string, cfg Config) error {
	localPath := configPath("subs.md")
	localData, localErr := os.ReadFile(localPath)
	localInfo, statErr := os.Stat(localPath)
	hasLocal := localErr == nil && statErr == nil && len(strings.TrimSpace(string(localData))) > 0

	remoteData, headers, code, err := davRequest("GET", dirURL+"/subs.md", cfg.WebDAVUser, cfg.WebDAVPass, nil)
	if err != nil {
		return err
	}
	hasRemote := code == 200 && len(strings.TrimSpace(string(remoteData))) > 0

	if !hasLocal && hasRemote {
		return os.WriteFile(localPath, remoteData, 0644)
	}
	if hasLocal && !hasRemote {
		return putWithAutoMkcol(dirURL, dirURL+"/subs.md", cfg, localData)
	}
	if hasLocal && hasRemote {
		if lm := headers.Get("Last-Modified"); lm != "" {
			if remoteTime, parseErr := http.ParseTime(lm); parseErr == nil {
				if remoteTime.After(localInfo.ModTime().Add(2 * time.Second)) {
					return os.WriteFile(localPath, remoteData, 0644)
				}
			}
		}
		if !bytes.Equal(bytes.TrimSpace(localData), bytes.TrimSpace(remoteData)) {
			return putWithAutoMkcol(dirURL, dirURL+"/subs.md", cfg, localData)
		}
	}
	return nil
}

func parseReadMap(raw []byte) map[string]ReadEntry {
	res := make(map[string]ReadEntry)
	if len(raw) == 0 {
		return res
	}
	if json.Unmarshal(raw, &res) == nil && len(res) > 0 {
		return res
	}
	var legacy []string
	if json.Unmarshal(raw, &legacy) == nil {
		now := time.Now().Unix()
		for _, link := range legacy {
			res[link] = ReadEntry{Read: true, UpdatedAt: now}
		}
	}
	return res
}

func parseFavMap(raw []byte) map[string]FavEntry {
	res := make(map[string]FavEntry)
	if len(raw) == 0 {
		return res
	}
	if json.Unmarshal(raw, &res) == nil && len(res) > 0 {
		return res
	}
	var legacy []Article
	if json.Unmarshal(raw, &legacy) == nil {
		now := time.Now().Unix()
		for _, art := range legacy {
			res[art.Link] = FavEntry{Article: art, Deleted: false, UpdatedAt: now}
		}
	}
	return res
}

func syncReadJSON(dirURL string, cfg Config) error {
	localReadRaw, _ := os.ReadFile(configPath("read.json"))
	mergedRead := parseReadMap(localReadRaw)

	remoteRead := make(map[string]ReadEntry)
	hasRemote := false
	if remoteRaw, _, code, err := davRequest("GET", dirURL+"/read.json", cfg.WebDAVUser, cfg.WebDAVPass, nil); err != nil {
		return err
	} else if code == 200 {
		remoteRead = parseReadMap(remoteRaw)
		hasRemote = true
	}

	changed := false
	for link, rEntry := range remoteRead {
		if lEntry, exists := mergedRead[link]; !exists || rEntry.UpdatedAt > lEntry.UpdatedAt {
			mergedRead[link] = rEntry
			changed = true
		}
	}

	cutoff := time.Now().Add(-60 * 24 * time.Hour).Unix()
	for link, entry := range mergedRead {
		if entry.UpdatedAt > 0 && entry.UpdatedAt < cutoff {
			delete(mergedRead, link)
			changed = true
		}
	}

	SaveJSON(configPath("read.json"), mergedRead)

	needUpload := !hasRemote || len(mergedRead) != len(remoteRead) || changed
	if !needUpload {
		for link, lEntry := range mergedRead {
			if rEntry, ok := remoteRead[link]; !ok || lEntry.UpdatedAt > rEntry.UpdatedAt {
				needUpload = true
				break
			}
		}
	}

	if needUpload {
		if data, err := json.MarshalIndent(mergedRead, "", "  "); err == nil {
			return putWithAutoMkcol(dirURL, dirURL+"/read.json", cfg, data)
		}
	}
	return nil
}

func syncFavJSON(dirURL string, cfg Config) error {
	localFavRaw, _ := os.ReadFile(configPath("fav.json"))
	mergedFav := parseFavMap(localFavRaw)

	remoteFav := make(map[string]FavEntry)
	hasRemote := false
	if remoteRaw, _, code, err := davRequest("GET", dirURL+"/fav.json", cfg.WebDAVUser, cfg.WebDAVPass, nil); err != nil {
		return err
	} else if code == 200 {
		remoteFav = parseFavMap(remoteRaw)
		hasRemote = true
	}

	for link, rEntry := range remoteFav {
		if lEntry, exists := mergedFav[link]; !exists || rEntry.UpdatedAt > lEntry.UpdatedAt {
			mergedFav[link] = rEntry
		}
	}

	SaveJSON(configPath("fav.json"), mergedFav)

	needUpload := !hasRemote || len(mergedFav) != len(remoteFav)
	if !needUpload {
		for link, lEntry := range mergedFav {
			if rEntry, ok := remoteFav[link]; !ok || lEntry.UpdatedAt > rEntry.UpdatedAt {
				needUpload = true
				break
			}
		}
	}

	if needUpload {
		if data, err := json.MarshalIndent(mergedFav, "", "  "); err == nil {
			return putWithAutoMkcol(dirURL, dirURL+"/fav.json", cfg, data)
		}
	}
	return nil
}

func formatSyncError(err error) string {
	var netErr net.Error
	if errors.As(err, &netErr) && netErr.Timeout() {
		return "Sync timeout (will retry)"
	}
	msg := err.Error()
	if idx := strings.LastIndex(msg, ": "); idx != -1 {
		msg = msg[idx+2:]
	}
	return "Sync error: " + msg
}

func SyncWebDAV(cfg Config) string {
	base := strings.TrimRight(cfg.WebDAVURL, "/")
	if base == "" {
		return "Local mode (set webdav_url in config.json)"
	}

	lockFile, err := os.OpenFile(configPath("sync.lock"), os.O_CREATE|os.O_RDWR, 0644)
	if err == nil {
		_ = syscall.Flock(int(lockFile.Fd()), syscall.LOCK_EX)
		defer func() {
			_ = syscall.Flock(int(lockFile.Fd()), syscall.LOCK_UN)
			_ = lockFile.Close()
		}()
	}

	dirURL := base + "/ur"

	var wg sync.WaitGroup
	errs := make([]error, 3)

	wg.Add(3)
	go func() {
		defer wg.Done()
		errs[0] = syncSubsMarkdown(dirURL, cfg)
	}()
	go func() {
		defer wg.Done()
		errs[1] = syncReadJSON(dirURL, cfg)
	}()
	go func() {
		defer wg.Done()
		errs[2] = syncFavJSON(dirURL, cfg)
	}()
	wg.Wait()

	for _, e := range errs {
		if e != nil {
			return formatSyncError(e)
		}
	}

	return "OK (" + time.Now().Format("15:04:05") + ")"
}
