#!/usr/bin/env python3
"""Compare published mobile wallet examples with the source snippets compiled by each SDK."""

from __future__ import annotations

import argparse
import difflib
import os
import re
import sys
import textwrap
from dataclasses import dataclass
from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parents[4]
PROTOCOLS = REPO_ROOT / "waltid-libraries/protocols"
KOTLIN_SDK = PROTOCOLS / "waltid-openid4vc-wallet-mobile"
SWIFT_SDK = PROTOCOLS / "waltid-wallet-sdk-ios"
KOTLIN_PERSISTENCE = KOTLIN_SDK / "src/commonTest/kotlin/id/walt/wallet2/mobile/WalletPersistenceSnippetsTest.kt"
SWIFT_PERSISTENCE = SWIFT_SDK / "Tests/WalletSDKTests/WalletPersistenceSnippetsTests.swift"
KOTLIN_PROXIMITY = KOTLIN_SDK / "src/commonTest/kotlin/id/walt/wallet2/mobile/ProximitySnippets.kt"
SWIFT_PROXIMITY = SWIFT_SDK / "Tests/WalletSDKTests/ProximityDocumentationSnippets.swift"
KOTLIN_JOURNEY = KOTLIN_SDK / "src/commonTest/kotlin/examples/WalletJourney.kt"
SWIFT_JOURNEY = SWIFT_SDK / "Tests/WalletSDKTests/WalletJourney.swift"


@dataclass(frozen=True)
class Snippet:
    name: str
    source: Path
    docs: tuple[Path, ...]
    integration_guide: str | None = None


KOTLIN_STATUS = KOTLIN_SDK / "src/commonTest/kotlin/examples/CredentialStatusGuide.kt"
SWIFT_STATUS = SWIFT_SDK / "Tests/WalletSDKTests/CredentialStatusGuide.swift"


KOTLIN_RECOVERY = KOTLIN_SDK / "src/commonTest/kotlin/examples/IdentityRecoveryGuide.kt"
SWIFT_RECOVERY = SWIFT_SDK / "Tests/WalletSDKTests/IdentityRecoveryGuide.swift"


KOTLIN_DIGITAL = KOTLIN_SDK / "src/androidHostTest/kotlin/examples/DigitalCredentialsGuide.kt"
SWIFT_DIGITAL = SWIFT_SDK / "Tests/WalletSDKTests/DigitalCredentialsGuide.swift"


