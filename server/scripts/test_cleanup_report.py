import hashlib
from importlib import import_module
from pathlib import Path
import tempfile
import unittest

report = import_module("cleanup-report")


class CleanupReport(unittest.TestCase):
    def test_inventory_reads_only_real_files_and_exposes_no_names(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            (root / "nested").mkdir()
            (root / "nested/media.jpg").write_bytes(b"sample")
            (root / "alias").symlink_to(root / "nested")
            (root / "empty").touch()
            (root / ".filehub-trash").mkdir()
            (root / ".filehub-trash/file").write_bytes(b"private")
            (root / "link").symlink_to(root / ".filehub-trash/file")
            device, hashes = report.inventory(root)
            self.assertEqual(root.stat().st_dev, device)
            self.assertEqual({hashlib.sha256(b"sample").hexdigest(): 6}, hashes)
