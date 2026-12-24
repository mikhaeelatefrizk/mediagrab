"""Offline regression checks. All inputs are disposable synthetic bytes."""

import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import stat
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import verify_receipts as checker


ABC = {
    "bytes": 3,
    "sha256": "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
    "checkedAtUtc": "2024-02-29T01:02:03.123456789Z",
}


class CollectionTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name).resolve()
        self.receipts = root / "private-receipts"
        self.files = root / "private-files"
        self.receipts.mkdir()
        self.files.mkdir()
        self.receipt = self.receipts / "private-name.json"
        self.receipt.write_bytes(json.dumps(ABC).encode())
        self.copy = self.files / "renamed.data"
        self.copy.write_bytes(b"abc")
        self.inventory = root / "private-inventory.json"

    def run_check(self, status, *options, details=False):
        args = [str(self.receipts), str(self.files), *map(str, options)]
        if details:
            args.append("--details")
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            code = checker.main(args)
        text = output.getvalue()
        self.assertNotIn("private-receipts", text)
        self.assertNotIn("private-files", text)
        self.assertNotIn("private-inventory", text)
        if not details:
            for sensitive in ("private-name", "renamed", "sha256", ABC["sha256"], "checkedAtUtc"):
                self.assertNotIn(sensitive, text)
        result = json.loads(text)
        self.assertEqual(result["status"], status, result)
        self.assertEqual(code, {"MATCH": 0, "DIFFERENT": 1, "INCOMPLETE": 2}[status])
        return result

    def test_desktop_command_works_from_another_folder_without_packages(self):
        command = [sys.executable, "-I", "-S", "-B", checker.__file__, self.receipts, self.files]
        for data, status, expected in ((b"abc", "MATCH", 0), (b"abd", "DIFFERENT", 1),
                                       (None, "INCOMPLETE", 2)):
            if data is None:
                self.receipt.write_bytes(b"{")
            else:
                self.copy.write_bytes(data)
            run = subprocess.run(command, cwd=self.files, capture_output=True, timeout=10)
            self.assertEqual(run.returncode, expected)
            self.assertEqual(run.stderr, b"")
            self.assertEqual(json.loads(run.stdout)["status"], status)

    def test_renamed_reordered_multiblock_files(self):
        raw = bytes(range(256)) * 8192 + b"end"
        row = dict(ABC, bytes=len(raw), sha256=hashlib.sha256(raw).hexdigest())
        (self.receipts / "z").write_bytes(json.dumps(row).encode())
        (self.files / "001").write_bytes(raw)
        self.assertEqual(self.run_check("MATCH")["matched"], 2)
        self.assertEqual(self.run_check("MATCH", details=True)["groups"], [
            dict(sha256=item["sha256"], bytes=item["bytes"], receipts=[a], files=[b])
            for item, a, b in sorted([(row, "z", "001"), (ABC, self.receipt.name, self.copy.name)],
                                     key=lambda v: v[0]["sha256"])
        ])

    def test_missing_duplicate_is_not_masked_by_unrelated_extra(self):
        (self.receipts / "second.json").write_bytes(self.receipt.read_bytes())
        self.assertEqual(self.run_check("DIFFERENT")["missing_copies"], 1)
        extra = self.files / "extra"
        extra.write_bytes(b"bad")
        self.assertEqual(self.run_check("DIFFERENT"), {
            "status": "DIFFERENT", "receipts": 2, "files": 2,
            "matched": 1, "missing_copies": 1, "unexpected_files": 1,
        })
        extra.write_bytes(b"abc")
        self.assertEqual(self.run_check("MATCH")["matched"], 2)
        self.assertEqual(len(self.run_check("MATCH", details=True)["groups"]), 1)

    def test_inventory_preserves_multiplicity_without_disclosing_names_or_individual_digests(self):
        raw = self.receipt.read_bytes()
        (self.receipts / "another").write_bytes(raw)
        (self.files / "another").write_bytes(b"abc")
        result = self.run_check("MATCH", "--save-inventory", self.inventory)
        self.assertTrue(result["inventory_saved"])
        # Independent v1 encoding, including both occurrences of each record.
        body = dict(format="mediagrab-collection-v1", pairs=2,
                    receipts=hashlib.sha256(hashlib.sha256(raw).digest() * 2).hexdigest(),
                    files=hashlib.sha256((bytes.fromhex(ABC["sha256"]) + (3).to_bytes(8, "big")) * 2).hexdigest())
        body["checksum"] = hashlib.sha256(json.dumps(body, separators=(",", ":")).encode()).hexdigest()
        self.assertEqual(self.inventory.read_bytes(), json.dumps(body, separators=(",", ":")).encode() + b"\n")
        self.receipt.rename(self.receipts / "new-name")
        self.copy.rename(self.files / "new-name")
        saved = self.run_check("MATCH", "--against", self.inventory, details=True)
        self.assertEqual(saved["inventory"], dict(pairs=2, receipts_match=True, files_match=True))
        (self.receipts / "another").unlink()
        (self.files / "another").unlink()
        self.assertNotIn("inventory", self.run_check("MATCH"))
        result = self.run_check("DIFFERENT", "--against", self.inventory)
        self.assertEqual(result["matched"], 1)
        self.assertEqual(result["inventory"], dict(pairs=2, receipts_match=False, files_match=False))

    def test_same_count_replacement_receipt_edits_and_file_changes_are_distinct(self):
        self.run_check("MATCH", "--save-inventory", self.inventory)
        original = self.receipt.read_bytes()
        self.receipt.write_bytes(json.dumps(dict(ABC, checkedAtUtc="2025-01-05T00:00:00Z")).encode())
        self.run_check("MATCH")
        result = self.run_check("DIFFERENT", "--against", self.inventory)
        self.assertEqual(result["inventory"], dict(pairs=1, receipts_match=False, files_match=True))
        self.receipt.write_bytes(original)
        self.copy.write_bytes(b"xyz")
        result = self.run_check("DIFFERENT", "--against", self.inventory)
        self.assertEqual(result["inventory"], dict(pairs=1, receipts_match=True, files_match=False))
        self.receipt.write_bytes(json.dumps(dict(ABC, sha256=hashlib.sha256(b"xyz").hexdigest())).encode())
        self.run_check("MATCH")
        result = self.run_check("DIFFERENT", "--against", self.inventory)
        self.assertEqual(result["inventory"], dict(pairs=1, receipts_match=False, files_match=False))

    def test_inventory_requires_a_complete_match_and_a_new_separate_file(self):
        self.copy.write_bytes(b"xyz")
        self.assertFalse(self.run_check("DIFFERENT", "--save-inventory", self.inventory)["inventory_saved"])
        self.assertFalse(self.inventory.exists())
        self.copy.write_bytes(b"abc")
        with patch.object(checker, "file_key", side_effect=PermissionError("private-name")):
            self.run_check("INCOMPLETE", "--save-inventory", self.inventory)
        self.assertFalse(self.inventory.exists())
        for target in (self.files / "new", self.receipts / "new"):
            self.assertEqual(self.run_check("INCOMPLETE", "--save-inventory", target)["side"], "inventory")
            self.assertFalse(target.exists())
        self.run_check("INCOMPLETE", "--against", self.inventory)
        self.inventory.write_bytes(b"existing data")
        self.run_check("INCOMPLETE", "--save-inventory", self.inventory)
        self.assertEqual(self.inventory.read_bytes(), b"existing data")
        self.receipt.write_bytes(b"bad")
        other = self.inventory.with_suffix(".new")
        self.run_check("INCOMPLETE", "--save-inventory", other)
        self.assertFalse(other.exists())

    def test_inventory_reader_rejects_malformed_changed_and_linked_copies(self):
        self.run_check("MATCH", "--save-inventory", self.inventory)
        raw = self.inventory.read_bytes()
        for broken in (raw + b" ", raw[:-1], raw + raw, b'{"pairs":1,' + raw[1:],
                       raw.replace(b"v1", b"v2"), raw.replace(b'"pairs":1', b'"pairs":true'),
                       raw.replace(b'"pairs":1', b'"pairs":2'), b"x" * 4097, b"\xff", b"[]"):
            self.inventory.write_bytes(broken)
            self.assertEqual(self.run_check("INCOMPLETE", "--against", self.inventory)["side"], "inventory")
        self.inventory.write_bytes(raw)
        alias = self.inventory.with_suffix(".alias")
        os.link(self.inventory, alias)
        self.run_check("INCOMPLETE", "--against", self.inventory)
        alias.unlink()
        original = checker.file_key

        def change_while_reading(stream, length):
            self.inventory.write_bytes(b"changed")
            return original(stream, length)

        with patch.object(checker, "file_key", side_effect=change_while_reading):
            self.assertEqual(self.run_check("INCOMPLETE", "--against", self.inventory)["side"], "inventory")

    def test_inventory_refuses_linked_parent_and_unverified_write(self):
        folder = self.inventory.parent / "separate"
        folder.mkdir()
        target = folder / self.inventory.name
        lstat = Path.lstat

        def metadata(path):
            return SimpleNamespace(st_mode=stat.S_IFLNK) if path == folder else lstat(path)

        with patch.object(Path, "lstat", metadata):
            self.assertEqual(self.run_check("INCOMPLETE", "--save-inventory", target)["side"], "inventory")
            self.assertFalse(target.exists())
        with patch.object(checker, "read_inventory", return_value=({}, None)):
            result = self.run_check("INCOMPLETE", "--save-inventory", target)
            self.assertEqual(result["side"], "inventory")
            self.assertNotIn("inventory_saved", result)

    def test_inventory_reorders_large_files_and_repeated_receipts_without_rehashing_files(self):
        payload = b"x" * (checker.BLOCK * 2 + 17)
        second = dict(ABC, bytes=len(payload), sha256=hashlib.sha256(payload).hexdigest())
        (self.receipts / "z").write_bytes(json.dumps(second).encode())
        (self.files / "a").write_bytes(payload)
        with patch.object(checker, "file_key", wraps=checker.file_key) as reads:
            self.run_check("MATCH", "--save-inventory", self.inventory)
            self.assertEqual(reads.call_count, 2)
        self.receipt.rename(self.receipts / "zz")
        self.copy.rename(self.files / "0")
        self.run_check("MATCH", "--against", self.inventory)
        entries = [hashlib.sha256(bytes([n % 256])).digest() for n in range(10000)]
        self.assertEqual(checker.inventory_hash(entries[::-1]), hashlib.sha256(b"".join(sorted(entries))).hexdigest())

    def test_unlisted_hidden_file_is_counted(self):
        (self.files / ".extra").write_bytes(b"abc")
        self.assertEqual(self.run_check("DIFFERENT")["unexpected_files"], 1)

    def test_wrong_size_wrong_bytes_and_missing_file(self):
        for raw in (b"", b"ab", b"abcd", b"abd"):
            with self.subTest(size=len(raw)):
                self.copy.write_bytes(raw)
                self.assertEqual(self.run_check("DIFFERENT")["matched"], 0)
        self.copy.write_bytes(b"abc")
        self.receipt.write_bytes(json.dumps(dict(ABC, bytes=4)).encode())
        self.run_check("DIFFERENT")
        self.copy.unlink()
        self.assertEqual(self.run_check("DIFFERENT")["missing_copies"], 1)

    def test_invalid_receipts_do_not_count_as_a_mismatch_or_a_match(self):
        for key, values in {
            "sha256": [ABC["sha256"].upper(), "g" * 64, None],
            "bytes": [0, -1, 2**63, "3", 3.0, True],
            "checkedAtUtc": ["2023-02-29T00:00:00Z", "2024-01-01T24:00:00Z", "2024-01-01",
                             "2024-01-01T00:00:00.1Z", "2024-01-01T00:00:00+00:00", None],
            "filename": ["private-name"],
        }.items():
            for value in values:
                with self.subTest(field=key, value=value):
                    self.receipt.write_bytes(json.dumps(dict(ABC, **{key: value})).encode())
                    self.run_check("INCOMPLETE")
        valid = json.dumps(ABC).encode()
        repeated = b'{"by\\u0074es":4,' + valid[1:]
        self.assertEqual(json.loads(repeated), ABC)
        for raw in (b"", b"{", b"[]", b"{}", b"\xff", repeated, valid * 2, valid + b" " * 4096):
            self.receipt.write_bytes(raw)
            self.run_check("INCOMPLETE")

    def test_valid_android_timestamp_precisions(self):
        for fraction in ("", ".003", ".123456", ".012345678"):
            stamp = "2024-02-29T12:34:56" + fraction + "Z"
            self.receipt.write_bytes(json.dumps(dict(ABC, checkedAtUtc=stamp)).encode())
            self.run_check("MATCH")

    def test_cannot_verify_empty_or_overlapping_folders(self):
        with self.assertRaises(checker.Incomplete):
            checker.verify(self.files, self.files)
        self.receipt.unlink()
        self.copy.unlink()
        self.run_check("INCOMPLETE")
        self.files.rmdir()
        self.run_check("INCOMPLETE")

    def test_non_files_and_hard_links_do_not_count_as_distinct_copies(self):
        (self.files / "nested").mkdir()
        self.run_check("INCOMPLETE")
        (self.files / "nested").rmdir()
        (self.receipts / "another").write_bytes(self.receipt.read_bytes())
        os.link(self.copy, self.files / "alias")
        self.run_check("INCOMPLETE")

    def test_read_error_omits_exception_details(self):
        with patch.object(checker, "file_key", side_effect=PermissionError("private-name")):
            self.assertEqual(self.run_check("INCOMPLETE")["side"], "files")

    def test_unsafe_entry_is_named_only_on_request(self):
        self.receipt.write_bytes(b"bad receipt")
        self.assertNotIn("entry", self.run_check("INCOMPLETE"))
        self.assertEqual(self.run_check("INCOMPLETE", details=True)["entry"], self.receipt.name)

    def test_short_receipt_read_cannot_hide_invalid_trailing_data(self):
        prefix = self.receipt.read_bytes()
        self.receipt.write_bytes(prefix + b"{}")
        fdopen = os.fdopen

        def truncated(fd, mode):
            stream = fdopen(fd, mode)
            if os.fstat(fd).st_size == len(prefix) + 2:
                read = stream.read
                stream.read = lambda size: read(min(size, len(prefix)))
            return stream

        with patch.object(os, "fdopen", truncated):
            self.assertEqual(self.run_check("INCOMPLETE")["side"], "receipts")

    def test_symlink_or_linked_ancestor_is_refused_before_reading(self):
        # Windows can restrict creation of real symlinks. Simulate only the metadata.
        lstat = Path.lstat
        for target in (self.copy, self.files, self.files.parent):
            def metadata(path):
                if path == target:
                    return SimpleNamespace(st_mode=stat.S_IFLNK)
                return lstat(path)
            with patch.object(Path, "lstat", metadata), patch.object(checker, "file_key") as read:
                self.run_check("INCOMPLETE")
                read.assert_not_called()

    def test_ctime_is_checked_within_one_metadata_source(self):
        # Windows lstat and fstat can expose different stable ctime fields.
        fstat = os.fstat

        def offset_ctime(fd):
            info = fstat(fd)
            return SimpleNamespace(st_mode=info.st_mode, st_dev=info.st_dev, st_ino=info.st_ino,
                                   st_size=info.st_size, st_mtime_ns=info.st_mtime_ns,
                                   st_ctime_ns=info.st_ctime_ns + 1_000_000)

        with patch.object(os, "fstat", offset_ctime):
            self.run_check("MATCH")
        with self.receipt.open("rb") as handle:
            changed = [fstat(handle.fileno()), offset_ctime(handle.fileno())]
        with patch.object(os, "fstat", side_effect=changed):
            self.run_check("INCOMPLETE")

    def test_detect_mutation_of_previously_read_receipt(self):
        original = checker.file_key

        def replace_receipt(stream, size):
            self.receipt.write_bytes(b"changed")
            return original(stream, size)

        with patch.object(checker, "file_key", side_effect=replace_receipt):
            self.assertEqual(self.run_check("INCOMPLETE")["side"], "receipts")

    def test_handle_change_after_read_with_unchanged_path_metadata(self):
        # A timestamp-preserving copy can leave the same file ID, size and mtime.
        # On Windows the path may still expose creation time while the open handle
        # is the only source that reports the change. Exercise both sides of the join.
        (self.receipts / "z.json").write_bytes(self.receipt.read_bytes())
        (self.files / "z").write_bytes(b"abc")
        fstat = os.fstat
        for side, target in (("receipts", self.receipt), ("files", self.copy)):
            with self.subTest(side=side):
                identity = checker.signature(target.stat())[:2]

                def metadata(fd):
                    info = fstat(fd)
                    if reads.call_count >= 2 and checker.signature(info)[:2] == identity:
                        return SimpleNamespace(st_mode=info.st_mode, st_dev=info.st_dev, st_ino=info.st_ino,
                                               st_size=info.st_size, st_mtime_ns=info.st_mtime_ns,
                                               st_ctime_ns=info.st_ctime_ns + 1_000_000)
                    return info

                with (patch.object(checker, "file_key", wraps=checker.file_key) as reads,
                      patch.object(os, "fstat", metadata)):
                    result = self.run_check("INCOMPLETE")
                self.assertEqual(result["side"], side)
                self.assertEqual(reads.call_count, 2)

    def test_final_read_permission_loss_does_not_report_match(self):
        opener = os.open
        seen = []

        def unavailable(path, flags):
            if path == self.copy:
                seen.append(path)
                if len(seen) == 2:
                    raise PermissionError("private-name")
            return opener(path, flags)

        with patch.object(os, "open", unavailable):
            self.assertEqual(self.run_check("INCOMPLETE")["side"], "files")

    def test_detect_growth_during_read_or_a_short_read(self):
        for size in (2, 4):
            with self.assertRaises(OSError):
                checker.file_key(io.BytesIO(b"abc"), size)


if __name__ == "__main__":
    unittest.main()