SNIPPETS = (
    Snippet("kotlin-history-page", KOTLIN_JOURNEY, (), "transaction-history.md"),
    Snippet("swift-history-page", SWIFT_JOURNEY, (), "transaction-history.md"),
    Snippet("kotlin-history-report", KOTLIN_JOURNEY, (), "transaction-history.md"),
    Snippet("swift-history-report", SWIFT_JOURNEY, (), "transaction-history.md"),
    Snippet("kotlin-history-purge", KOTLIN_JOURNEY, (), "transaction-history.md"),
    Snippet("swift-history-purge", SWIFT_JOURNEY, (), "transaction-history.md"),
    Snippet("kotlin-wallet-migration", KOTLIN_JOURNEY, (), "backup-and-recovery.md"),
    Snippet("swift-wallet-migration", SWIFT_JOURNEY, (), "backup-and-recovery.md"),
    Snippet("kotlin-block-store", PROTOCOLS / "waltid-openid4vc-wallet-recovery-blockstore/src/androidDeviceTest/kotlin/examples/RecoveryProviderExample.kt", (), "backup-and-recovery.md"),
    Snippet("kotlin-keychain", PROTOCOLS / "waltid-openid4vc-wallet-recovery-keychain/src/iosTest/kotlin/examples/RecoveryProviderExample.kt", (), "backup-and-recovery.md"),
    Snippet("swift-keychain", SWIFT_RECOVERY, (), "backup-and-recovery.md"),
    Snippet("kotlin-create-recoverable", KOTLIN_RECOVERY, (), "backup-and-recovery.md"),
    Snippet("swift-create-recoverable", SWIFT_RECOVERY, (), "backup-and-recovery.md"),
    Snippet("kotlin-backup-restore", KOTLIN_RECOVERY, (), "backup-and-recovery.md"),
    Snippet("swift-backup-restore", SWIFT_RECOVERY, (), "backup-and-recovery.md"),
    Snippet("kotlin-custodian", PROTOCOLS / "waltid-openid4vc-wallet-custody-enterprise/src/commonTest/kotlin/examples/CustodyExample.kt", (), "backup-and-recovery.md"),
    Snippet("swift-custodian", SWIFT_RECOVERY, (), "backup-and-recovery.md"),
    Snippet("sql-wallet-card", KOTLIN_SDK / "src/androidHostTest/resources/wallet-card.sql", (), "keys-and-storage.md"),
    Snippet("kotlin-card-payload", KOTLIN_SDK / "src/androidHostTest/kotlin/examples/StoredCardTest.kt", (), "keys-and-storage.md"),
    Snippet("swift-card-payload", SWIFT_SDK / "Tests/WalletSDKTests/StoredCardTests.swift", (), "keys-and-storage.md"),
    Snippet("kotlin-read-offer", KOTLIN_JOURNEY, (), "integrate-the-sdk.md"),
    Snippet("swift-read-offer", SWIFT_JOURNEY, (), "integrate-the-sdk.md"),
    Snippet("kotlin-cards", KOTLIN_STATUS, (), "integrate-the-sdk.md"),
    Snippet("swift-cards", SWIFT_STATUS, (), "integrate-the-sdk.md"),
    Snippet("kotlin-status", KOTLIN_STATUS, (), "check-credential-status.md"),
    Snippet("swift-status", SWIFT_STATUS, (), "check-credential-status.md"),
    Snippet("kotlin-trust-imports", KOTLIN_JOURNEY, (), "security.md"),
    Snippet("kotlin-trust", KOTLIN_JOURNEY, (), "security.md"),
    Snippet("swift-trust", SWIFT_JOURNEY, (), "security.md"),
    Snippet("kotlin-open-wallet", KOTLIN_SDK / "src/androidHostTest/kotlin/examples/ReadmeQuickstart.kt", (KOTLIN_SDK / "README.md",)),
    Snippet("swift-open-wallet", SWIFT_SDK / "Tests/WalletSDKTests/ReadmeQuickstart.swift", (SWIFT_SDK / "README.md",)),
    Snippet("kotlin-wallet-provider", KOTLIN_SDK / "src/androidHostTest/kotlin/examples/WalletProviderExample.kt", (), "receive-credentials.md"),
    Snippet("kotlin-wallet-provider-choice", KOTLIN_SDK / "src/androidHostTest/kotlin/examples/WalletProviderExample.kt", (), "receive-credentials.md"),
    Snippet("swift-wallet-provider", SWIFT_SDK / "Tests/WalletSDKTests/WalletProviderExample.swift", (), "receive-credentials.md"),
    Snippet("swift-wallet-provider-choice", SWIFT_SDK / "Tests/WalletSDKTests/WalletProviderExample.swift", (), "receive-credentials.md"),
    Snippet("kotlin-receive-imports", KOTLIN_JOURNEY, (), "receive-credentials.md"),
    Snippet("kotlin-resume-imports", KOTLIN_JOURNEY, (), "receive-credentials.md"),
    Snippet("kotlin-issuer-policy", KOTLIN_JOURNEY, (), "receive-credentials.md"),
    Snippet("swift-issuer-policy", SWIFT_JOURNEY, (), "receive-credentials.md"),
    Snippet("kotlin-receive-offer", KOTLIN_JOURNEY, (), "receive-credentials.md"),
    Snippet("kotlin-offer-input", KOTLIN_JOURNEY, (), "receive-credentials.md"),
    Snippet("swift-offer-input", SWIFT_JOURNEY, (), "receive-credentials.md"),
    Snippet("swift-receive-offer", SWIFT_JOURNEY, (), "receive-credentials.md"),
    Snippet("kotlin-resume-authorization", KOTLIN_JOURNEY, (), "receive-credentials.md"),
    Snippet("swift-resume-authorization", SWIFT_JOURNEY, (), "receive-credentials.md"),
    Snippet("kotlin-resume-signing", KOTLIN_JOURNEY, (), "receive-credentials.md"),
    Snippet("swift-resume-signing", SWIFT_JOURNEY, (), "receive-credentials.md"),
    Snippet("kotlin-delivery-imports", KOTLIN_JOURNEY, (), "receive-credentials.md"),
    Snippet("kotlin-select-copies", KOTLIN_JOURNEY, (), "receive-credentials.md"),
    Snippet("swift-select-copies", SWIFT_JOURNEY, (), "receive-credentials.md"),
    Snippet("kotlin-record-delivery", KOTLIN_JOURNEY, (), "receive-credentials.md"),
    Snippet("swift-record-delivery", SWIFT_JOURNEY, (), "receive-credentials.md"),
    Snippet("kotlin-recent-results", KOTLIN_JOURNEY, (), "receive-credentials.md"),
    Snippet("swift-recent-results", SWIFT_JOURNEY, (), "receive-credentials.md"),
    Snippet("kotlin-resume-delivery", KOTLIN_JOURNEY, (), "receive-credentials.md"),
    Snippet("swift-resume-delivery", SWIFT_JOURNEY, (), "receive-credentials.md"),
    Snippet("kotlin-present-delivery", KOTLIN_JOURNEY, (), "present-credentials.md"),
    Snippet("swift-present-delivery", SWIFT_JOURNEY, (), "present-credentials.md"),
    Snippet("kotlin-present-choice", KOTLIN_JOURNEY, (), "present-credentials.md"),
    Snippet("swift-present-choice", SWIFT_JOURNEY, (), "present-credentials.md"),
    Snippet("kotlin-verifier-policy", KOTLIN_JOURNEY, (), "security.md"),
    Snippet("swift-verifier-policy", SWIFT_JOURNEY, (), "security.md"),
    Snippet("kotlin-review-submit", KOTLIN_JOURNEY, (), "present-credentials.md"),
    Snippet("swift-review-submit", SWIFT_JOURNEY, (), "present-credentials.md"),
    Snippet("kotlin-transactions", KOTLIN_JOURNEY, (), "present-credentials.md"),
    Snippet("swift-transactions", SWIFT_JOURNEY, (), "present-credentials.md"),
    Snippet("kotlin-proximity-session", KOTLIN_PROXIMITY, (), "proximity-sharing.md"),
    Snippet("swift-proximity-session", SWIFT_PROXIMITY, (), "proximity-sharing.md"),
    Snippet("kotlin-proximity-decide", KOTLIN_PROXIMITY, (), "proximity-sharing.md"),
    Snippet("swift-proximity-decide", SWIFT_PROXIMITY, (), "proximity-sharing.md"),
    Snippet("kotlin-proximity-reader", KOTLIN_PROXIMITY, (), "proximity-sharing.md"),
    Snippet("swift-proximity-reader", SWIFT_PROXIMITY, (), "proximity-sharing.md"),
    Snippet("kotlin-proximity-preparation", KOTLIN_PROXIMITY, (), "proximity-sharing.md"),
    Snippet("swift-proximity-preparation", SWIFT_PROXIMITY, (), "proximity-sharing.md"),
    Snippet("kotlin-default-persistence", KOTLIN_PERSISTENCE, (), "keys-and-storage.md"),
    Snippet("kotlin-provided-database-key", KOTLIN_PERSISTENCE, (), "keys-and-storage.md"),
    Snippet("swift-provided-database-key", SWIFT_PERSISTENCE, (), "keys-and-storage.md"),
    Snippet("kotlin-custom-credential-store", KOTLIN_PERSISTENCE, (), "keys-and-storage.md"),
    Snippet("swift-custom-credential-store", SWIFT_PERSISTENCE, (), "keys-and-storage.md"),
    Snippet("kotlin-store-overrides", KOTLIN_PERSISTENCE, (), "keys-and-storage.md"),
    Snippet("swift-credential-and-did-overrides", SWIFT_PERSISTENCE, (), "keys-and-storage.md"),
    Snippet("kotlin-account-android", KOTLIN_SDK / "src/androidHostTest/kotlin/examples/AccountGuide.kt", (), "integrate-the-sdk.md"),
    Snippet("kotlin-account-ios", KOTLIN_SDK / "src/iosTest/kotlin/examples/AccountGuide.kt", (), "integrate-the-sdk.md"),
    Snippet("kotlin-account", KOTLIN_SDK / "src/commonTest/kotlin/examples/AccountScreen.kt", (), "integrate-the-sdk.md"),
    Snippet("swift-account", SWIFT_SDK / "Tests/WalletSDKTests/AccountGuide.swift", (), "integrate-the-sdk.md"),
    Snippet("kotlin-maintenance", KOTLIN_SDK / "src/androidHostTest/kotlin/examples/MaintenanceGuide.kt", (), "check-credential-status.md"),
    Snippet("swift-maintenance", SWIFT_SDK / "Tests/WalletSDKTests/MaintenanceGuide.swift", (), "check-credential-status.md"),
    Snippet("kotlin-dc-presence", KOTLIN_DIGITAL, (), "digital-credentials-api.md"),
    Snippet("kotlin-dc-values", KOTLIN_DIGITAL, (), "digital-credentials-api.md"),
    Snippet("kotlin-dc-refresh", KOTLIN_DIGITAL, (), "digital-credentials-api.md"),
    Snippet("kotlin-dc-policy", KOTLIN_DIGITAL, (), "digital-credentials-api.md"),
    Snippet("swift-dc-publish", SWIFT_DIGITAL, (), "digital-credentials-api.md"),
    Snippet("kotlin-dc-clear-create", KOTLIN_DIGITAL, (), "digital-credentials-api.md"),
    Snippet("kotlin-dc-get", KOTLIN_DIGITAL, (), "digital-credentials-api.md"),
    Snippet("kotlin-dc-openid", KOTLIN_DIGITAL, (), "digital-credentials-api.md"),
    Snippet("kotlin-dc-create", KOTLIN_DIGITAL, (), "digital-credentials-api.md"),
    Snippet("kotlin-dc-annex", KOTLIN_DIGITAL, (), "digital-credentials-api.md"),
    Snippet("swift-dc-store", SWIFT_DIGITAL, (), "digital-credentials-api.md"),
    Snippet("swift-dc-review", SWIFT_DIGITAL, (), "digital-credentials-api.md"),
    Snippet("swift-dc-send", SWIFT_DIGITAL, (), "digital-credentials-api.md"),
    Snippet("swift-dc-decode", SWIFT_DIGITAL, (), "digital-credentials-api.md"),
)


