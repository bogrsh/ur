package main

import (
	"fmt"
	"os"
	"os/exec"
	"runtime"
	"sort"
	"strings"
	"syscall"
	"time"

	tea "github.com/charmbracelet/bubbletea"
	"github.com/charmbracelet/lipgloss"
)

var (
	dimStyle    = lipgloss.NewStyle().Foreground(lipgloss.Color("#7A7A7A"))
	activeTab   = lipgloss.NewStyle().Foreground(lipgloss.Color("#000000")).Background(lipgloss.Color("#FF79C6")).Padding(0, 1).Bold(true)
	inactiveTab = lipgloss.NewStyle().Foreground(lipgloss.Color("#B0B0B0")).Padding(0, 1)
	cursorStyle = lipgloss.NewStyle().Foreground(lipgloss.Color("#FF79C6")).Bold(true)
	favStyle    = lipgloss.NewStyle().Foreground(lipgloss.Color("#F1FA8C"))
	readStyle   = lipgloss.NewStyle().Foreground(lipgloss.Color("#4D4D4D"))
	titleStyle  = lipgloss.NewStyle().Foreground(lipgloss.Color("#FF79C6")).Bold(true)
	catStyle    = lipgloss.NewStyle().Foreground(lipgloss.Color("#FF79C6")).Bold(true)
)

type syncDoneMsg struct {
	status   string
	articles []Article
}

type articleLoadedMsg struct {
	link string
	text string
	err  error
}

type quitAfterSyncMsg struct{}

type FeedItem struct {
	Title    string
	Category string
	Order    int
}

type model struct {
	cfg            Config
	syncStatus     string
	quitting       bool
	allArticles    []Article
	favEntries     map[string]FavEntry
	favList        []Article
	readEntries    map[string]ReadEntry
	sessionRead    map[string]bool
	confirmReadAll bool
	feeds          []FeedItem
	selectedFeed   string
	readingArticle *Article
	rawArticleText string
	readerLines    []string
	readerOffset   int
	width          int
	height         int
	cursor         int
	activeMenu     int
	menus          []string
	lastKey        string
}

func formatShortDate(ts int64, hasTime bool) string {
	if !hasTime || ts <= 100000 {
		return "      "
	}
	t := time.Unix(ts, 0).Local()
	now := time.Now()
	if t.Year() == now.Year() && t.YearDay() == now.YearDay() {
		return fmt.Sprintf("%-6s", t.Format("15:04"))
	}
	if t.Year() == now.Year() {
		return fmt.Sprintf("%-6s", t.Format("02 Jan"))
	}
	return fmt.Sprintf("%-6s", t.Format("Jan 06"))
}

func truncateLine(s string, maxWidth int) string {
	if maxWidth <= 3 {
		return s
	}
	runes := []rune(s)
	if len(runes) <= maxWidth {
		return s
	}
	return string(runes[:maxWidth-1]) + "…"
}

func extractFeeds(articles []Article) []FeedItem {
	feedMap := make(map[string]FeedItem)
	for _, a := range articles {
		if a.FeedTitle != "" {
			if _, ok := feedMap[a.FeedTitle]; !ok {
				feedMap[a.FeedTitle] = FeedItem{
					Title:    a.FeedTitle,
					Category: a.Category,
					Order:    a.FeedOrder,
				}
			}
		}
	}
	var feeds []FeedItem
	for _, f := range feedMap {
		feeds = append(feeds, f)
	}
	sort.SliceStable(feeds, func(i, j int) bool {
		return feeds[i].Order < feeds[j].Order
	})
	return feeds
}

func backgroundRefresh(cfg Config) tea.Cmd {
	return func() tea.Msg {
		status := SyncWebDAV(cfg)
		articles, _ := LoadFeeds(configPath("subs.md"))
		return syncDoneMsg{status: status, articles: articles}
	}
}

func reloadFeeds() tea.Cmd {
	return func() tea.Msg {
		articles, _ := LoadFeeds(configPath("subs.md"))
		return syncDoneMsg{articles: articles}
	}
}

func fetchArticleCmd(link string) tea.Cmd {
	return func() tea.Msg {
		text, err := FetchArticleText(link)
		return articleLoadedMsg{link: link, text: text, err: err}
	}
}

