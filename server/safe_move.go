package main

import (
	"bytes"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"

	"golang.org/x/sys/unix"
)

// filesEqual only considers regular files. A destination symlink must never
// be followed while resolving an upload collision.
func filesEqual(a, b string) (bool, error) {
	return compareFiles(a, b, make([]byte, 128<<10), make([]byte, 128<<10))
}

func compareFiles(a, b string, ab, bb []byte) (bool, error) {
	as, err := os.Lstat(a)
	if err != nil {
		return false, err
	}
	bs, err := os.Lstat(b)
	if err != nil {
		return false, err
	}
	if !as.Mode().IsRegular() || !bs.Mode().IsRegular() || as.Size() != bs.Size() {
		return false, nil
	}
	af, err := os.Open(a)
	if err != nil {
		return false, err
	}
	defer af.Close()
	bf, err := os.Open(b)
	if err != nil {
		return false, err
	}
	defer bf.Close()
	for {
		an, ae := af.Read(ab)
		bn, be := bf.Read(bb)
		if an != bn || !bytes.Equal(ab[:an], bb[:bn]) {
			return false, nil
		}
		if ae == io.EOF && be == io.EOF {
			return true, nil
		}
		if ae != nil && ae != io.EOF {
			return false, ae
		}
		if be != nil && be != io.EOF {
			return false, be
		}
	}
}

// renameNoReplace is an atomic move that cannot replace a destination created
// by another Filehub request or by a client of the same storage volume.
func renameNoReplace(src, dst string) error {
	if src == dst {
		return nil
	}
	return unix.Renameat2(unix.AT_FDCWD, src, unix.AT_FDCWD, dst, unix.RENAME_NOREPLACE)
}

var errMoveChanged = errors.New("files changed during the move; check both folders before retrying")

type moveEntry struct {
	rel          string
	source, copy os.FileInfo
}

type movePlan []moveEntry

// Keep the exact set of names and identities that this operation may remove.
func captureMove(src string) (movePlan, error) {
	var plan movePlan
	err := filepath.WalkDir(src, func(path string, d os.DirEntry, err error) error {
		if err != nil {
			return err
		}
		info, err := d.Info()
		if err != nil {
			return err
		}
		if !info.IsDir() && !info.Mode().IsRegular() {
			return os.ErrInvalid
		}
		rel, err := filepath.Rel(src, path)
		if err == nil {
			plan = append(plan, moveEntry{rel: rel, source: info})
		}
		return err
	})
	return plan, err
}

func moveUnchanged(path string, expected os.FileInfo) bool {
	info, err := os.Lstat(path)
	return err == nil && expected != nil && os.SameFile(info, expected) &&
		info.Mode() == expected.Mode() && info.Size() == expected.Size() &&
		info.ModTime().Equal(expected.ModTime())
}

func (plan movePlan) verify(src, staged string) error {
	for i := range plan {
		entry := &plan[i]
		from, to := filepath.Join(src, entry.rel), filepath.Join(staged, entry.rel)
		if !moveUnchanged(from, entry.source) {
			return errMoveChanged
		}
		info, err := os.Lstat(to)
		if err != nil || info.IsDir() != entry.source.IsDir() {
			return errMoveChanged
		}
		entry.copy = info
	}
	return plan.verifyContents(src, staged)
}

// Different bytes can have identical metadata, including on filesystems
// where two writes land in the same clock tick. Check before publication
// and again after detaching the source, reusing buffers across a whole tree.
func (plan movePlan) verifyContents(src, dst string) error {
	if err := plan.check(src, dst); err != nil {
		return err
	}
	a, b := make([]byte, 128<<10), make([]byte, 128<<10)
	for _, entry := range plan {
		if !entry.source.IsDir() {
			equal, err := compareFiles(filepath.Join(src, entry.rel), filepath.Join(dst, entry.rel), a, b)
			if err != nil || !equal {
				return errors.Join(errMoveChanged, err)
			}
		}
	}
	return plan.check(src, dst)
}

// Walk the source again to detect new names even on coarse timestamp filesystems.
func (plan movePlan) check(src, dst string) error {
	i := 0
	err := filepath.WalkDir(src, func(path string, _ os.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if i >= len(plan) || path != filepath.Join(src, plan[i].rel) ||
			!moveUnchanged(path, plan[i].source) || !moveUnchanged(filepath.Join(dst, plan[i].rel), plan[i].copy) {
			return errMoveChanged
		}
		i++
		return nil
	})
	if err != nil {
		return err
	}
	if i != len(plan) {
		return errMoveChanged
	}
	return nil
}

func (plan movePlan) removeCopied(src, dst string) error {
	if err := plan.check(src, dst); err != nil {
		return err
	}
	// Detach the checked source only after the destination is durable. A
	// concurrent replacement at the old name is outside this private tree.
	parent := filepath.Dir(src)
	holding, err := os.MkdirTemp(parent, ".filehub-move-*")
	if err != nil {
		return err
	}
	defer os.Remove(holding) // Only an empty directory may be removed.
	old := filepath.Join(holding, "original")
	if err := renameNoReplace(src, old); err != nil {
		return err
	}
	restore := func(cause error) error { return restoreMoveSource(old, src, cause) }
	if err := plan.verifyContents(old, dst); err != nil {
		return restore(err)
	}
	for i := len(plan) - 1; i >= 0; i-- {
		entry := plan[i]
		path := filepath.Join(old, entry.rel)
		if entry.source.IsDir() {
			// Never recursively remove a source tree. Late files keep their
			// parent directory non-empty and force a conflict.
			if err := unix.Rmdir(path); err != nil {
				return restore(errors.Join(errMoveChanged, err))
			}
		} else {
			if !moveUnchanged(path, entry.source) || !moveUnchanged(filepath.Join(dst, entry.rel), entry.copy) {
				return restore(errMoveChanged)
			}
			if err := os.Remove(path); err != nil {
				return restore(err)
			}
		}
	}
	return syncFile(parent)
}

func restoreMoveSource(old, src string, cause error) error {
	if err := renameNoReplace(old, src); err == nil {
		return cause
	} else if !errors.Is(err, os.ErrExist) {
		return errors.Join(cause, err)
	}
	// The original name was reused during cleanup. Keep the uncommitted
	// source visible next to it without replacing either version.
	suffix := strings.TrimPrefix(filepath.Base(filepath.Dir(old)), ".filehub-move-")
	recovery := filepath.Join(filepath.Dir(src), "FileHub-recovery-"+suffix)
	return errors.Join(cause, renameNoReplace(old, recovery))
}

func moveFileNoReplace(src, dst string) error {
	if err := renameNoReplace(src, dst); err != unix.EXDEV {
		return err
	}
	plan, err := captureMove(src)
	if err != nil {
		return err
	}
	if err := copyPathBeforePublish(src, dst, func(staged string) error {
		return plan.verify(src, staged)
	}, false); err != nil {
		return err
	}
	return plan.removeCopied(src, dst)
}
