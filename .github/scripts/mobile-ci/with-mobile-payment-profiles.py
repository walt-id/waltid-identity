"""Serve one live payment-profile snapshot on loopback for an Android or iOS simulator run."""

import argparse
import json
import os
import subprocess
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener


class HttpsProfileRedirects(HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, new_url):
        if urlsplit(new_url).scheme != "https":
            raise ValueError("The payment profile catalogue must use HTTPS")
        return super().redirect_request(request, response, code, message, headers, new_url)


def run_android(command, host_port):
    adb = os.environ.get("ADB_BIN") or "adb"
    # Use the emulator's adb transport so the app can reach the runner's loopback fixture.
    port = subprocess.check_output(
        [adb, "reverse", "tcp:0", f"tcp:{host_port}"], text=True, timeout=15,
    ).strip()
    try:
        url = f"http://127.0.0.1:{port}/transaction-data-profiles"
        test_status = subprocess.run([*command, f"-PtransactionDataProfiles.url={url}"]).returncode
    finally:
        try:
            cleanup_status = subprocess.run([adb, "reverse", "--remove", f"tcp:{port}"], timeout=15).returncode
        except (OSError, subprocess.TimeoutExpired) as error:
            print(f"Could not remove the ADB profile tunnel: {error}", file=sys.stderr)
            cleanup_status = 1
    return test_status or cleanup_status


def main(command, platform):
    request = Request(
        "https://wallet2.demo.walt.id/transaction-data-profiles",
        headers={"Accept": "application/json"},
    )
    with build_opener(HttpsProfileRedirects).open(request, timeout=30) as response:
        profiles = response.read()
    decoded = json.loads(profiles)
    if not isinstance(decoded, list) or not decoded:
        raise ValueError("The public demo returned no transaction data profiles")

    class ProfileHandler(BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path != "/transaction-data-profiles":
                self.send_error(404)
                return
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(profiles)))
            self.end_headers()
            self.wfile.write(profiles)

    with ThreadingHTTPServer(("127.0.0.1", 0), ProfileHandler) as server:
        worker = Thread(target=server.serve_forever)
        worker.start()
        try:
            if platform == "ios":
                url = f"http://127.0.0.1:{server.server_port}/transaction-data-profiles"
                env = {**os.environ, "TEST_RUNNER_TRANSACTION_DATA_PROFILES_URL": url}
                return subprocess.run(command, env=env).returncode
            return run_android(command, server.server_port)
        finally:
            server.shutdown()
            worker.join()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("platform", choices=("android", "ios"))
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    if not args.command:
        parser.error("missing test command")
    sys.exit(main(args.command, args.platform))
