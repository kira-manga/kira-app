#!/usr/bin/env python3
"""Validate that the live HTTPS source-config authority is signed and serves active generic sources.

Fetches both `/api/v1/source-config/document` and `/api/v2/source-config/manifest` over TLS 1.2+,
verifies signed response metadata, pinned signing key membership, body checksum integrity, unique
source APIs, at least one active generic source, and exact v1/v2 revision and active-source
agreement. Fails closed before any Android or iOS store upload.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import hashlib
import json
import os
import re
import ssl
import sys
from typing import Callable
from urllib.error import HTTPError, URLError
from urllib.parse import urljoin, urlsplit
from urllib.request import HTTPRedirectHandler, OpenerDirector, Request, build_opener, HTTPSHandler

V1_DOCUMENT_PATH = "/api/v1/source-config/document"
V2_MANIFEST_PATH = "/api/v2/source-config/manifest"

REQUIRED_SIGNED_HEADERS = (
    "x-config-signature-format",
    "x-config-signature-algorithm",
    "x-config-signing-key-id",
    "x-config-signature",
    "x-config-revision",
    "x-config-checksum",
    "x-config-created-at",
)

KEY_ID_PATTERN = re.compile(r"^[A-Za-z0-9._-]{1,64}$")
CHECKSUM_PATTERN = re.compile(r"^[0-9a-f]{64}$")
DEFAULT_TIMEOUT_SECONDS = 30
MAX_RESPONSE_BYTES = 10 * 1024 * 1024


class CatalogAuthorityError(ValueError):
    """Raised when the live source-config authority fails release preflight checks."""


@dataclass(frozen=True)
class HttpResult:
    status: int
    headers: dict[str, str]
    body: bytes


@dataclass(frozen=True)
class ParsedEndpoint:
    revision: int
    key_id: str
    checksum: str
    active_generic_apis: frozenset[str]
    total_sources: int


@dataclass(frozen=True)
class AuthorityValidationSummary:
    revision: int
    key_id: str
    active_generic_count: int
    v1_total_sources: int
    v2_total_sources: int


class _HttpsOnlyRedirectHandler(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        resolved = urljoin(req.full_url, newurl)
        validate_https_url(resolved, allow_query=True)
        return super().redirect_request(req, fp, code, msg, headers, resolved)


def validate_https_url(url: str, *, allow_query: bool = False) -> str:
    trimmed = (url or "").strip()
    if not trimmed:
        raise CatalogAuthorityError("KIRA_SOURCE_CONFIG_BASE_URL is missing")
    parsed = urlsplit(trimmed)
    if parsed.scheme != "https" or not parsed.hostname:
        raise CatalogAuthorityError(f"Source-config URL must use HTTPS with a host: {trimmed}")
    if parsed.username is not None or parsed.password is not None:
        raise CatalogAuthorityError("Source-config URL must not contain credentials")
    if parsed.fragment:
        raise CatalogAuthorityError("Source-config URL must not contain a fragment")
    if not allow_query and parsed.query:
        raise CatalogAuthorityError("Source-config base URL must not contain a query string")
    return trimmed.rstrip("/")


def parse_pinned_key_ids(raw: str) -> frozenset[str]:
    trimmed = (raw or "").strip()
    if not trimmed:
        raise CatalogAuthorityError("KIRA_SOURCE_CONFIG_PINNED_KEYS is missing")
    key_ids: set[str] = set()
    for entry in trimmed.split(","):
        piece = entry.strip()
        if "=" not in piece:
            raise CatalogAuthorityError("KIRA_SOURCE_CONFIG_PINNED_KEYS entries must use key-id=Base64 format")
        key_id, key_value = piece.split("=", 1)
        key_id = key_id.strip()
        key_value = key_value.strip()
        if not KEY_ID_PATTERN.match(key_id) or not key_value:
            raise CatalogAuthorityError(f"Invalid pinned key entry for key id: {key_id!r}")
        if key_id in key_ids:
            raise CatalogAuthorityError(f"Duplicate pinned signing key id: {key_id}")
        key_ids.add(key_id)
    return frozenset(key_ids)


def fetch_https(url: str, timeout: int = DEFAULT_TIMEOUT_SECONDS) -> HttpResult:
    validate_https_url(url)
    context = ssl.create_default_context()
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    opener: OpenerDirector = build_opener(HTTPSHandler(context=context), _HttpsOnlyRedirectHandler())
    request = Request(url, headers={"Accept": "application/json", "Cache-Control": "no-cache"})
    try:
        with opener.open(request, timeout=timeout) as response:
            status = getattr(response, "status", response.getcode())
            body = response.read(MAX_RESPONSE_BYTES + 1)
            if len(body) > MAX_RESPONSE_BYTES:
                raise CatalogAuthorityError(f"Response from {url} exceeded {MAX_RESPONSE_BYTES} bytes")
            headers = {k.lower(): v.strip() for k, v in response.headers.items()}
            return HttpResult(status=status, headers=headers, body=body)
    except HTTPError as error:
        raise CatalogAuthorityError(f"HTTP {error.code} from {url}") from error
    except URLError as error:
        raise CatalogAuthorityError(f"Network error fetching {url}: {error.reason}") from error


def _validate_endpoint(
    label: str,
    result: HttpResult,
    pinned_key_ids: frozenset[str],
    revision_field: str,
    *,
    default_lifecycle: str | None = None,
) -> ParsedEndpoint:
    if result.status != 200:
        raise CatalogAuthorityError(f"{label} returned HTTP {result.status}; expected 200")
    headers = {k.lower(): v.strip() for k, v in result.headers.items()}
    content_type = headers.get("content-type", "")
    if not content_type.lower().startswith("application/json"):
        raise CatalogAuthorityError(f"{label} must return application/json content-type (got {content_type!r})")

    for header in REQUIRED_SIGNED_HEADERS:
        if not headers.get(header):
            raise CatalogAuthorityError(f"{label} response is missing signed header: {header}")

    key_id = headers["x-config-signing-key-id"]
    if key_id not in pinned_key_ids:
        raise CatalogAuthorityError(
            f"{label} signing key id {key_id!r} is not present in KIRA_SOURCE_CONFIG_PINNED_KEYS"
        )

    try:
        header_revision = int(headers["x-config-revision"])
    except ValueError as error:
        raise CatalogAuthorityError(f"{label} x-config-revision is not an integer") from error
    if header_revision < 1:
        raise CatalogAuthorityError(f"{label} x-config-revision must be >= 1 (got {header_revision})")

    checksum = headers["x-config-checksum"].lower()
    if not CHECKSUM_PATTERN.match(checksum):
        raise CatalogAuthorityError(f"{label} x-config-checksum is not a 64-character hex SHA-256")
    actual_checksum = hashlib.sha256(result.body).hexdigest()
    if actual_checksum != checksum:
        raise CatalogAuthorityError(
            f"{label} body SHA-256 {actual_checksum} does not match x-config-checksum {checksum}"
        )

    etag = headers.get("etag")
    if etag:
        normalized_etag = etag.strip()
        if normalized_etag.startswith("W/"):
            normalized_etag = normalized_etag[2:].strip()
        if normalized_etag.strip('"').lower() != checksum:
            raise CatalogAuthorityError(f"{label} ETag {etag!r} does not match x-config-checksum")

    try:
        payload = json.loads(result.body.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        raise CatalogAuthorityError(f"{label} body is not valid UTF-8 JSON") from error
    if not isinstance(payload, dict):
        raise CatalogAuthorityError(f"{label} JSON root must be an object")

    body_revision = payload.get(revision_field)
    if not isinstance(body_revision, int) or isinstance(body_revision, bool):
        raise CatalogAuthorityError(f"{label} JSON field {revision_field!r} must be an integer")
    if body_revision != header_revision:
        raise CatalogAuthorityError(
            f"{label} JSON {revision_field}={body_revision} does not match x-config-revision={header_revision}"
        )

    sources = payload.get("sources")
    if not isinstance(sources, list):
        raise CatalogAuthorityError(f"{label} JSON field 'sources' must be a list")

    seen_apis: set[str] = set()
    active_generic: set[str] = set()
    for index, entry in enumerate(sources):
        if not isinstance(entry, dict):
            raise CatalogAuthorityError(f"{label} sources[{index}] must be an object")
        api = entry.get("api")
        if not isinstance(api, str) or not api.strip():
            raise CatalogAuthorityError(f"{label} sources[{index}] is missing a non-empty 'api'")
        if api in seen_apis:
            raise CatalogAuthorityError(f"{label} contains duplicate source api: {api!r}")
        seen_apis.add(api)
        lifecycle = (
            entry.get("lifecycle", default_lifecycle)
            if default_lifecycle is not None
            else entry.get("lifecycle")
        )
        if entry.get("engine") == "generic" and lifecycle == "active":
            active_generic.add(api)

    if not active_generic:
        raise CatalogAuthorityError(
            f"{label} has zero active generic sources (engine=='generic' and lifecycle=='active')"
        )

    return ParsedEndpoint(
        revision=header_revision,
        key_id=key_id,
        checksum=checksum,
        active_generic_apis=frozenset(active_generic),
        total_sources=len(sources),
    )


def validate_authority(
    base_url: str,
    pinned_keys: str,
    fetcher: Callable[[str], HttpResult] = fetch_https,
) -> AuthorityValidationSummary:
    normalized_base = validate_https_url(base_url)
    pinned_key_ids = parse_pinned_key_ids(pinned_keys)

    v1_result = fetcher(f"{normalized_base}{V1_DOCUMENT_PATH}")
    v2_result = fetcher(f"{normalized_base}{V2_MANIFEST_PATH}")

    v1 = _validate_endpoint(
        "v1 document",
        v1_result,
        pinned_key_ids,
        revision_field="revision",
        default_lifecycle="active",
    )
    v2 = _validate_endpoint("v2 manifest", v2_result, pinned_key_ids, revision_field="catalogRevision")

    if v1.revision != v2.revision:
        raise CatalogAuthorityError(
            f"v1 document revision ({v1.revision}) does not match v2 manifest catalogRevision ({v2.revision})"
        )
    if v1.key_id != v2.key_id:
        raise CatalogAuthorityError(
            f"v1 signing key id ({v1.key_id}) does not match v2 signing key id ({v2.key_id})"
        )
    if v1.active_generic_apis != v2.active_generic_apis:
        only_v1 = sorted(v1.active_generic_apis - v2.active_generic_apis)
        only_v2 = sorted(v2.active_generic_apis - v1.active_generic_apis)
        raise CatalogAuthorityError(
            f"v1 and v2 active generic sources disagree (only_v1={only_v1}, only_v2={only_v2})"
        )

    return AuthorityValidationSummary(
        revision=v1.revision,
        key_id=v1.key_id,
        active_generic_count=len(v1.active_generic_apis),
        v1_total_sources=v1.total_sources,
        v2_total_sources=v2.total_sources,
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default=os.environ.get("KIRA_SOURCE_CONFIG_BASE_URL", ""))
    parser.add_argument("--pinned-keys", default=os.environ.get("KIRA_SOURCE_CONFIG_PINNED_KEYS", ""))
    args = parser.parse_args(argv)
    try:
        summary = validate_authority(args.base_url, args.pinned_keys)
    except CatalogAuthorityError as error:
        print(f"::error::Source-catalog release gate failed: {error}", file=sys.stderr)
        return 1
    print(
        "Verified live HTTPS source-config authority: "
        f"revision={summary.revision}, key_id={summary.key_id}, "
        f"active_generic_sources={summary.active_generic_count} "
        f"(v1_total={summary.v1_total_sources}, v2_total={summary.v2_total_sources})"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