def normalize(value: str) -> str:
    return textwrap.dedent(value).strip("\n").rstrip()


def rel(path: Path) -> str:
    return os.path.relpath(path, REPO_ROOT)


def extract_source(path: Path, name: str) -> str:
    text = path.read_text()
    if path.suffix == ".sql":
        return normalize(text)
    pattern = re.compile(
        rf"^[ \t]*// doc-snippet:start {re.escape(name)}[ \t]*\n"
        rf"(?P<body>.*?)"
        rf"^[ \t]*// doc-snippet:end {re.escape(name)}[ \t]*$",
        re.MULTILINE | re.DOTALL,
    )
    bodies = pattern.findall(text)
    if len(bodies) != 1:
        raise ValueError(f"{rel(path)} must contain one source snippet {name}, found {len(bodies)}")
    return normalize(bodies[0])


def extract_doc(path: Path, name: str) -> str:
    text = path.read_text()
    marker = re.compile(
        rf"<!-- doc-snippet:start {re.escape(name)} -->"
        rf"(?P<body>.*?)"
        rf"<!-- doc-snippet:end {re.escape(name)} -->",
        re.DOTALL,
    )
    bodies = marker.findall(text)
    if len(bodies) != 1:
        raise ValueError(f"{rel(path)} must contain one doc snippet {name}, found {len(bodies)}")

    blocks = re.findall(r"^```([\w-]*)\n(.*?)\n```$", bodies[0], re.MULTILINE | re.DOTALL)
    language = name.split("-", 1)[0]
    if len(blocks) != 1 or blocks[0][0] != language:
        raise ValueError(f"{rel(path)} doc snippet {name} must contain exactly one {language} code block")
    return normalize(blocks[0][1])


