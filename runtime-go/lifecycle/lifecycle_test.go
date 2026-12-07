package lifecycle

import (
	"os"
	"path/filepath"
	"sort"
	"testing"
)

func contains(xs []uint64, v uint64) bool {
	for _, x := range xs {
		if x == v {
			return true
		}
	}
	return false
}

func TestLeaseLifecycle(t *testing.T) {
	r := NewRegistry(5)
	r.RegisterSession(1)

	// 发布 v1
	if ok, err := r.Publish(1, 100, 1001, 5001, 7, "snapshot-5001.bin"); !ok || err != nil {
		t.Fatalf("publish 5001: ok=%v err=%v", ok, err)
	}
	// 当前版本即使 lease=0 也不回收
	if !r.IsCurrent(5001) {
		t.Fatal("5001 should be current")
	}
	if m, ok := r.SnapshotMetaOf(5001); !ok || m.Leases != 0 || !m.IsCurrent {
		t.Fatalf("5001 meta: %+v ok=%v", m, ok)
	}

	// Reader A/B 持有 v1
	r.Acquire(1, 5001)
	r.RegisterSession(2)
	r.Acquire(2, 5001)
	if m, _ := r.SnapshotMetaOf(5001); m.Leases != 2 {
		t.Fatalf("expected 2 leases, got %d", m.Leases)
	}
	// 幂等 acquire 不重复计数
	r.Acquire(1, 5001)
	if m, _ := r.SnapshotMetaOf(5001); m.Leases != 2 {
		t.Fatalf("idempotent acquire failed, leases=%d", m.Leases)
	}

	// 发布 v2：v1 降级；因仍有 2 个 lease，不回收
	if ok, err := r.Publish(1, 100, 1001, 5002, 8, "snapshot-5002.bin"); !ok || err != nil {
		t.Fatalf("publish 5002: %v %v", ok, err)
	}
	if r.IsCurrent(5001) || !r.IsCurrent(5002) {
		t.Fatal("current pointer not advanced")
	}
	if _, ok := r.SnapshotMetaOf(5001); !ok {
		t.Fatal("5001 should survive (leases held)")
	}

	// 释放两个租约：v1 归零且非当前 -> 回收
	r.Release(1, 5001)
	if _, ok := r.SnapshotMetaOf(5001); !ok {
		t.Fatal("5001 should still exist (1 lease left)")
	}
	r.Release(2, 5001)
	if _, ok := r.SnapshotMetaOf(5001); ok {
		t.Fatal("5001 should be reclaimed after last release")
	}
	if !contains(r.Reclaimed(), 5001) {
		t.Fatalf("reclaimed log missing 5001: %v", r.Reclaimed())
	}
	// 重复 release 幂等
	r.Release(2, 5001)
}

func TestStaleVersionDiscard(t *testing.T) {
	r := NewRegistry(5)
	r.Publish(1, 100, 1001, 5001, 7, "a")
	r.Publish(1, 100, 1001, 5002, 8, "b")

	if !r.ShouldDiscard(100, 7) {
		t.Fatal("version 7 should be discarded (< 8)")
	}
	if r.ShouldDiscard(100, 8) {
		t.Fatal("version 8 is current, must not discard")
	}
	if r.ShouldDiscard(100, 9) {
		t.Fatal("future version must not discard")
	}
	// 乱序发布被拒绝
	if ok, err := r.Publish(1, 100, 1001, 5003, 6, "c"); ok || err == nil {
		t.Fatalf("stale publish should fail: ok=%v err=%v", ok, err)
	}
	if !contains(r.Discarded(), 5003) {
		t.Fatalf("discarded log missing 5003: %v", r.Discarded())
	}
	if _, ok := r.SnapshotMetaOf(5003); ok {
		t.Fatal("discarded snapshot must not be tracked")
	}
}

