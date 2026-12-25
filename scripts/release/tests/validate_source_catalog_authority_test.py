#!/usr/bin/env python3
"""Unit tests for scripts/release/validate_source_catalog_authority.py."""

from __future__ import annotations

import hashlib
import json
from pathlib import Path
import sys
import unittest

RELEASE_DIR = Path(__file__).resolve().parents[1]
if str(RELEASE_DIR) not in sys.path:
    sys.path.insert(0, str(RELEASE_DIR))

import validate_source_catalog_authority as validator  # noqa: E402


def _make_response(
    payload: object,
    *,
    revision: int = 7,
    key_id: str = "prod-key-1",
    status: int = 200,
    content_type: str = "application/json; charset=UTF-8",
    override_headers: dict[str, str] | None = None,
    drop_headers: set[str] | None = None,
) -> validator.HttpResult:
    body = json.dumps(payload, separators=(",", ":")).encode("utf-8")
    checksum = hashlib.sha256(body).hexdigest()
    headers = {
        "content-type": content_type,
        "etag": f'"{checksum}"',
        "x-config-signature-format": "ed25519-v1",
        "x-config-signature-algorithm": "Ed25519",
        "x-config-signing-key-id": key_id,
        "x-config-signature": "c2lnbmF0dXJl",
        "x-config-revision": str(revision),
        "x-config-checksum": checksum,
        "x-config-created-at": "2026-12-24T00:00:00Z",
    }
    if override_headers:
        headers.update(override_headers)
    for key in drop_headers or set():
        headers.pop(key, None)
    return validator.HttpResult(status=status, headers=headers, body=body)


def _v1_doc(sources: list[dict], revision: int = 7) -> dict:
    return {"schemaVersion": 1, "revision": revision, "sources": sources}


def _v2_manifest(sources: list[dict], revision: int = 7) -> dict:
    return {"schemaVersion": 2, "sourceSchemaVersion": 1, "catalogRevision": revision, "sources": sources}


