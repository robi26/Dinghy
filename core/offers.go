package core

import (
	"errors"
	"reflect"
	"strings"
	"unsafe"

	"github.com/syncthing/syncthing/lib/protocol"
	"github.com/syncthing/syncthing/lib/syncthing"
	sushitrain "t-shaped.nl/sushitrain/v2/src"
)

// PendingFolderLabel returns what the devices offering a folder call it, or ""
// if none of them named it. The client must have been started.
//
// Syncthing keeps the label with the offer, but SushitrainCore only passes on
// the folder's ID, which is often a random string. It is read from Syncthing
// itself, through an unexported field as in ReleaseLock; TestAppField fails if
// that field changes.
func PendingFolderLabel(client *sushitrain.Client, folderID string) (string, error) {
	app, err := syncthingApp(client)
	if err != nil || app == nil || app.Internals == nil {
		return "", err
	}
	peers := client.Peers()
	for i := 0; i < peers.Count(); i++ {
		device, err := protocol.DeviceIDFromString(peers.ItemAt(i))
		if err != nil {
			continue
		}
		pending, err := app.Internals.PendingFolders(device)
		if err != nil {
			return "", err
		}
		for _, offer := range pending[folderID].OfferedBy {
			// One line: the name is another device's text, shown in lists.
			if label := strings.Join(strings.Fields(offer.Label), " "); label != "" {
				return label, nil
			}
		}
	}
	return "", nil
}

func syncthingApp(client *sushitrain.Client) (*syncthing.App, error) {
	if client == nil {
		return nil, nil
	}
	field := reflect.ValueOf(client).Elem().FieldByName("app")
	if !field.IsValid() {
		return nil, errors.New("sushitrain.Client has no app field")
	}
	value := reflect.NewAt(field.Type(), unsafe.Pointer(field.UnsafeAddr())).Elem().Interface()
	app, ok := value.(*syncthing.App)
	if !ok {
		return nil, errors.New("sushitrain.Client.app is not a *syncthing.App")
	}
	return app, nil
}
