package main

import (
	"bufio"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	readability "github.com/go-shiori/go-readability"
	"github.com/mmcdole/gofeed"
	"golang.org/x/text/encoding/charmap"
)

const (
	maxBodyBytes    = 5 * 1024 * 1024
	maxConcurrency  = 15
	userAgentString = "Mozilla/5.0 (X11; Linux x86_64) UR-RSS-Reader/1.0"
)

var sharedHTTPClient = &http.Client{
	Timeout: 15 * time.Second,
	Transport: &http.Transport{
		MaxIdleConns:        30,
		MaxIdleConnsPerHost: 5,
		IdleConnTimeout:     30 * time.Second,
	},
}

type Article struct {
	FeedTitle string `json:"feed_title"`
	Category  string `json:"category"`
	Title     string `json:"title"`
	Link      string `json:"link"`
	Timestamp int64  `json:"timestamp"`
	HasTime   bool   `json:"has_time"`
	FeedOrder int    `json:"feed_order"`
}

type FeedSource struct {
	URL        string
	CustomName string
	Category   string
	Order      int
}

func configPath(name string) string {
	home, _ := os.UserHomeDir()
	dir := filepath.Join(home, ".config", "ur")
	_ = os.MkdirAll(dir, 0755)
	return filepath.Join(dir, name)
}

func LoadJSON[T any](filename string, target *T) {
	data, err := os.ReadFile(filename)
	if err == nil {
		_ = json.Unmarshal(data, target)
	}
}

func SaveJSON(filename string, data any) {
	bytes, err := json.MarshalIndent(data, "", "  ")
	if err != nil {
		return
	}
	tmp := filename + ".tmp"
	if err := os.WriteFile(tmp, bytes, 0644); err == nil {
		_ = os.Rename(tmp, filename)
	}
}

func decodeBytesToUTF8(raw []byte) string {
	head := strings.ToLower(string(raw[:min(len(raw), 250)]))
	if strings.Contains(head, "koi8-r") {
		if decoded, err := charmap.KOI8R.NewDecoder().Bytes(raw); err == nil {
			s := string(decoded)
			s = strings.Replace(s, "encoding=\"koi8-r\"", "encoding=\"utf-8\"", 1)
			s = strings.Replace(s, "encoding=\"KOI8-R\"", "encoding=\"utf-8\"", 1)
			return s
		}
	}
	if strings.Contains(head, "windows-1251") {
		if decoded, err := charmap.Windows1251.NewDecoder().Bytes(raw); err == nil {
			s := string(decoded)
			s = strings.Replace(s, "encoding=\"windows-1251\"", "encoding=\"utf-8\"", 1)
			s = strings.Replace(s, "encoding=\"Windows-1251\"", "encoding=\"utf-8\"", 1)
			return s
		}
	}
	return string(raw)
}
func ParseSubsMarkdown(filename string) ([]FeedSource, error) {
	file, err := os.Open(filename)
	if err != nil {
		return nil, err
	}
	defer file.Close()

	var sources []FeedSource
	scanner := bufio.NewScanner(file)
	order := 0
	currentCategory := ""

	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" {
			continue
		}
		if strings.HasPrefix(line, "##") {
			currentCategory = strings.TrimSpace(strings.TrimLeft(line, "#"))
			continue
		}
		if strings.HasPrefix(line, "#") {
			continue
		}
		line = strings.TrimLeft(line, "-* ")
		line = strings.TrimSpace(line)

		var rawURL, customName string
		if idx := strings.Index(line, "#"); idx != -1 {
			rawURL = strings.TrimSpace(line[:idx])
			customName = strings.TrimSpace(line[idx+1:])
		} else {
			rawURL = line
		}

		if strings.HasPrefix(rawURL, "http://") || strings.HasPrefix(rawURL, "https://") {
			sources = append(sources, FeedSource{
				URL:        rawURL,
				CustomName: customName,
				Category:   currentCategory,
				Order:      order,
			})
			order++
		}
	}
	return sources, nil
}

func LoadFeeds(filename string) ([]Article, error) {
	sources, err := ParseSubsMarkdown(filename)
	if err != nil {
		return nil, err
	}

	var wg sync.WaitGroup
	var mu sync.Mutex
	var articles []Article
	sem := make(chan struct{}, maxConcurrency)

	for _, src := range sources {
		wg.Add(1)
		go func(s FeedSource) {
			defer wg.Done()
			sem <- struct{}{}
			defer func() { <-sem }()

			req, err := http.NewRequest("GET", s.URL, nil)
			if err != nil {
				return
			}
			req.Header.Set("User-Agent", userAgentString)
			resp, err := sharedHTTPClient.Do(req)
			if err != nil {
				return
			}
			defer resp.Body.Close()

			rawBytes, err := io.ReadAll(io.LimitReader(resp.Body, maxBodyBytes))
			if err != nil {
				return
			}
			xmlStr := decodeBytesToUTF8(rawBytes)

			fp := gofeed.NewParser()
			feed, err := fp.ParseString(xmlStr)
			if err != nil {
				return
			}

			feedName := strings.TrimSpace(feed.Title)
			if s.CustomName != "" {
				feedName = s.CustomName
			}

			limit := min(15, len(feed.Items))
			var batch []Article
			for i, item := range feed.Items[:limit] {
				var ts int64
				hasTime := false
				if item.PublishedParsed != nil {
					ts = item.PublishedParsed.Unix()
					hasTime = true
				} else if item.UpdatedParsed != nil {
					ts = item.UpdatedParsed.Unix()
					hasTime = true
				} else {
					ts = int64(limit - i)
				}
				batch = append(batch, Article{
					FeedTitle: feedName,
					Category:  s.Category,
					Title:     strings.TrimSpace(item.Title),
					Link:      item.Link,
					Timestamp: ts,
					HasTime:   hasTime,
					FeedOrder: s.Order,
				})
			}
			mu.Lock()
			articles = append(articles, batch...)
			mu.Unlock()
		}(src)
	}
	wg.Wait()

	sort.SliceStable(articles, func(i, j int) bool {
		if articles[i].Timestamp != articles[j].Timestamp {
			return articles[i].Timestamp > articles[j].Timestamp
		}
		if articles[i].FeedOrder != articles[j].FeedOrder {
			return articles[i].FeedOrder < articles[j].FeedOrder
		}
		return articles[i].Title < articles[j].Title
	})

	SaveJSON(configPath("cache.json"), articles)
	return articles, nil
}

func FetchArticleText(rawURL string) (string, error) {
	req, err := http.NewRequest("GET", rawURL, nil)
	if err != nil {
		return "", err
	}
	req.Header.Set("User-Agent", userAgentString)

	resp, err := sharedHTTPClient.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()

	rawBytes, err := io.ReadAll(io.LimitReader(resp.Body, maxBodyBytes))
	if err != nil {
		return "", err
	}
	htmlStr := decodeBytesToUTF8(rawBytes)

	parsedURL, err := url.Parse(rawURL)
	if err != nil {
		return "", err
	}
	article, err := readability.FromReader(strings.NewReader(htmlStr), parsedURL)
	if err != nil {
		return "", err
	}

	var cleanLines []string
	emptyCount := 0
	for _, rawLine := range strings.Split(article.TextContent, "\n") {
		trimmed := strings.TrimSpace(rawLine)
		if trimmed == "" {
			emptyCount++
			if emptyCount <= 1 {
				cleanLines = append(cleanLines, "")
			}
		} else {
			emptyCount = 0
			cleanLines = append(cleanLines, trimmed)
		}
	}
	return strings.TrimSpace(strings.Join(cleanLines, "\n")), nil
}