class ValidateSourceCatalogAuthorityTest(unittest.TestCase):
    BASE_URL = "https://catalog.kiramanga.me"
    PINNED = "prod-key-1=MCowBQYDK2VwAyEAexample1,prod-key-2=MCowBQYDK2VwAyEAexample2"

    def _fetcher(self, v1: validator.HttpResult, v2: validator.HttpResult):
        mapping = {
            f"{self.BASE_URL}{validator.V1_DOCUMENT_PATH}": v1,
            f"{self.BASE_URL}{validator.V2_MANIFEST_PATH}": v2,
        }

        def fetch(url: str) -> validator.HttpResult:
            self.assertIn(url, mapping)
            return mapping[url]

        return fetch

    def test_accepts_signed_matching_v1_and_v2_with_active_generic_sources(self):
        v1 = _make_response(
            _v1_doc(
                [
                    {"api": "Azora", "engine": "generic", "lifecycle": "active"},
                    {"api": "DisabledOne", "engine": "generic", "lifecycle": "disabled"},
                ]
            )
        )
        v2 = _make_response(
            _v2_manifest(
                [
                    {"api": "Azora", "engine": "generic", "lifecycle": "active"},
                    {"api": "DisabledOne", "engine": "generic", "lifecycle": "disabled"},
                ]
            )
        )
        summary = validator.validate_authority(self.BASE_URL, self.PINNED, fetcher=self._fetcher(v1, v2))
        self.assertEqual(summary.revision, 7)
        self.assertEqual(summary.key_id, "prod-key-1")
        self.assertEqual(summary.active_generic_count, 1)
        self.assertEqual(summary.v1_total_sources, 2)
        self.assertEqual(summary.v2_total_sources, 2)

    def test_accepts_v1_omitted_lifecycle_as_active_while_keeping_v2_strict(self):
        v1 = _make_response(
            _v1_doc(
                [
                    {"api": "Azora", "engine": "generic"},
                    {"api": "DisabledOne", "engine": "generic", "lifecycle": "disabled"},
                    {"api": "NullOne", "engine": "generic", "lifecycle": None},
                ]
            )
        )
        v2 = _make_response(
            _v2_manifest(
                [
                    {"api": "Azora", "engine": "generic", "lifecycle": "active"},
                    {"api": "DisabledOne", "engine": "generic", "lifecycle": "disabled"},
                ]
            )
        )
        summary = validator.validate_authority(self.BASE_URL, self.PINNED, fetcher=self._fetcher(v1, v2))
        self.assertEqual(summary.active_generic_count, 1)
        self.assertEqual(summary.v1_total_sources, 3)
        self.assertEqual(summary.v2_total_sources, 2)

        v2_missing_lifecycle = _make_response(_v2_manifest([{"api": "Azora", "engine": "generic"}]))
        with self.assertRaisesRegex(validator.CatalogAuthorityError, "zero active generic sources"):
            validator.validate_authority(
                self.BASE_URL,
                self.PINNED,
                fetcher=self._fetcher(v1, v2_missing_lifecycle),
            )

    def test_rejects_empty_or_zero_active_generic_sources(self):
        cases = [
            [],
            [{"api": "OnlyDisabled", "engine": "generic", "lifecycle": "disabled"}],
            [{"api": "OnlyRemoved", "engine": "generic", "lifecycle": "removed"}],
            [{"api": "OnlyLegacy", "engine": "legacy", "lifecycle": "active"}],
        ]
        for sources in cases:
            with self.subTest(sources=sources):
                v1 = _make_response(_v1_doc(sources))
                v2 = _make_response(_v2_manifest(sources))
                with self.assertRaisesRegex(validator.CatalogAuthorityError, "zero active generic sources"):
                    validator.validate_authority(self.BASE_URL, self.PINNED, fetcher=self._fetcher(v1, v2))

    def test_rejects_v1_v2_revision_or_active_source_mismatch(self):
        v1 = _make_response(_v1_doc([{"api": "Azora", "engine": "generic", "lifecycle": "active"}], revision=7), revision=7)
        v2 = _make_response(_v2_manifest([{"api": "Azora", "engine": "generic", "lifecycle": "active"}], revision=8), revision=8)
        with self.assertRaisesRegex(validator.CatalogAuthorityError, "does not match v2 manifest catalogRevision"):
            validator.validate_authority(self.BASE_URL, self.PINNED, fetcher=self._fetcher(v1, v2))

        v1_diff = _make_response(_v1_doc([{"api": "Azora", "engine": "generic", "lifecycle": "active"}]))
        v2_diff = _make_response(_v2_manifest([{"api": "OtherSource", "engine": "generic", "lifecycle": "active"}]))
        with self.assertRaisesRegex(validator.CatalogAuthorityError, "active generic sources disagree"):
            validator.validate_authority(self.BASE_URL, self.PINNED, fetcher=self._fetcher(v1_diff, v2_diff))

    def test_rejects_duplicate_source_apis(self):
        dup = [
            {"api": "Azora", "engine": "generic", "lifecycle": "active"},
            {"api": "Azora", "engine": "generic", "lifecycle": "active"},
        ]
        v1 = _make_response(_v1_doc(dup))
        v2 = _make_response(_v2_manifest([{"api": "Azora", "engine": "generic", "lifecycle": "active"}]))
        with self.assertRaisesRegex(validator.CatalogAuthorityError, "duplicate source api"):
            validator.validate_authority(self.BASE_URL, self.PINNED, fetcher=self._fetcher(v1, v2))

    def test_rejects_missing_signed_headers_and_unpinned_key_id(self):
        good_sources = [{"api": "Azora", "engine": "generic", "lifecycle": "active"}]
        for header in validator.REQUIRED_SIGNED_HEADERS:
            with self.subTest(missing_header=header):
                v1 = _make_response(_v1_doc(good_sources), drop_headers={header})
                v2 = _make_response(_v2_manifest(good_sources))
                with self.assertRaisesRegex(validator.CatalogAuthorityError, "missing signed header"):
                    validator.validate_authority(self.BASE_URL, self.PINNED, fetcher=self._fetcher(v1, v2))

        v1_unpinned = _make_response(_v1_doc(good_sources), key_id="unpinned-key")
        v2_ok = _make_response(_v2_manifest(good_sources))
        with self.assertRaisesRegex(validator.CatalogAuthorityError, "not present in KIRA_SOURCE_CONFIG_PINNED_KEYS"):
            validator.validate_authority(self.BASE_URL, self.PINNED, fetcher=self._fetcher(v1_unpinned, v2_ok))

    def test_rejects_checksum_etag_status_and_non_https_url(self):
        good_sources = [{"api": "Azora", "engine": "generic", "lifecycle": "active"}]
        v1_bad_checksum = _make_response(
            _v1_doc(good_sources),
            override_headers={"x-config-checksum": "0" * 64, "etag": f'"{"0" * 64}"'},
        )
        v2_ok = _make_response(_v2_manifest(good_sources))
        with self.assertRaisesRegex(validator.CatalogAuthorityError, "does not match x-config-checksum"):
            validator.validate_authority(self.BASE_URL, self.PINNED, fetcher=self._fetcher(v1_bad_checksum, v2_ok))

        v1_500 = _make_response(_v1_doc(good_sources), status=500)
        with self.assertRaisesRegex(validator.CatalogAuthorityError, "expected 200"):
            validator.validate_authority(self.BASE_URL, self.PINNED, fetcher=self._fetcher(v1_500, v2_ok))

        with self.assertRaisesRegex(validator.CatalogAuthorityError, "must use HTTPS"):
            validator.validate_authority("http://catalog.kiramanga.me", self.PINNED, fetcher=self._fetcher(v2_ok, v2_ok))


if __name__ == "__main__":
    unittest.main()
