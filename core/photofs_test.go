package core

import (
	"bytes"
	"errors"
	"io"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"

	"github.com/syncthing/syncthing/lib/fs"
	sushitrain "t-shaped.nl/sushitrain/v2/src"
)

type testEntry struct {
	name     string
	children []*testEntry
	size     int
	text     string
}

func (e *testEntry) Name() string             { return e.name }
func (e *testEntry) IsDir() bool              { return e.children != nil }
func (e *testEntry) ChildCount() (int, error) { return len(e.children), nil }
func (e *testEntry) ModifiedTime() int64      { return 1000 }
func (e *testEntry) ChildAt(i int) (sushitrain.CustomFileEntry, error) {
	return e.children[i], nil
}

func (e *testEntry) Bytes() (int, error) {
	if e.text != "" {
		return len(e.text), nil
	}
	return e.size, nil
}

// Data is what must not be called for a photo: it is all of it in memory.
func (e *testEntry) Data() ([]byte, error) {
	if e.text == "" {
		return nil, errors.New("read a whole photo")
	}
	return []byte(e.text), nil
}

type testTree struct{ root *testEntry }

func (t *testTree) Root(string) (sushitrain.CustomFileEntry, error) { return t.root, nil }

type testOpener struct {
	file          string
	busy, busiest atomic.Int32
}

func (o *testOpener) OpenFd(_ string, path string) (int, error) {
	now := o.busy.Add(1)
	defer o.busy.Add(-1)
	for old := o.busiest.Load(); now > old && !o.busiest.CompareAndSwap(old, now); old = o.busiest.Load() {
	}
	switch path {
	case "2026/12/a.jpg":
		return syscall.Open(o.file, syscall.O_RDONLY|syscall.O_CLOEXEC, 0)
	case ".stignore":
		return PhotoNotAFile, nil
	case "broken.jpg":
		return 0, errors.New("no access")
	}
	return PhotoNotFound, nil
}

func newTestPhotoFS(t *testing.T) (fs.Filesystem, *testOpener, []byte) {
	t.Helper()
	content := bytes.Repeat([]byte("0123456789abcdef"), 64*1024)
	file := filepath.Join(t.TempDir(), "a.jpg")
	if err := os.WriteFile(file, content, 0o600); err != nil {
		t.Fatal(err)
	}
	root := &testEntry{children: []*testEntry{
		{name: ".stignore", text: "# empty\n"},
		{name: "2026", children: []*testEntry{
			{name: "12", children: []*testEntry{{name: "a.jpg", size: len(content)}}},
		}},
	}}
	opener := &testOpener{file: file}
	name := "test." + t.Name()
	sushitrain.RegisterCustomFilesystemType(name+".tree", &testTree{root})
	RegisterPhotoFilesystem(name, name+".tree", opener)
	return fs.NewFilesystem(fs.FilesystemType(name), "{}"), opener, content
}

func TestPhotoIsReadInParts(t *testing.T) {
	photos, _, content := newTestPhotoFS(t)

	file, err := photos.Open("2026/12/a.jpg")
	if err != nil {
		t.Fatal(err)
	}
	defer file.Close()

	part := make([]byte, 1000)
	if n, err := file.ReadAt(part, 4096); n != len(part) || err != nil || !bytes.Equal(part, content[4096:5096]) {
		t.Fatalf("ReadAt: n=%d err=%v", n, err)
	}
	if all, err := io.ReadAll(file); err != nil || !bytes.Equal(all, content) {
		t.Fatalf("read %d bytes, err=%v", len(all), err)
	}
	if info, err := file.Stat(); err != nil || info.Size() != int64(len(content)) || info.ModTime().Unix() != 1000 {
		t.Fatalf("info=%v err=%v", info, err)
	}
}

func TestPhotoFilesystemErrors(t *testing.T) {
	photos, _, _ := newTestPhotoFS(t)

	if _, err := photos.Open("2026/12/gone.jpg"); !fs.IsNotExist(err) {
		t.Errorf("missing photo: %v", err)
	}
	if _, err := photos.Open("broken.jpg"); err == nil || fs.IsNotExist(err) {
		t.Errorf("a photo that cannot be read must not look deleted: %v", err)
	}
	if _, err := photos.OpenFile("2026/12/a.jpg", os.O_RDWR, 0); err == nil {
		t.Error("opened for writing")
	}
	file, err := photos.Open(".stignore")
	if err != nil {
		t.Fatal(err)
	}
	defer file.Close()
	if text, err := io.ReadAll(file); err != nil || string(text) != "# empty\n" {
		t.Errorf("marker: %q err=%v", text, err)
	}
}

func TestPhotoOpensAreBounded(t *testing.T) {
	photos, opener, content := newTestPhotoFS(t)

	var wg sync.WaitGroup
	for i := range 500 {
		wg.Go(func() {
			file, err := photos.Open("2026/12/a.jpg")
			if err != nil {
				t.Error(err)
				return
			}
			defer file.Close()
			part := make([]byte, 1024)
			offset := i * 1024
			if _, err := file.ReadAt(part, int64(offset)); err != nil || !bytes.Equal(part, content[offset:offset+1024]) {
				t.Errorf("block %d: %v", i, err)
			}
		})
	}
	wg.Wait()
	if busiest := opener.busiest.Load(); busiest > maxPhotoOpens {
		t.Errorf("%d opens at once", busiest)
	}
}