func syncAndQuitCmd(cfg Config) tea.Cmd {
	return func() tea.Msg {
		SyncWebDAV(cfg)
		return quitAfterSyncMsg{}
	}
}

func (m *model) rebuildFavList() {
	var list []Article
	for _, entry := range m.favEntries {
		if !entry.Deleted {
			list = append(list, entry.Article)
		}
	}
	sort.SliceStable(list, func(i, j int) bool {
		return list[i].Timestamp > list[j].Timestamp
	})
	m.favList = list
}

func (m *model) reloadFromDisk() {
	favRaw, _ := os.ReadFile(configPath("fav.json"))
	m.favEntries = parseFavMap(favRaw)
	m.rebuildFavList()

	readRaw, _ := os.ReadFile(configPath("read.json"))
	m.readEntries = parseReadMap(readRaw)
}

func initialModel() model {
	cfg := LoadConfig()

	var cached []Article
	LoadJSON(configPath("cache.json"), &cached)

	m := model{
		cfg:         cfg,
		syncStatus:  "Syncing...",
		allArticles: cached,
		feeds:       extractFeeds(cached),
		width:       80,
		height:      24,
		menus:       []string{"New", "Fav", "Sub", "Cfg"},
		sessionRead: make(map[string]bool),
	}
	m.reloadFromDisk()
	m.sessionRead = make(map[string]bool)
	return m
}

func (m model) Init() tea.Cmd {
	return backgroundRefresh(m.cfg)
}

func (m *model) isFav(link string) bool {
	entry, ok := m.favEntries[link]
	return ok && !entry.Deleted
}

func (m *model) isRead(link string) bool {
	entry, ok := m.readEntries[link]
	return ok && entry.Read
}

func (m *model) toggleFav(art Article) {
	now := time.Now().Unix()
	if m.isFav(art.Link) {
		m.favEntries[art.Link] = FavEntry{
			Article:   art,
			Deleted:   true,
			UpdatedAt: now,
		}
	} else {
		m.favEntries[art.Link] = FavEntry{
			Article:   art,
			Deleted:   false,
			UpdatedAt: now,
		}
	}
	m.rebuildFavList()
	SaveJSON(configPath("fav.json"), m.favEntries)
}

func (m *model) markRead(link string) {
	if m.isRead(link) {
		return
	}
	m.readEntries[link] = ReadEntry{
		Read:      true,
		UpdatedAt: time.Now().Unix(),
	}
	SaveJSON(configPath("read.json"), m.readEntries)
}

func (m *model) markUnread(link string) {
	if !m.isRead(link) {
		return
	}
	m.readEntries[link] = ReadEntry{
		Read:      false,
		UpdatedAt: time.Now().Unix(),
	}
	SaveJSON(configPath("read.json"), m.readEntries)
}

func (m model) visibleArticles() []Article {
	switch m.menus[m.activeMenu] {
	case "Fav":
		return m.favList
	case "New":
		var unread []Article
		for _, a := range m.allArticles {
			if !m.isRead(a.Link) || m.sessionRead[a.Link] {
				unread = append(unread, a)
			}
		}
		return unread
	case "Sub":
		if m.selectedFeed != "" {
			var feedArts []Article
			for _, a := range m.allArticles {
				if a.FeedTitle == m.selectedFeed {
					feedArts = append(feedArts, a)
				}
			}
			return feedArts
		}
		return nil
	default:
		return nil
	}
}

func (m model) listLen() int {
	if m.menus[m.activeMenu] == "Sub" && m.selectedFeed == "" {
		return len(m.feeds)
	}
	return len(m.visibleArticles())
}

func wrapText(text string, maxWidth int) []string {
	if maxWidth <= 10 {
		maxWidth = 76
	}
	var result []string
	paragraphs := strings.Split(text, "\n")
	for _, p := range paragraphs {
		p = strings.TrimSpace(p)
		if p == "" {
			result = append(result, "")
			continue
		}
		words := strings.Fields(p)
		line := ""
		for _, w := range words {
			// Разбиваем слишком длинные токены (например, URL), чтобы не рвать верстку
			for len([]rune(w)) > maxWidth {
				if line != "" {
					result = append(result, line)
					line = ""
				}
				runes := []rune(w)
				result = append(result, string(runes[:maxWidth]))
				w = string(runes[maxWidth:])
			}
			if len([]rune(line))+len([]rune(w))+1 > maxWidth {
				result = append(result, line)
				line = w
			} else if line == "" {
				line = w
			} else {
				line += " " + w
			}
		}
		if line != "" {
			result = append(result, line)
		}
	}
	return result
}

