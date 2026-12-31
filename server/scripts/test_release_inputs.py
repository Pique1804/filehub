"""Release checks use a temporary Git repository and disposable files only."""
from importlib import import_module
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

packager = import_module("package-ready")
installer = import_module("upgrade-installed")


class ReleaseInputs(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

    def test_require_matched_upgrade_pair(self):
        binary = self.root / "filehub"
        binary.write_bytes(b"fixture")
        app = {"versionName": "1.40.32", "versionCode": 81}
        with patch.dict(installer.SUPPORTED_INSTALLATIONS,
                        {("1.40.32", 81): installer.upgrade.sha(binary)}, clear=True):
            installer.check_installed_pair(app, binary)
            for change in ({"versionCode": 82}, {"versionName": "1.40.31"}):
                with self.assertRaises(installer.upgrade.Refuse):
                    installer.check_installed_pair({**app, **change}, binary)
            binary.write_bytes(b"other")
            with self.assertRaises(installer.upgrade.Refuse):
                installer.check_installed_pair(app, binary)

    def test_android_tree_and_ancestry(self):
        def git(*args):
            return subprocess.check_output(["git", "-c", "user.name=Fixture",
                "-c", "user.email=fixture@example.invalid", *args], cwd=self.root, text=True).strip()

        def save(path, data):
            (self.root / path).write_text(data)
            git("add", path)
            git("commit", "-qm", "Fixture")
            return git("rev-parse", "HEAD")

        git("init", "-q")
        (self.root / "android").mkdir()
        first = save("android/app.kt", "one")
        second = save("README.md", "notes")
        self.assertTrue(packager.same_android_sources(self.root, first, second))
        self.assertFalse(packager.same_android_sources(self.root, second, first))
        third = save("android/app.kt", "two")
        self.assertFalse(packager.same_android_sources(self.root, first, third))
