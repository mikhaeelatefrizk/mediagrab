"""Compare a local folder of MediaGrab receipts with a flat folder of saved files."""

import argparse
from collections import defaultdict
from contextlib import contextmanager
from datetime import datetime
import hashlib
import json
import os
from pathlib import Path
import re
import stat

BLOCK = 1024 * 1024
MAX_RECEIPT = 4096
MAX_INVENTORY = 4096
INVENTORY_FORMAT = "mediagrab-collection-v1"
STAMP = re.compile(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.(?:[0-9]{3}){1,3})?Z")


def unique(items):
    result = dict(items)
    if len(result) != len(items):
        raise ValueError("Repeated JSON key")
    return result


def receipt_key(raw):
    """Validate the entire receipt, including the device timestamp, before using it."""
    if len(raw) > MAX_RECEIPT:
        raise ValueError("Receipt too large")
    item = json.loads(raw.decode("utf-8"), object_pairs_hook=unique)
    if not isinstance(item, dict) or set(item) != {"bytes", "sha256", "checkedAtUtc"}:
        raise ValueError("Wrong receipt fields")
    size, digest, stamp = item["bytes"], item["sha256"], item["checkedAtUtc"]
    if type(size) is not int or not 0 < size < 2**63:
        raise ValueError("Invalid byte count")
    if not isinstance(digest, str) or not re.fullmatch("[0-9a-f]{64}", digest):
        raise ValueError("Invalid SHA-256")
    if not isinstance(stamp, str) or not STAMP.fullmatch(stamp):
        raise ValueError("Invalid UTC timestamp")
    # Require a real device-clock reading, without normalizing 24:00 to tomorrow.
    datetime.strptime(stamp[:19], "%Y-%m-%dT%H:%M:%S")
    return digest, size


class Incomplete(Exception):
    def __init__(self, reason, side, name=None):
        super().__init__(reason)
        self.report = {"status": "INCOMPLETE", "reason": reason, "side": side}
        self.name = name


def linked(info):
    # Windows junctions and cloud placeholders can be reparse points too.
    return stat.S_ISLNK(info.st_mode) or (
        os.name == "nt" and info.st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT
    )


def signature(info):
    return info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns, info.st_ctime_ns


def check_ancestors(path, side):
    if os.name == "nt" and str(path).startswith("\\\\"):
        raise Incomplete("Use local folders", side)
    # Check the outer path first, before following a shortcut to another location.
    for parent in reversed(path.parents):
        if linked(parent.lstat()):
            raise Incomplete("Use a direct folder path without links", side)


def snapshot(folder, side):
    name = None
    try:
        check_ancestors(folder, side)
        root = folder.lstat()
        if linked(root) or not stat.S_ISDIR(root.st_mode):
            raise Incomplete("Expected a regular folder", side)
        files = {}
        for path in folder.iterdir():
            name = path.name
            info = path.lstat()
            if linked(info) or not stat.S_ISREG(info.st_mode):
                raise Incomplete("Expected a regular file, not a link or subfolder", side, name)
            if not info.st_ino:
                raise Incomplete("Cannot distinguish file identities", side, name)
            files[name] = signature(info)
        return signature(root), files
    except OSError:
        raise Incomplete("Cannot inspect folder or entry", side, name) from None


@contextmanager
def checked_open(path, expected, side):
    flags = os.O_RDONLY | getattr(os, "O_BINARY", 0) | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0)
    try:
        with os.fdopen(os.open(path, flags), "rb") as source:
            info = os.fstat(source.fileno())
            # Windows can report creation time via lstat and change time via fstat.
            # Compare ctime only between two calls of the same kind.
            opened = signature(info)
            if (not stat.S_ISREG(info.st_mode) or opened[:4] != expected[:4]
                    or signature(path.lstat()) != expected):
                raise Incomplete("File changed before reading", side, path.name)
            yield source, opened
            if signature(os.fstat(source.fileno())) != opened:
                raise Incomplete("File changed during reading", side, path.name)
    except OSError:
        raise Incomplete("Cannot read file", side, path.name) from None


