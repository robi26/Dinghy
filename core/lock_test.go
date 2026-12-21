package core

import (
	"path/filepath"
	"reflect"
	"testing"
	"unsafe"

	"github.com/gofrs/flock"
	sushitrain "t-shaped.nl/sushitrain/v2/src"
)

// Fails when SushitrainCore renames or retypes the lock ReleaseLock reaches by
// reflection, so an engine update cannot quietly bring the restart bug back.
func TestAppLockField(t *testing.T) {
	field, ok := reflect.TypeOf(sushitrain.Client{}).FieldByName("appLock")
	if !ok {
		t.Fatal("sushitrain.Client has no appLock field")
	}
	if want := reflect.TypeOf((*flock.Flock)(nil)); field.Type != want {
		t.Fatalf("appLock is %v, want %v", field.Type, want)
	}
}

func TestReleaseLockWithoutLock(t *testing.T) {
	if err := ReleaseLock(nil); err != nil {
		t.Fatalf("nil client: %v", err)
	}
	if err := ReleaseLock(&sushitrain.Client{}); err != nil {
		t.Fatalf("client that never loaded: %v", err)
	}
}

// A lock held through the field is released, so that a second lock on the same
// file, as the next client in the process takes it, succeeds.
func TestReleaseLockUnlocks(t *testing.T) {
	path := filepath.Join(t.TempDir(), "syncthing.lock")
	held := flock.New(path)
	if locked, err := held.TryLock(); err != nil || !locked {
		t.Fatalf("could not take the first lock: locked=%v err=%v", locked, err)
	}

	client := &sushitrain.Client{}
	field := reflect.ValueOf(client).Elem().FieldByName("appLock")
	reflect.NewAt(field.Type(), unsafe.Pointer(field.UnsafeAddr())).Elem().Set(reflect.ValueOf(held))

	if locked, _ := flock.New(path).TryLock(); locked {
		t.Fatal("a second lock succeeded while the first was held; the test proves nothing")
	}
	if err := ReleaseLock(client); err != nil {
		t.Fatalf("ReleaseLock: %v", err)
	}
	next := flock.New(path)
	locked, err := next.TryLock()
	if err != nil || !locked {
		t.Fatalf("lock still held after ReleaseLock: locked=%v err=%v", locked, err)
	}
	next.Unlock()
}

// The path that broke, with real clients: Load takes the lock, a second client
// in the same process cannot load while it is held, and after ReleaseLock it
// can. This also fails if Load ever stops assigning the field ReleaseLock
// reaches, which TestAppLockField alone would not notice.
//
// Start and Stop are left out: Start brings up Syncthing's listeners and
// discovery, and Stop does not touch the lock (that is the bug), so the lock
// is in the same state with or without them.
func TestReleaseLockLetsTheNextClientLoad(t *testing.T) {
	config, files := t.TempDir(), t.TempDir()

	first := sushitrain.NewClient(config, files, false)
	if err := first.Load(false); err != nil {
		t.Fatalf("first Load: %v", err)
	}
	lock, err := appLock(first)
	if err != nil || lock == nil || !lock.Locked() {
		t.Fatalf("Load did not leave its lock in appLock: lock=%v err=%v", lock, err)
	}

	blocked := sushitrain.NewClient(config, files, false)
	if err := blocked.Load(false); err == nil {
		t.Fatal("a second client loaded while the first held the lock; the test proves nothing")
	}

	if err := ReleaseLock(first); err != nil {
		t.Fatalf("ReleaseLock: %v", err)
	}
	next := sushitrain.NewClient(config, files, false)
	if err := next.Load(false); err != nil {
		t.Fatalf("Load after ReleaseLock: %v", err)
	}
	if err := ReleaseLock(next); err != nil {
		t.Fatalf("ReleaseLock of the next client: %v", err)
	}
}
