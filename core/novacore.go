package novacore

import (
	"fmt"
	"runtime"
	"runtime/debug"
	"sync"

	"github.com/xjasonlyu/tun2socks/v2/engine"
	"github.com/xtls/xray-core/core"
	_ "github.com/xtls/xray-core/main/distro/all"
)

var (
	mu           sync.Mutex
	xrayInstance *core.Instance
	running      bool
)

func init() {
	// RAM optimization: cap Go heap aggressively for mobile devices
	debug.SetMemoryLimit(36 * 1024 * 1024) // 36 MB soft limit
	debug.SetGCPercent(40)
}

// Start launches Xray-core (local SOCKS5 on 127.0.0.1:10808) and binds tun2socks to tunFd.
func Start(tunFd int, configJson string) error {
	mu.Lock()
	defer mu.Unlock()

	if running {
		stopLocked()
	}

	instance, err := core.StartInstance("json", []byte(configJson))
	if err != nil {
		return fmt.Errorf("xray start failed: %w", err)
	}

	key := &engine.Key{
		MTU:      1400,
		Device:   fmt.Sprintf("fd://%d", tunFd),
		Proxy:    "socks5://127.0.0.1:10808",
		LogLevel: "silent",
	}
	engine.Insert(key)
	engine.Start()

	xrayInstance = instance
	running = true
	return nil
}

// Stop shuts down tun2socks and Xray-core and returns freed memory to Android.
func Stop() error {
	mu.Lock()
	defer mu.Unlock()
	stopLocked()
	return nil
}

func IsRunning() bool {
	mu.Lock()
	defer mu.Unlock()
	return running
}

func stopLocked() {
	if running {
		engine.Stop()
	}
	if xrayInstance != nil {
		_ = xrayInstance.Close()
		xrayInstance = nil
	}
	running = false
	runtime.GC()
	debug.FreeOSMemory()
}