func TestSessionHeartbeatTimeout(t *testing.T) {
	r := NewRegistry(3)
	r.RegisterSession(1)
	r.Publish(1, 100, 1001, 6001, 1, "a")
	r.Acquire(1, 6001)
	// 发布 v2 使 v1 非当前，但 v1 仍被 session 1 持有
	r.Publish(1, 100, 1001, 6002, 2, "b")
	if _, ok := r.SnapshotMetaOf(6001); !ok {
		t.Fatal("6001 held by session, must survive")
	}

	// 推进时钟但未超时
	r.Tick()
	r.Tick()
	if len(r.ReclaimExpired()) != 0 {
		t.Fatal("session not expired yet")
	}

	// 心跳刷新
	r.Heartbeat(1)
	r.Tick()
	r.Tick()
	r.Tick()
	if len(r.ReclaimExpired()) != 0 {
		t.Fatal("heartbeat should prevent expiry")
	}

	// 继续推进超过阈值
	r.Tick()
	r.Tick()
	r.Tick()
	r.Tick()
	expired := r.ReclaimExpired()
	if len(expired) != 1 || expired[0] != 1 {
		t.Fatalf("expected session 1 expired, got %v", expired)
	}
	if _, ok := r.SnapshotMetaOf(6001); ok {
		t.Fatal("6001 should be reclaimed after session expiry")
	}
	if sessions := r.SessionsView(); len(sessions) != 0 {
		t.Fatalf("expired session should be removed: %v", sessions)
	}
	// 当前版本 6002 不受影响
	if !r.IsCurrent(6002) {
		t.Fatal("current 6002 must survive session expiry")
	}
}

func TestMultiSessionIsolation(t *testing.T) {
	r := NewRegistry(5)
	r.RegisterSession(1)
	r.RegisterSession(2)
	r.Publish(1, 100, 1001, 7001, 1, "a")
	r.Acquire(1, 7001)
	r.Acquire(2, 7001)
	r.Publish(1, 100, 1001, 7002, 2, "b") // 7001 非当前，仍有 2 lease

	// session 1 崩溃超时，session 2 仍活跃：
	// 先推进 3 tick，再给 session 2 心跳（使其 lastSeen=3），再推进 3 tick，
	// 此时 session1 已空闲 6 tick（>5 过期），session2 仅空闲 3 tick（未过期）。
	for i := 0; i < 3; i++ {
		r.Tick()
	}
	r.Heartbeat(2)
	for i := 0; i < 3; i++ {
		r.Tick()
	}
	r.ReclaimExpired()
	if _, ok := r.SnapshotMetaOf(7001); !ok {
		t.Fatal("7001 still held by active session 2")
	}
	if m, _ := r.SnapshotMetaOf(7001); m.Leases != 1 {
		t.Fatalf("expected 1 remaining lease, got %d", m.Leases)
	}
}

func TestPublishReclaimsZeroLeaseImmediately(t *testing.T) {
	r := NewRegistry(5)
	r.RegisterSession(1)
	r.Publish(1, 100, 1001, 8001, 1, "a")
	// 8001 lease=0，发布 v2 后应立即回收
	r.Publish(1, 100, 1001, 8002, 2, "b")
	if _, ok := r.SnapshotMetaOf(8001); ok {
		t.Fatal("zero-lease old version should be reclaimed on publish")
	}
	reclaimed := r.Reclaimed()
	sort.Slice(reclaimed, func(i, j int) bool { return reclaimed[i] < reclaimed[j] })
	if !contains(reclaimed, 8001) {
		t.Fatalf("reclaim log: %v", reclaimed)
	}
}

func TestCleanupOrphans(t *testing.T) {
	dir := t.TempDir()
	// 已发布 .bin + 两个孤儿 .tmp（模拟发布中途崩溃）
	for _, name := range []string{"snapshot-5001.bin", "snapshot-5002.tmp", "snapshot-5003.tmp"} {
		if err := os.WriteFile(filepath.Join(dir, name), []byte("x"), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	removed, err := CleanupOrphans(dir)
	if err != nil {
		t.Fatal(err)
	}
	if len(removed) != 2 {
		t.Fatalf("expected 2 orphans removed, got %v", removed)
	}
	if _, err := os.Stat(filepath.Join(dir, "snapshot-5001.bin")); err != nil {
		t.Fatal("published .bin must be preserved")
	}
	// 再次清理幂等
	if again, _ := CleanupOrphans(dir); len(again) != 0 {
		t.Fatalf("cleanup should be idempotent: %v", again)
	}
}

func TestConcurrentAccess(t *testing.T) {
	r := NewRegistry(5)
	r.RegisterSession(1)
	r.Publish(1, 100, 1001, 9001, 1, "a")
	const n = 100
	done := make(chan struct{}, n)
	for i := 0; i < n; i++ {
		go func(sid uint64) {
			r.Acquire(sid, 9001)
			_ = r.IsCurrent(9001)
			_ = r.ShouldDiscard(100, 1)
			r.Release(sid, 9001)
			r.SnapshotsView()
			done <- struct{}{}
		}(uint64(i + 1))
	}
	for i := 0; i < n; i++ {
		<-done
	}
	// 当前版本 lease 可能不为 0（并发 acquire/release 配对），但不应崩溃或被回收
	if _, ok := r.SnapshotMetaOf(9001); !ok {
		t.Fatal("current snapshot must survive concurrent access")
	}
}
