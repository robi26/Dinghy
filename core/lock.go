package core

import (
	"errors"
	"reflect"
	"unsafe"

	"github.com/gofrs/flock"
	sushitrain "t-shaped.nl/sushitrain/v2/src"
)

// ReleaseLock releases the instance lock a client took in Load.
//
// SushitrainCore's Stop shuts Syncthing down but keeps the lock, which on iOS
// does not matter: the process ends with the app. On Android the process
// outlives a stopped engine, and the lock is an flock on a file descriptor the
// stopped client still holds, so the next client in the same process failed to
// load with "it appears it is already running" until the process was killed.
// Call this after Stop, or after a Load that failed once it had the lock.
//
// The lock is an unexported field, and SushitrainCore is used unmodified, so it
// is reached by reflection. TestAppLockField fails if the field is renamed or
// changes type, rather than this silently doing nothing.
func ReleaseLock(client *sushitrain.Client) error {
	lock, err := appLock(client)
	if err != nil || lock == nil {
		return err
	}
	return lock.Unlock()
}

func appLock(client *sushitrain.Client) (*flock.Flock, error) {
	if client == nil {
		return nil, nil
	}
	field := reflect.ValueOf(client).Elem().FieldByName("appLock")
	if !field.IsValid() {
		return nil, errors.New("sushitrain.Client has no appLock field")
	}
	value := reflect.NewAt(field.Type(), unsafe.Pointer(field.UnsafeAddr())).Elem().Interface()
	lock, ok := value.(*flock.Flock)
	if !ok {
		return nil, errors.New("sushitrain.Client.appLock is not a *flock.Flock")
	}
	return lock, nil
}
