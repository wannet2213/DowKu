package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"net/url"
	"os"
	"strings"
	"sync/atomic"
	"time"

	"github.com/iawia002/lux/extractors"
	_ "github.com/iawia002/lux/extractors/bilibili"
	_ "github.com/iawia002/lux/extractors/facebook"
	_ "github.com/iawia002/lux/extractors/instagram"
	_ "github.com/iawia002/lux/extractors/tiktok"
	"github.com/iawia002/lux/request"
)

func main() {
	if len(os.Args) != 2 {
		os.Exit(2)
	}
	defer func() {
		if recover() != nil {
			fmt.Fprintln(os.Stderr, "Lux could not read the media")
			os.Exit(1)
		}
	}()
	link := os.Args[1]
	parsed, err := url.Parse(link)
	if err != nil || !supported(parsed) {
		os.Exit(2)
	}
	configureResolver(os.Getenv("DOWKU_DNS"))
	request.SetOptions(request.Options{RetryTimes: 1, Silent: true})
	items, err := extractors.Extract(link, extractors.Options{})
	if err != nil || json.NewEncoder(os.Stdout).Encode(items) != nil {
		os.Exit(1)
	}
}

func supported(link *url.URL) bool {
	if (link.Scheme != "http" && link.Scheme != "https") || link.User != nil {
		return false
	}
	host := strings.ToLower(link.Hostname())
	for _, root := range []string{"instagram.com", "facebook.com", "tiktok.com", "bilibili.com", "b23.tv"} {
		if host == root || strings.HasSuffix(host, "."+root) {
			return true
		}
	}
	return false
}

func configureResolver(dns string) {
	servers := strings.Fields(dns)
	if len(servers) == 0 {
		return
	}
	var next atomic.Uint32
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
			server := servers[(next.Add(1)-1)%uint32(len(servers))]
			dialer := net.Dialer{Timeout: 3 * time.Second}
			return dialer.DialContext(ctx, network, net.JoinHostPort(server, "53"))
		},
	}
}
