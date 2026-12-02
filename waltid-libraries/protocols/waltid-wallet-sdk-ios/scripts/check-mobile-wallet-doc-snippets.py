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
SWIFT_SDK = PROTOCOLS / "waltid-wallet-sdk-ios"
DOCC = SWIFT_SDK / "Sources/WalletSDK/Documentation.docc"
KOTLIN_JOURNEY = PROTOCOLS / "waltid-openid4vc-wallet-mobile/src/commonTest/kotlin/examples/WalletJourney.kt"
KOTLIN_PERSISTENCE = PROTOCOLS / "waltid-openid4vc-wallet-mobile/src/androidDeviceTest/kotlin/examples/WalletPersistence.kt"
SWIFT_JOURNEY = SWIFT_SDK / "Tests/WalletSDKTests/WalletJourney.swift"


@dataclass(frozen=True)
class Snippet:
    name: str
    source: Path
    docs: tuple[Path, ...]
    integration_guide: str | None = None


SNIPPETS = (
    Snippet("kotlin-wallet-persistence", KOTLIN_PERSISTENCE, (), "10.integrate-the-sdk.md"),
    Snippet("swift-wallet-persistence", SWIFT_JOURNEY, (), "10.integrate-the-sdk.md"),
    Snippet("kotlin-credential-override", KOTLIN_PERSISTENCE, (), "7.keys-and-storage.md"),
    Snippet("swift-credential-override", SWIFT_JOURNEY, (), "7.keys-and-storage.md"),
    Snippet("kotlin-wallet-migration", KOTLIN_JOURNEY, (), "8.backup-and-recovery.md"),
    Snippet("swift-wallet-migration", SWIFT_JOURNEY, (), "8.backup-and-recovery.md"),
    Snippet("kotlin-receive-imports", KOTLIN_JOURNEY, (), "3.receive-credentials.md"),
    Snippet("kotlin-resume-imports", KOTLIN_JOURNEY, (), "3.receive-credentials.md"),
    Snippet("kotlin-receive-offer", KOTLIN_JOURNEY, (), "3.receive-credentials.md"),
    Snippet("swift-receive-offer", SWIFT_JOURNEY, (DOCC / "IssuingCredentials.md",), "3.receive-credentials.md"),
    Snippet("kotlin-resume-authorization", KOTLIN_JOURNEY, (), "3.receive-credentials.md"),
    Snippet("swift-resume-authorization", SWIFT_JOURNEY, (DOCC / "IssuingCredentials.md",), "3.receive-credentials.md"),
    Snippet("kotlin-review-submit", KOTLIN_JOURNEY, (), "4.present-credentials.md"),
    Snippet("swift-review-submit", SWIFT_JOURNEY, (DOCC / "PresentingCredentials.md",), "4.present-credentials.md"),
    Snippet(
        "kotlin-proximity-session",
        REPO_ROOT / "waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/src/commonTest/kotlin/id/walt/wallet2/mobile/ProximitySnippets.kt",
        (
            REPO_ROOT / "waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/docs/proximity.md",
        ),
    ),
    Snippet(
        "kotlin-proximity-preparation",
        REPO_ROOT / "waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/src/commonTest/kotlin/id/walt/wallet2/mobile/ProximitySnippets.kt",
        (
            REPO_ROOT / "waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/docs/proximity.md",
        ),
    ),
    Snippet(
        "swift-proximity-session",
        REPO_ROOT / "waltid-libraries/protocols/waltid-wallet-sdk-ios/Tests/WalletSDKTests/ProximityDocumentationSnippets.swift",
        (
            REPO_ROOT / "waltid-libraries/protocols/waltid-wallet-sdk-ios/Sources/WalletSDK/Documentation.docc/ProximityPresentation.md",
        ),
    ),
    Snippet(
        "swift-proximity-preparation",
        REPO_ROOT / "waltid-libraries/protocols/waltid-wallet-sdk-ios/Tests/WalletSDKTests/ProximityDocumentationSnippets.swift",
        (
            REPO_ROOT / "waltid-libraries/protocols/waltid-wallet-sdk-ios/Sources/WalletSDK/Documentation.docc/ProximityPresentation.md",
        ),
    ),
    Snippet(
        "kotlin-default-persistence",
        REPO_ROOT / "waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/src/commonTest/kotlin/id/walt/wallet2/mobile/WalletPersistenceSnippetsTest.kt",
        (REPO_ROOT / "waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/docs/persistence.md",),
    ),
    Snippet(
        "kotlin-provided-database-key",
        REPO_ROOT / "waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/src/commonTest/kotlin/id/walt/wallet2/mobile/WalletPersistenceSnippetsTest.kt",
        (REPO_ROOT / "waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/docs/persistence.md",),
    ),
    Snippet(
        "kotlin-custom-credential-store",
        REPO_ROOT / "waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/src/commonTest/kotlin/id/walt/wallet2/mobile/WalletPersistenceSnippetsTest.kt",
        (REPO_ROOT / "waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/docs/persistence.md",),
    ),
    Snippet(
        "kotlin-store-overrides",
        REPO_ROOT / "waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/src/commonTest/kotlin/id/walt/wallet2/mobile/WalletPersistenceSnippetsTest.kt",
        (REPO_ROOT / "waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/docs/persistence.md",),
    ),
    Snippet(
        "swift-provided-database-key",
        REPO_ROOT / "waltid-libraries/protocols/waltid-wallet-sdk-ios/Tests/WalletSDKTests/WalletPersistenceSnippetsTests.swift",
        (
            REPO_ROOT / "waltid-libraries/protocols/waltid-wallet-sdk-ios/docs/persistence.md",
            REPO_ROOT / "waltid-libraries/protocols/waltid-wallet-sdk-ios/Sources/WalletSDK/Documentation.docc/WalletSDK.md",
        ),
    ),
    Snippet(
        "swift-custom-credential-store",
        REPO_ROOT / "waltid-libraries/protocols/waltid-wallet-sdk-ios/Tests/WalletSDKTests/WalletPersistenceSnippetsTests.swift",
        (REPO_ROOT / "waltid-libraries/protocols/waltid-wallet-sdk-ios/docs/persistence.md",),
    ),
    Snippet(
        "swift-credential-and-did-overrides",
        REPO_ROOT / "waltid-libraries/protocols/waltid-wallet-sdk-ios/Tests/WalletSDKTests/WalletPersistenceSnippetsTests.swift",
        (
            REPO_ROOT / "waltid-libraries/protocols/waltid-wallet-sdk-ios/docs/persistence.md",
            REPO_ROOT / "waltid-libraries/protocols/waltid-wallet-sdk-ios/Sources/WalletSDK/Documentation.docc/WalletSDK.md",
            REPO_ROOT / "waltid-libraries/protocols/waltid-wallet-sdk-ios/Sources/WalletSDK/Documentation.docc/GettingStarted.md",
        ),
    ),
    Snippet(
        "swift-combined-persistence",
        REPO_ROOT / "waltid-libraries/protocols/waltid-wallet-sdk-ios/Tests/WalletSDKTests/WalletPersistenceSnippetsTests.swift",
        (REPO_ROOT / "waltid-libraries/protocols/waltid-wallet-sdk-ios/docs/persistence.md",),
    ),
)


def normalize(value: str) -> str:
    return textwrap.dedent(value).strip("\n").rstrip()


def rel(path: Path) -> str:
    return os.path.relpath(path, REPO_ROOT)


def extract_source(path: Path, name: str) -> str:
    text = path.read_text()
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
                        help="Check the published journey examples in a waltid-docs mobile-wallet directory.")
    guides = parser.parse_args().integration_guides
    failures = []
    for snippet in SNIPPETS:
        docs = snippet.docs
        if guides is not None:
            if not snippet.integration_guide:
                continue
            docs = (guides / snippet.integration_guide,)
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
