"""Publish a digest-only inventory of a private, retained original-backup.py mirror."""
import argparse
import fcntl
import grp
import hashlib
import json
import os
from pathlib import Path
import stat
import tempfile
import time


def inventory(root):
    device = root.lstat().st_dev
    result = {}
    if not stat.S_ISDIR(root.lstat().st_mode):
        raise ValueError("Invalid mirror")
    for _, dirs, names, directory in os.fwalk(root, follow_symlinks=False):
        if os.fstat(directory).st_dev != device:
            raise ValueError("Unexpected nested mount")
        dirs[:] = [name for name in dirs if not name.startswith('.filehub-')]
        for name in names:
            if name.startswith('.filehub-'):
                continue
            info = os.stat(name, dir_fd=directory, follow_symlinks=False)
            if not stat.S_ISREG(info.st_mode) or info.st_size <= 0:
                continue
            fd = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory)
            with os.fdopen(fd, 'rb') as src:
                before = os.fstat(fd)
                if not stat.S_ISREG(before.st_mode) or before.st_dev != device or not os.path.samestat(info, before):
                    raise ValueError("Unexpected mirror file")
                digest = hashlib.file_digest(src, 'sha256').hexdigest()
                after = os.fstat(fd)
                if before.st_ctime_ns != after.st_ctime_ns or before.st_size != after.st_size:
                    raise ValueError("Mirror changed during inventory")
                result[digest] = after.st_size
    return device, result


def publish(base, output, group):
    if os.geteuid() != 0:
        raise PermissionError("Requires the administrator of the private mirror")
    for root in (base, output.parent):
        info = root.lstat()
        if (root.resolve(strict=True) != root or info.st_uid != 0 or info.st_mode & 0o022
                or not stat.S_ISDIR(info.st_mode)):
            raise PermissionError("Expected a root-controlled directory")
    if base.stat().st_mode & 0o077:
        raise PermissionError("The mirror must be private")
    with (base / 'lock').open('rb') as lock:
        fcntl.flock(lock, fcntl.LOCK_SH | fcntl.LOCK_NB)
        status = json.loads((base / 'status.json').read_text())
        completed = status['completed']
        if (status['state'] != 'ok' or status['checksumVerified'] is not True
                or not 0 <= time.time() - completed < 36 * 3600):
            raise ValueError("No current verified backup")
        device, hashes = inventory(base / 'Photos')
        if not hashes or device != base.stat().st_dev or device != base.parent.stat().st_dev:
            raise ValueError("No eligible independent mirror")
        fd, tmp = tempfile.mkstemp(dir=output.parent)
        try:
            with os.fdopen(fd, 'w') as stream:
                json.dump(dict(device=device, volume=str(base.parent), completed=completed, hashes=hashes), stream)
                stream.flush()
                os.fchown(fd, 0, grp.getgrnam(group).gr_gid)
                os.fchmod(fd, 0o640)
                os.fsync(fd)
            os.replace(tmp, output)
        finally:
            Path(tmp).unlink(missing_ok=True)
        print("Verified unique contents", len(hashes))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mirror', type=Path)
    parser.add_argument('output', type=Path)
    parser.add_argument('--group', default='filehub')
    args = parser.parse_args()
    publish(args.mirror, args.output, args.group)