def file_key(source, size):
    digest = hashlib.sha256()
    count = 0
    while count < size:
        block = source.read(min(BLOCK, size - count))
        if not block:
            raise OSError("Short read")
        digest.update(block)
        count += len(block)
    if source.read(1):
        raise OSError("Unexpected bytes")
    return digest.hexdigest(), count


def inventory_hash(entries):
    """Fixed-width records, sorted without removing repeated copies."""
    entries.sort()
    digest = hashlib.sha256()
    for entry in entries:
        digest.update(entry)
    return digest.hexdigest()


def encode_inventory(pairs, receipts, files):
    body = dict(format=INVENTORY_FORMAT, pairs=pairs, receipts=receipts, files=files)
    payload = json.dumps(body, separators=(",", ":")).encode("ascii")
    body["checksum"] = hashlib.sha256(payload).hexdigest()
    return json.dumps(body, separators=(",", ":")).encode("ascii") + b"\n"


def check_inventory_location(path, initial):
    try:
        if os.name == "nt":
            reserved = os.path.isreserved(path) if hasattr(os.path, "isreserved") else path.is_reserved()
            if reserved or any(":" in part for part in path.parts if part != path.anchor):
                raise Incomplete("Use a regular inventory filename", "inventory")
        check_ancestors(path, "inventory")
        parent = signature(path.parent.lstat())[:2]
        if any(parent == root[:2] for root, _ in initial.values()):
            raise Incomplete("Keep the inventory outside both folders", "inventory")
    except OSError:
        raise Incomplete("Cannot inspect inventory location", "inventory") from None


def read_inventory(path, initial):
    check_inventory_location(path, initial)
    try:
        info = path.lstat()
        if linked(info) or not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_size > MAX_INVENTORY:
            raise ValueError
        with checked_open(path, signature(info), "inventory") as (source, opened):
            raw = source.read(MAX_INVENTORY + 1)
        item = json.loads(raw.decode("ascii"), object_pairs_hook=unique)
        if (len(raw) != info.st_size or not isinstance(item, dict)
                or type(item.get("pairs")) is not int or not 0 < item["pairs"] < 2**63
                or not all(isinstance(item.get(k), str) and re.fullmatch("[0-9a-f]{64}", item[k])
                           for k in ("receipts", "files"))
                or raw != encode_inventory(item["pairs"], item["receipts"], item["files"])):
            raise ValueError
        return item, opened
    except (OSError, ValueError, RecursionError):
        raise Incomplete("Cannot read a valid MediaGrab inventory", "inventory") from None


def save_new_inventory(path, initial, pairs, receipts, files):
    check_inventory_location(path, initial)
    raw = encode_inventory(pairs, receipts, files)
    try:
        # Exclusive creation protects existing files, including the original baseline.
        with path.open("xb") as stream:
            if stream.write(raw) != len(raw):
                raise OSError
            stream.flush()
            os.fsync(stream.fileno())
    except OSError:
        raise Incomplete("Cannot save inventory. Choose a new local filename", "inventory") from None
    item, _ = read_inventory(path, initial)
    if item != json.loads(raw):
        raise Incomplete("Saved inventory did not verify", "inventory")


