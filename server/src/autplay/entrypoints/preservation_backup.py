"""Check a backup by restoring it in a new, isolated Vault."""

import argparse
from pathlib import Path

from autplay.application.preservation_backup import restore_backup, verify_backup


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", required=True, type=Path)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--destination", type=Path, help="Keep the Vault in this new directory")
    args = parser.parse_args()
    if args.destination is None:
        verified = verify_backup(args.root, args.sha256)
    else:
        verified = restore_backup(args.root, args.sha256, args.destination)
    if not verified:
        parser.exit(1, "backup_restore_failed\n")
    print("backup_verified")


if __name__ == "__main__":
    main()
