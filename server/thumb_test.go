package main

import (
	"bytes"
	"context"
	"errors"
	"image/jpeg"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
)

func TestThumbnailStopsWaitingWhenRequestIsCanceled(t *testing.T) {
	directory := t.TempDir()
	previous := thumbDir
	thumbDir = directory
	t.Cleanup(func() { thumbDir = previous })
	original := filepath.Join(directory, "photo.jpg")
	if err := os.WriteFile(original, nil, 0600); err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(original)
	if err != nil {
		t.Fatal(err)
	}
	imageThumbWorker <- struct{}{}
	defer func() { <-imageThumbWorker }()
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := genThumb(ctx, original, info, gridThumbW); !errors.Is(err, context.Canceled) {
		t.Fatalf("expected canceled thumbnail request, got %v", err)
	}
}

func TestLargeCameraJPEGThumbnails(t *testing.T) {
	vips, err := exec.LookPath("vips")
	if err != nil || vipsPath == "" || vipsHeaderPath == "" || prlimitPath == "" {
		t.Skip("requires libvips and prlimit")
	}
	directory := t.TempDir()
	previous := thumbDir
	thumbDir = filepath.Join(directory, "thumbs")
	t.Cleanup(func() { thumbDir = previous })
	for _, sample := range []struct {
		name   string
		height string
	}{
		{"wide.jpg", "7532"},
		{"full.jpg", "12240"},
	} {
		t.Run(sample.name, func(t *testing.T) {
			original := filepath.Join(directory, sample.name)
			if output, err := limitedVips(context.Background(), vips, "black", original, "16320", sample.height).CombinedOutput(); err != nil {
				t.Fatalf("generate synthetic camera JPEG: %v: %s", err, output)
			}
			info, err := os.Stat(original)
			if err != nil {
				t.Fatal(err)
			}
			for _, size := range []int{gridThumbW, 2048} {
				thumb, err := genThumb(context.Background(), original, info, size)
				if err != nil {
					t.Fatalf("%dpx thumbnail: %v", size, err)
				}
				config, err := jpeg.DecodeConfig(bytes.NewReader(thumb))
				if err != nil || config.Width != size || config.Height <= 0 || config.Height >= size {
					t.Fatalf("invalid %dpx JPEG thumbnail: %+v, %v", size, config, err)
				}
			}
		})
	}
}
