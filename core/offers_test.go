package core

import (
	"reflect"
	"testing"

	"github.com/syncthing/syncthing/lib/syncthing"
	sushitrain "t-shaped.nl/sushitrain/v2/src"
)

// Fails when SushitrainCore renames or retypes the field PendingFolderLabel
// reaches by reflection, which would silently turn offers back into bare IDs.
func TestAppField(t *testing.T) {
	field, ok := reflect.TypeOf(sushitrain.Client{}).FieldByName("app")
	if !ok {
		t.Fatal("sushitrain.Client has no app field")
	}
	if want := reflect.TypeOf((*syncthing.App)(nil)); field.Type != want {
		t.Fatalf("app is %v, want %v", field.Type, want)
	}
}

func TestPendingFolderLabelBeforeLoad(t *testing.T) {
	for _, client := range []*sushitrain.Client{nil, {}} {
		if label, err := PendingFolderLabel(client, "x"); err != nil || label != "" {
			t.Fatalf("label=%q err=%v", label, err)
		}
	}
}