def compare(name: str, source_path: Path, source: str, doc_path: Path) -> str | None:
    doc = extract_doc(doc_path, name)
    if source == doc:
        return None
    return "\n".join(
        difflib.unified_diff(
            source.splitlines(),
            doc.splitlines(),
            fromfile=f"{rel(source_path)}:{name}",
            tofile=f"{rel(doc_path)}:{name}",
            lineterm="",
        )
    )


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--integration-guides", type=Path, metavar="DIRECTORY",
                        help="Check the published Kotlin, Swift and SQL examples in a waltid-docs mobile-wallet directory.")
    guides = parser.parse_args().integration_guides
    failures = []
    pages = {}
    if guides is not None:
        expected = {(s.integration_guide, s.name) for s in SNIPPETS if s.integration_guide}
        for doc in guides.rglob("*.md"):
            # Navigation order can change without changing the guide URL.
            page = re.sub(r"^\d+\.", "", doc.relative_to(guides).as_posix())
            if page in pages:
                failures.append(f"Duplicate guide {page} in {guides}")
            pages[page] = doc
            active = None
            previous = ""
            for line_number, line in enumerate(doc.read_text().splitlines(), 1):
                line = line.strip()
                marker = re.fullmatch(r"<!-- doc-snippet:(start|end) ([^ ]+) -->", line)
                if marker:
                    action, name = marker.groups()
                    if (page, name) not in expected:
                        failures.append(f"Unregistered example {name} in {rel(doc)}")
                    if active != (None if action == "start" else name):
                        failures.append(f"Mismatched example marker in {rel(doc)}:{line_number}")
                    active = name if action == "start" else None
                elif active is None and re.match(r"(?:`{3,}|~{3,})\s*(?:kotlin|swift|sql)\b", line, re.I):
                    if line != "```kotlin" or previous != "<!-- Gradle configuration -->":
                        failures.append(f"Unmarked SDK example in {rel(doc)}:{line_number}")
                if line:
                    previous = line
            if active:
                failures.append(f"Unclosed example {active} in {rel(doc)}")
    for snippet in SNIPPETS:
        docs = snippet.docs
        if guides is not None:
            if not snippet.integration_guide:
                continue
            if snippet.integration_guide not in pages:
                failures.append(f"Missing guide {snippet.integration_guide} in {guides}")
                continue
            docs = (pages[snippet.integration_guide],)
        try:
            source = extract_source(snippet.source, snippet.name)
            for doc in docs:
                diff = compare(snippet.name, snippet.source, source, doc)
                if diff:
                    failures.append(diff)
        except (OSError, ValueError) as error:
            failures.append(str(error))

    if failures:
        print("Mobile wallet doc snippets are out of date:", file=sys.stderr)
        print("\n\n".join(failures), file=sys.stderr)
        return 1

    print("Mobile wallet doc snippets are up to date.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
