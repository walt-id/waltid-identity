#!/usr/bin/env python3
"""Private, interactive companion for local HAIP VP wallet runs."""
import os
from pathlib import Path
import re
import select
import socket
import sys
import tempfile

REASONS = {
    ("dc_api.jwt", "access_denied"): "The wallet cannot satisfy a required credential or claim.",
    ("dc_api.jwt", "invalid_request"): "The signed request has a missing or invalid type. No claims were trusted.",
    ("direct_post.jwt", "invalid_request"): "The request is missing a nonce.",
    ("direct_post.jwt", "invalid_transaction_data"): "The transaction data is unsupported.",
}


def respond(peer):
    peer.settimeout(5)
    request = peer.makefile("rb").read(129)
    fields = request.decode("ascii").split(" ")
    if len(fields) != 3 or not re.fullmatch(r"[a-zA-Z0-9_-]{1,80}", fields[0]):
        return
    test, mode, code = fields
    reason = REASONS.get((mode, code))
    if not reason:
        return
    print(f"\nLocal OIDF test {test} via {mode}\n{reason}")
    print(f"Notify the local verifier with {code}? This reveals the refusal without sending a credential.")
    print(f"Type 'notify {test}' within 55 seconds to send, or press Enter to dismiss. ", end="", flush=True)
    if not select.select([sys.stdin], [], [], 55)[0]:
        print("\nPrompt expired. No decision recorded.")
        return
    answer = input()
    if answer == f"notify {test}":
        peer.sendall(b"notify " + request)
    else:
        print("Dismissed.")


def main():
    if not sys.stdin.isatty():
        sys.exit("Run this prompt interactively in a private terminal.")
    os.umask(0o077)
    with tempfile.TemporaryDirectory(prefix="wallet-", dir="/tmp") as directory, \
            socket.socket(socket.AF_UNIX) as server:
        path = str(Path(directory) / "holder.sock")
        server.bind(path)
        server.listen(1)
        print(f"Set this in the terminal running the local suite\nexport CONFORMANCE_HOLDER_SOCKET={path}")
        while True:
            peer, _ = server.accept()
            with peer:
                try:
                    respond(peer)
                except (OSError, UnicodeError):
                    print("Prompt expired or unavailable. No decision recorded.")


if __name__ == "__main__":
    try:
        main()
    except (KeyboardInterrupt, EOFError):
        print("\nHolder prompt closed.")