def verify(receipts, files, details=False, *, save_inventory=None, against=None):
    roots = {"receipts": receipts, "files": files}
    initial = {side: snapshot(folder, side) for side, folder in roots.items()}
    if initial["receipts"][0][:2] == initial["files"][0][:2]:
        raise Incomplete("Choose two different folders", "collection")
    if not initial["receipts"][1]:
        raise Incomplete("No receipts found", "receipts")

    reference = read_inventory(against, initial) if against is not None else None
    inventory = save_inventory is not None or reference is not None
    receipt_keys, file_keys = [], []
    opened_by_id = {}
    groups = defaultdict(lambda: {"receipts": [], "files": []})
    for side, folder in roots.items():
        for name, info in sorted(initial[side][1].items()):
            identity = info[:2]
            if identity in opened_by_id:
                raise Incomplete("One file appears more than once through aliases", side, name)
            with checked_open(folder / name, info, side) as (source, opened):
                opened_by_id[identity] = opened
                if side == "receipts":
                    try:
                        raw = source.read(MAX_RECEIPT + 1)
                        # A short read could end exactly at an otherwise valid JSON object.
                        if len(raw) != info[2]:
                            raise ValueError("Incomplete receipt")
                        key = receipt_key(raw)
                    except (ValueError, RecursionError):
                        raise Incomplete("Invalid MediaGrab receipt", side, name) from None
                else:
                    key = file_key(source, info[2])
            if inventory:
                if side == "receipts":
                    receipt_keys.append(hashlib.sha256(raw).digest())
                else:
                    file_keys.append(bytes.fromhex(key[0]) + key[1].to_bytes(8, "big"))
            groups[key][side].append(name)

    # Finish sorting large inventories before the final checks for changes.
    if inventory:
        receipt_hash = inventory_hash(receipt_keys)
        file_hash = inventory_hash(file_keys)

    # A timestamp-preserving write to an earlier file may change only the
    # handle's change time on Windows. Reopen one at a time, without rehashing.
    for side, folder in roots.items():
        for name, info in initial[side][1].items():
            with checked_open(folder / name, info, side) as (_, current):
                if current != opened_by_id[info[:2]]:
                    raise Incomplete("File changed after reading", side, name)

    # Also catch added or removed entries during either pass.
    for side, folder in roots.items():
        if initial[side] != snapshot(folder, side):
            raise Incomplete("Folder contents changed during verification", side)

    matched = sum(min(len(g["receipts"]), len(g["files"])) for g in groups.values())
    required, supplied = (len(initial[side][1]) for side in ("receipts", "files"))
    report = {
        "status": "MATCH" if required == matched == supplied else "DIFFERENT",
        "receipts": required, "files": supplied, "matched": matched,
        "missing_copies": required - matched, "unexpected_files": supplied - matched,
    }
    if reference is not None:
        if read_inventory(against, initial) != reference:
            raise Incomplete("Inventory changed during verification", "inventory")
        expected, _ = reference
        receipts_ok = required == expected["pairs"] and receipt_hash == expected["receipts"]
        files_ok = supplied == expected["pairs"] and file_hash == expected["files"]
        report["inventory"] = dict(pairs=expected["pairs"], receipts_match=receipts_ok, files_match=files_ok)
        if not (receipts_ok and files_ok):
            report["status"] = "DIFFERENT"
    elif save_inventory is not None:
        if report["status"] == "MATCH":
            save_new_inventory(save_inventory, initial, matched, receipt_hash, file_hash)
        report["inventory_saved"] = report["status"] == "MATCH"
    if details:
        # Separate lists: a nameless receipt cannot identify which identical copy it described.
        report["groups"] = [dict(sha256=digest, bytes=size, **group)
                            for (digest, size), group in sorted(groups.items())]
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("receipts", type=Path, help="Only MediaGrab check receipts")
    parser.add_argument("files", type=Path, help="Only the saved copies to check")
    parser.add_argument("--details", action="store_true", help="Include potentially private basenames and checksums")
    inventory = parser.add_mutually_exclusive_group()
    inventory.add_argument("--save-inventory", type=Path, help="After a match, save a new inventory outside both folders")
    inventory.add_argument("--against", type=Path, help="Also require a match to an earlier trusted inventory")
    args = parser.parse_args(argv)
    try:
        report = verify(args.receipts, args.files, args.details, save_inventory=args.save_inventory, against=args.against)
    except Incomplete as exc:
        report = exc.report
        if args.details and exc.name is not None:
            report["entry"] = exc.name
    print(json.dumps(report, indent=2, ensure_ascii=True))
    return {"MATCH": 0, "DIFFERENT": 1, "INCOMPLETE": 2}[report["status"]]


if __name__ == "__main__":
    raise SystemExit(main())
