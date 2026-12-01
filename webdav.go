package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"time"
)

type Config struct {
	WebDAVURL  string `json:"webdav_url"`
	WebDAVUser string `json:"webdav_user"`
	WebDAVPass string `json:"webdav_pass"`
}

// SyncState хранит состояние элемента с меткой времени (Last-Write-Wins)
type ReadEntry struct {
	Read      bool  `json:"read"`
	UpdatedAt int64 `json:"updated_at"`
}

type FavEntry struct {
	Article   Article `json:"article"`
	Deleted   bool    `json:"deleted"`
	UpdatedAt int64   `json:"updated_at"`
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
	var bodyReader io.Reader
	if body != nil {
		bodyReader = bytes.NewReader(body)
	}
	req, err := http.NewRequest(method, fullURL, bodyReader)
	if err != nil {
		return nil, nil, 0, err
	}
	if user != "" || pass != "" {
		req.SetBasicAuth(user, pass)
	}
	resp, err := sharedHTTPClient.Do(req)
	if err != nil {
		return nil, nil, 0, err
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, maxBodyBytes))
	return data, resp.Header, resp.StatusCode, nil
}

func syncSubsMarkdown(dirURL string, cfg Config) {
	localPath := configPath("subs.md")
	localData, localErr := os.ReadFile(localPath)
	localInfo, statErr := os.Stat(localPath)
	hasLocal := localErr == nil && statErr == nil && len(strings.TrimSpace(string(localData))) > 0

	remoteData, headers, code, err := davRequest("GET", dirURL+"/subs.md", cfg.WebDAVUser, cfg.WebDAVPass, nil)
	hasRemote := err == nil && code == 200 && len(strings.TrimSpace(string(remoteData))) > 0

	if !hasLocal && hasRemote {
		_ = os.WriteFile(localPath, remoteData, 0644)
		return
	}
	if hasLocal && !hasRemote {
		_, _, _, _ = davRequest("PUT", dirURL+"/subs.md", cfg.WebDAVUser, cfg.WebDAVPass, localData)
		return
	}
	if hasLocal && hasRemote {
		if lm := headers.Get("Last-Modified"); lm != "" {
			if remoteTime, parseErr := http.ParseTime(lm); parseErr == nil {
				// Если облачный файл новее локального больше чем на 2 секунды — качаем его
				if remoteTime.After(localInfo.ModTime().Add(2 * time.Second)) {
					_ = os.WriteFile(localPath, remoteData, 0644)
					return
				}
			}
		}
		if !bytes.Equal(bytes.TrimSpace(localData), bytes.TrimSpace(remoteData)) {
			_, _, _, _ = davRequest("PUT", dirURL+"/subs.md", cfg.WebDAVUser, cfg.WebDAVPass, localData)
		}
	}
}

func parseReadMap(raw []byte) map[string]ReadEntry {
	res := make(map[string]ReadEntry)
	if len(raw) == 0 {
		return res
	}
	// Пробуем новый формат (map[string]ReadEntry)
	if json.Unmarshal(raw, &res) == nil && len(res) > 0 {
		return res
	}
	// Фоллбэк на старый формат ([]string) для обратной совместимости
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
	// Фоллбэк на старый формат ([]Article)
	var legacy []Article
	if json.Unmarshal(raw, &legacy) == nil {
		now := time.Now().Unix()
		for _, art := range legacy {
			res[art.Link] = FavEntry{Article: art, Deleted: false, UpdatedAt: now}
		}
	}
	return res
}

func SyncWebDAV(cfg Config) string {
	base := strings.TrimRight(cfg.WebDAVURL, "/")
	if base == "" {
		return "Local mode (set webdav_url in config.json)"
	}

	dirURL := base + "/ur"
	_, _, _, err := davRequest("MKCOL", dirURL, cfg.WebDAVUser, cfg.WebDAVPass, nil)
	if err != nil {
		return fmt.Sprintf("Sync error: %v", err)
	}

	// 1. Синхронизация subs.md по времени модификации
	syncSubsMarkdown(dirURL, cfg)

	// 2. Слияние read.json (Last-Write-Wins + очистка старше 60 дней)
	localReadRaw, _ := os.ReadFile(configPath("read.json"))
	mergedRead := parseReadMap(localReadRaw)

	if remoteRaw, _, code, err := davRequest("GET", dirURL+"/read.json", cfg.WebDAVUser, cfg.WebDAVPass, nil); err == nil && code == 200 {
		remoteRead := parseReadMap(remoteRaw)
		for link, rEntry := range remoteRead {
			if lEntry, exists := mergedRead[link]; !exists || rEntry.UpdatedAt > lEntry.UpdatedAt {
				mergedRead[link] = rEntry
			}
		}
	}

	cutoff := time.Now().Add(-60 * 24 * time.Hour).Unix()
	for link, entry := range mergedRead {
		if entry.UpdatedAt > 0 && entry.UpdatedAt < cutoff {
			delete(mergedRead, link)
		}
	}

	SaveJSON(configPath("read.json"), mergedRead)
	if data, err := json.MarshalIndent(mergedRead, "", "  "); err == nil {
		_, _, _, _ = davRequest("PUT", dirURL+"/read.json", cfg.WebDAVUser, cfg.WebDAVPass, data)
	}

	// 3. Слияние fav.json (Last-Write-Wins с поддержкой удаления)
	localFavRaw, _ := os.ReadFile(configPath("fav.json"))
	mergedFav := parseFavMap(localFavRaw)

	if remoteRaw, _, code, err := davRequest("GET", dirURL+"/fav.json", cfg.WebDAVUser, cfg.WebDAVPass, nil); err == nil && code == 200 {
		remoteFav := parseFavMap(remoteRaw)
		for link, rEntry := range remoteFav {
			if lEntry, exists := mergedFav[link]; !exists || rEntry.UpdatedAt > lEntry.UpdatedAt {
				mergedFav[link] = rEntry
			}
		}
	}

	SaveJSON(configPath("fav.json"), mergedFav)
	if data, err := json.MarshalIndent(mergedFav, "", "  "); err == nil {
		_, _, _, _ = davRequest("PUT", dirURL+"/fav.json", cfg.WebDAVUser, cfg.WebDAVPass, data)
	}

	return "OK (" + time.Now().Format("15:04:05") + ")"
}
