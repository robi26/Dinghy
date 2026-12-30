package core

import (
	"errors"
	"os"

	"github.com/syncthing/syncthing/lib/fs"
)

const (
	// PhotoNotAFile is returned by PhotoOpener.OpenFd for an entry that exists
	// but has no file behind it: a directory, or the folder's own markers.
	PhotoNotAFile = -1
	// PhotoNotFound is returned by PhotoOpener.OpenFd for a path that is not in
	// the library.
	PhotoNotFound = -2

	// maxPhotoOpens bounds how many photos are being opened at once. A peer may
	// have a couple of thousand requests outstanding, each waiting in a call
	// into Java, which takes an OS thread of its own.
	maxPhotoOpens = 16
)

// PhotoOpener opens the photos of a virtual photo folder.
type PhotoOpener interface {
	// OpenFd returns a readable, seekable file descriptor for the photo at
	// path, which the caller then owns, or one of the constants above.
	OpenFd(uri string, path string) (int, error)
}

// RegisterPhotoFilesystem registers fsType as the filesystem treeType, which
// has to be registered with SushitrainCore already, except that its files are
// read through opener.
//
// SushitrainCore's custom filesystem reads a whole file into memory every time
// it is opened, and Syncthing opens a file once for each block a peer requests.
// Peers request many blocks at once, so a few large photos were enough to use
// up the app's heap, and one larger than the heap could not be read at all.
// With a file descriptor only the requested block is read.
func RegisterPhotoFilesystem(fsType string, treeType string, opener PhotoOpener) {
	opens := make(chan struct{}, maxPhotoOpens)
	fs.RegisterFilesystemType(fs.FilesystemType(fsType), func(uri string, _ ...fs.Option) (fs.Filesystem, error) {
		return &photoFilesystem{
			Filesystem: fs.NewFilesystem(fs.FilesystemType(treeType), uri),
			fsType:     fs.FilesystemType(fsType),
			opener:     opener,
			opens:      opens,
		}, nil
	})
}

// photoFilesystem is the tree filesystem with its own way of opening files.
type photoFilesystem struct {
	fs.Filesystem
	fsType fs.FilesystemType
	opener PhotoOpener
	opens  chan struct{}
}

func (p *photoFilesystem) Type() fs.FilesystemType {
	return p.fsType
}

func (p *photoFilesystem) Open(name string) (fs.File, error) {
	return p.OpenFile(name, os.O_RDONLY, 0)
}

func (p *photoFilesystem) OpenFile(name string, flags int, mode fs.FileMode) (fs.File, error) {
	if flags&(os.O_WRONLY|os.O_RDWR|os.O_CREATE|os.O_TRUNC|os.O_APPEND) != 0 {
		return nil, errors.New("the photo folder is read-only")
	}
	p.opens <- struct{}{}
	fd, err := p.opener.OpenFd(p.URI(), name)
	<-p.opens
	switch {
	case err != nil:
		return nil, err
	case fd == PhotoNotAFile:
		return p.Filesystem.OpenFile(name, flags, mode)
	case fd < 0:
		return nil, fs.ErrNotExist
	}
	return &photoFile{File: os.NewFile(uintptr(fd), name), tree: p.Filesystem, name: name}, nil
}

// photoFile reads a photo from its file descriptor, and describes it as the
// tree does, whose size and date are the ones in the index.
type photoFile struct {
	*os.File
	tree fs.Filesystem
	name string
}

func (f *photoFile) Name() string {
	return f.name
}

func (f *photoFile) Stat() (fs.FileInfo, error) {
	return f.tree.Lstat(f.name)
}