func (m *model) openArticleAsync(art Article) tea.Cmd {
	m.readingArticle = &art
	m.rawArticleText = "Loading article..."
	m.readerLines = []string{"Loading article..."}
	m.readerOffset = 0
	return fetchArticleCmd(art.Link)
}

func (m model) Update(msg tea.Msg) (tea.Model, tea.Cmd) {
	switch msg := msg.(type) {
	case tea.WindowSizeMsg:
		m.width = msg.Width
		m.height = msg.Height
		if m.readingArticle != nil && m.rawArticleText != "" {
			m.readerLines = wrapText(m.rawArticleText, min(84, m.width-4))
		}
		return m, nil

	case quitAfterSyncMsg:
		return m, tea.Quit

	case articleLoadedMsg:
		if m.readingArticle != nil && m.readingArticle.Link == msg.link {
			text := msg.text
			if msg.err != nil || text == "" {
				text = "Failed to extract text from page.\nPress [b] to open in browser.\n\nURL: " + msg.link
			}
			m.rawArticleText = text
			m.readerLines = wrapText(text, min(84, m.width-4))
			m.readerOffset = 0
		}
		return m, nil

	case syncDoneMsg:
		if msg.status != "" {
			m.syncStatus = msg.status
		}
		if len(msg.articles) > 0 {
			m.allArticles = msg.articles
			m.feeds = extractFeeds(msg.articles)
		}
		m.reloadFromDisk()
		m.sessionRead = make(map[string]bool)
		if m.cursor >= m.listLen() {
			m.cursor = max(0, m.listLen()-1)
		}
		return m, nil

	case tea.KeyMsg:
		if m.quitting {
			if msg.String() == "ctrl+c" {
				return m, tea.Quit
			}
			return m, nil
		}

		k := msg.String()
		prevKey := m.lastKey
		m.lastKey = k

		if m.readingArticle != nil {
			maxView := max(5, m.height-6)
			maxOffset := max(0, len(m.readerLines)-maxView)
			switch k {
			case "ctrl+c":
				return m, tea.Quit
			case "q", "й", "h", "р", "esc":
				m.readingArticle = nil
				m.rawArticleText = ""
				m.readerLines = nil
				m.readerOffset = 0
				m.lastKey = ""
			case "g", "п":
				if prevKey == "g" || prevKey == "п" {
					m.readerOffset = 0
					m.lastKey = ""
				}
			case "G", "П":
				m.readerOffset = maxOffset
				m.lastKey = ""
			case "j", "о", "down":
				if m.readerOffset < maxOffset {
					m.readerOffset++
				}
			case "k", "л", "up":
				if m.readerOffset > 0 {
					m.readerOffset--
				}
			case "ctrl+d", " ":
				m.readerOffset = min(maxOffset, m.readerOffset+10)
			case "ctrl+u":
				m.readerOffset = max(0, m.readerOffset-10)
			case "f", "а":
				m.toggleFav(*m.readingArticle)
			case "u", "г":
				m.markUnread(m.readingArticle.Link)
			case "b", "и":
				openBrowser(m.readingArticle.Link)
			}
			return m, nil
		}

		if m.confirmReadAll {
			m.confirmReadAll = false
			if k == "y" || k == "Y" || k == "н" || k == "Н" {
				now := time.Now().Unix()
				for _, art := range m.visibleArticles() {
					m.readEntries[art.Link] = ReadEntry{Read: true, UpdatedAt: now}
					if m.menus[m.activeMenu] == "New" {
						m.sessionRead[art.Link] = true
					}
				}
				SaveJSON(configPath("read.json"), m.readEntries)
				m.syncStatus = "Marked all as read"
			} else {
				m.syncStatus = "Cancelled"
			}
			return m, nil
		}

		total := m.listLen()
		switch k {
		case "ctrl+c":
			return m, tea.Quit
		case "q", "й":
			if strings.TrimSpace(m.cfg.WebDAVURL) != "" {
				if exe, err := os.Executable(); err == nil {
					cmd := exec.Command(exe, "--sync-only")
					cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
					_ = cmd.Start()
				}
			}
			return m, tea.Quit
		case "s", "ы":
			m.cfg = LoadConfig()
			m.syncStatus = "Syncing..."
			return m, backgroundRefresh(m.cfg)
		case "r", "к":
			if m.menus[m.activeMenu] == "New" {
				m.syncStatus = "Reloading feeds..."
				return m, reloadFeeds()
			}
		case "esc":
			if m.menus[m.activeMenu] == "Sub" && m.selectedFeed != "" {

				m.selectedFeed = ""
				m.cursor = 0
			}
		case "g", "п":
			if prevKey == "g" || prevKey == "п" {
				m.cursor = 0
				m.lastKey = ""
			}
		case "G", "П":
			m.cursor = max(0, total-1)
			m.lastKey = ""
		case "j", "о", "down":
			if m.cursor < total-1 {
				m.cursor++
			}
		case "k", "л", "up":
			if m.cursor > 0 {
				m.cursor--
			}
		case "ctrl+d":
			m.cursor += 5
			if m.cursor >= total {
				m.cursor = max(0, total-1)
			}
		case "ctrl+u":
			m.cursor -= 5
			if m.cursor < 0 {
				m.cursor = 0
			}
		case "h", "р", "left":
			if m.menus[m.activeMenu] == "Sub" && m.selectedFeed != "" {
				m.selectedFeed = ""
				m.cursor = 0
			} else if m.activeMenu > 0 {
				if m.menus[m.activeMenu] == "New" {
					m.sessionRead = make(map[string]bool)
				}
				m.activeMenu--
				m.cursor = 0
			}
		case "l", "д", "right":
			if m.activeMenu < len(m.menus)-1 {
				if m.menus[m.activeMenu] == "New" {
					m.sessionRead = make(map[string]bool)
				}
				m.activeMenu++
				m.selectedFeed = ""
				m.cursor = 0
			}
		case "o", "щ", "enter":
			if m.menus[m.activeMenu] == "Sub" && m.selectedFeed == "" && len(m.feeds) > 0 {
				m.selectedFeed = m.feeds[m.cursor].Title
				m.cursor = 0
			} else {
				visible := m.visibleArticles()
				if len(visible) > 0 {
					art := visible[m.cursor]
					cmd := m.openArticleAsync(art)
					if m.menus[m.activeMenu] == "New" {
						m.markRead(art.Link)
						m.sessionRead[art.Link] = true
					}
					return m, cmd
				}
			}
		case "f", "а":
			visible := m.visibleArticles()
			if len(visible) > 0 {
				m.toggleFav(visible[m.cursor])
				if m.cursor >= m.listLen() && m.cursor > 0 {
					m.cursor--
				}
			}
		case "a", "ф":
			visible := m.visibleArticles()
			if len(visible) > 0 && (m.menus[m.activeMenu] == "New" || (m.menus[m.activeMenu] == "Sub" && m.selectedFeed != "")) {
				m.confirmReadAll = true
				m.syncStatus = fmt.Sprintf("Mark all %d as read? [y/N]", len(visible))
			}
		case "d", "в":
			visible := m.visibleArticles()
			if len(visible) > 0 && m.menus[m.activeMenu] == "New" {
				link := visible[m.cursor].Link
				m.markRead(link)
				m.sessionRead[link] = true
			}
		case "u", "г":
			visible := m.visibleArticles()
			if len(visible) > 0 && (m.menus[m.activeMenu] == "New" || (m.menus[m.activeMenu] == "Sub" && m.selectedFeed != "")) {
				link := visible[m.cursor].Link
				m.markUnread(link)
				delete(m.sessionRead, link)
			}
		case "b", "и":
			visible := m.visibleArticles()
			if len(visible) > 0 {
				art := visible[m.cursor]
				openBrowser(art.Link)
				if m.menus[m.activeMenu] == "New" {
					m.markRead(art.Link)
					m.sessionRead[art.Link] = true
				}
			}
		}
	}
	return m, nil
}
func (m model) View() string {
	var b strings.Builder
	b.WriteString("\n")
	if m.quitting {
		b.WriteString("  " + titleStyle.Render(m.syncStatus) + "\n")
		return b.String()
	}
	if m.readingArticle != nil {
		star := ""
		if m.isFav(m.readingArticle.Link) {
			star = favStyle.Render("* ")
		}
		unreadTag := ""
		if !m.isRead(m.readingArticle.Link) {
			unreadTag = favStyle.Render("[UNREAD] ")
		}
		dateInfo := ""
		if m.readingArticle.HasTime && m.readingArticle.Timestamp > 100000 {
			dateInfo = " | " + time.Unix(m.readingArticle.Timestamp, 0).Local().Format("02 Jan 2006 15:04")
		}
		header := truncateLine(m.readingArticle.Title, max(20, m.width-16))
		b.WriteString("  " + star + unreadTag + titleStyle.Render(header) + "\n")
		b.WriteString(dimStyle.Render("  "+m.readingArticle.FeedTitle+dateInfo+" | [h/q] back  [j/k] scroll  [gg/G] top/end  [f] fav  [u] unread  [b] browser") + "\n\n")
		maxView := max(5, m.height-6)
		end := min(len(m.readerLines), m.readerOffset+maxView)
		for i := m.readerOffset; i < end; i++ {
			b.WriteString("  " + m.readerLines[i] + "\n")
		}
		return b.String()
	}
	var contentLines []string
	currentMenu := m.menus[m.activeMenu]
	availHeight := max(5, m.height-4)
	maxLineW := max(20, m.width-2)
	if currentMenu == "Cfg" {
		urlDisplay := m.cfg.WebDAVURL
		if urlDisplay == "" {
			urlDisplay = "(not configured)"
		}
		contentLines = append(contentLines, "  "+titleStyle.Render("Configuration & Sync"))
		contentLines = append(contentLines, "")
		contentLines = append(contentLines, fmt.Sprintf("  WebDAV URL:   %s", urlDisplay))
		contentLines = append(contentLines, fmt.Sprintf("  WebDAV User:  %s", m.cfg.WebDAVUser))
		contentLines = append(contentLines, fmt.Sprintf("  Sync Status:  %s", m.syncStatus))
		contentLines = append(contentLines, dimStyle.Render("  Config file:  ~/.config/ur/config.json"))
		contentLines = append(contentLines, "")
		contentLines = append(contentLines, "  "+titleStyle.Render("Shortcuts"))
		contentLines = append(contentLines, "")
		contentLines = append(contentLines, "  j / k         move down / up")
		contentLines = append(contentLines, "  Ctrl+d / u    jump 5 lines down / up")
		contentLines = append(contentLines, "  gg / G        jump to top / bottom")
		contentLines = append(contentLines, "  h / l         switch menu tabs (or back)")
		contentLines = append(contentLines, "  o / Enter     open article in terminal (or open feed)")
		contentLines = append(contentLines, "  b             open in browser")
		contentLines = append(contentLines, "  f             toggle favorite")
		contentLines = append(contentLines, "  d             mark as read")
		contentLines = append(contentLines, "  u             mark as unread (in Sub / reader)")
		contentLines = append(contentLines, "  r             reload feeds (in New)")
		contentLines = append(contentLines, "  s             sync WebDAV now")
		contentLines = append(contentLines, "  q             quit & sync")
	} else if currentMenu == "Sub" && m.selectedFeed == "" {
		if len(m.feeds) == 0 {
			contentLines = append(contentLines, dimStyle.Render("  Loading feeds..."))
		} else {
			var subLines []string
			cursorLineIdx := 0
			lastCat := ""
			for i, feed := range m.feeds {
				if feed.Category != "" && feed.Category != lastCat {
					if len(subLines) > 0 {
						subLines = append(subLines, "")
					}
					subLines = append(subLines, "  "+catStyle.Render("## "+feed.Category))
					lastCat = feed.Category
				}
				if i == m.cursor {
					cursorLineIdx = len(subLines)
				}
				cursor := "  "
				if i == m.cursor {
					cursor = cursorStyle.Render("> ")
				}
				unreadCount := 0
				totalCount := 0
				for _, a := range m.allArticles {
					if a.FeedTitle == feed.Title {
						totalCount++
						if !m.isRead(a.Link) {
							unreadCount++
						}
					}
				}
				counter := fmt.Sprintf("(%d/%d)", unreadCount, totalCount)
				subLines = append(subLines, fmt.Sprintf("%s%s %s", cursor, feed.Title, dimStyle.Render(counter)))
			}
			start := 0
			if cursorLineIdx >= availHeight {
				start = cursorLineIdx - availHeight + 1
			}
			end := min(len(subLines), start+availHeight)
			contentLines = append(contentLines, subLines[start:end]...)
		}
	} else {
		listHeight := availHeight
		if currentMenu == "Sub" && m.selectedFeed != "" {
			contentLines = append(contentLines, dimStyle.Render("  <- "+m.selectedFeed+" (h/Esc to back)"))
			contentLines = append(contentLines, "")
			listHeight = max(3, availHeight-2)
		}
		visible := m.visibleArticles()
		if len(visible) == 0 {
			contentLines = append(contentLines, dimStyle.Render("  No articles in this section."))
		} else {
			start := 0
			if m.cursor >= listHeight {
				start = m.cursor - listHeight + 1
			}
			end := min(len(visible), start+listHeight)
			for i := start; i < end; i++ {
				art := visible[i]
				cursor := "  "
				if i == m.cursor {
					cursor = cursorStyle.Render("> ")
				}
				dateStr := dimStyle.Render(formatShortDate(art.Timestamp, art.HasTime) + " ")
				star := ""
				if m.isFav(art.Link) {
					star = favStyle.Render("* ")
				}
				prefixLen := 2 + 7
				if star != "" {
					prefixLen += 2
				}
				isRead := m.isRead(art.Link)
				if currentMenu == "Sub" {
					title := truncateLine(art.Title, maxLineW-prefixLen)
					if isRead {
						contentLines = append(contentLines, fmt.Sprintf("%s%s%s%s", cursor, dateStr, star, readStyle.Render(title)))
					} else {
						contentLines = append(contentLines, fmt.Sprintf("%s%s%s%s", cursor, dateStr, star, title))
					}
				} else {
					feedPrefixLen := prefixLen + len([]rune(art.FeedTitle)) + 2
					title := truncateLine(art.Title, maxLineW-feedPrefixLen)
					if isRead {
						contentLines = append(contentLines, fmt.Sprintf("%s%s%s%s: %s", cursor, dateStr, star, readStyle.Render(art.FeedTitle), readStyle.Render(title)))
					} else {
						contentLines = append(contentLines, fmt.Sprintf("%s%s%s%s: %s", cursor, dateStr, star, dimStyle.Render(art.FeedTitle), title))
					}
				}
			}
		}
	}
	for _, line := range contentLines {
		b.WriteString(line + "\n")
	}
	usedLines := 1 + len(contentLines)
	padLines := max(1, m.height-usedLines-2)
	for i := 0; i < padLines; i++ {
		b.WriteString("\n")
	}
	unreadTotal := 0
	for _, a := range m.allArticles {
		if !m.isRead(a.Link) {
			unreadTotal++
		}
	}
	var tabs []string
	for i, name := range m.menus {
		label := name
		if name == "New" && unreadTotal > 0 {
			label = fmt.Sprintf("New (%d)", unreadTotal)
		}
		if i == m.activeMenu {
			tabs = append(tabs, activeTab.Render(label))
		} else {
			tabs = append(tabs, inactiveTab.Render(label))
		}
	}
	b.WriteString("  " + strings.Join(tabs, " ") + dimStyle.Render("   "+m.syncStatus))
	return b.String()
}
func openBrowser(url string) {
	switch runtime.GOOS {
	case "linux":
		if _, err := os.Stat("/proc/sys/fs/binfmt_misc/WSLInterop"); err == nil {
			_ = exec.Command("cmd.exe", "/c", "start", "", url).Start()
			return
		}
		_ = exec.Command("xdg-open", url).Start()
	case "darwin":
		_ = exec.Command("open", url).Start()
	default:
		_ = exec.Command("rundll32", "url.dll,FileProtocolHandler", url).Start()
	}
}
func main() {
	if len(os.Args) > 1 && os.Args[1] == "--sync-only" {
		SyncWebDAV(LoadConfig())
		return
	}
	p := tea.NewProgram(initialModel(), tea.WithAltScreen())
	if _, err := p.Run(); err != nil {
		fmt.Printf("Error: %v", err)
		os.Exit(1)
	}
}
