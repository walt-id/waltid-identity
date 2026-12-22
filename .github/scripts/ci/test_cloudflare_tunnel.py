from pathlib import Path
import subprocess
import tempfile
import unittest


SCRIPT = Path(__file__).with_name("cloudflare-tunnel.sh")


class CloudflareTunnelReadinessTest(unittest.TestCase):
    def probe(self, statuses):
        # Execute the real readiness function with deterministic curl responses.
        definitions = SCRIPT.read_text().split("command=${1:-}", 1)[0]
        with tempfile.TemporaryDirectory() as directory:
            counter = Path(directory) / "calls"
            counter.write_text("0")
            commands = r'''
curl() {
  local count=$(<"$COUNTER")
  printf '%s' "$((count + 1))" > "$COUNTER"
  local values=($STATUSES)
  printf '%s' "${values[count]:-${values[-1]}}"
}
sleep() { :; }
wait_routed https://tunnel.example 12 $$
'''
            result = subprocess.run(["bash", "-c", definitions + commands],
                                    env={"COUNTER": str(counter), "STATUSES": " ".join(statuses)},
                                    capture_output=True, text=True, timeout=5)
            return result.returncode, int(counter.read_text())

    def test_gateway_errors_do_not_report_a_ready_tunnel(self):
        for status in ("000", "500", "503", "504", "521", "522", "525", "530"):
            with self.subTest(status=status):
                self.assertEqual((1, 12), self.probe([status]))

    def test_waits_until_traffic_reaches_the_tunnel(self):
        for status in ("200", "302", "404", "502"):
            with self.subTest(status=status):
                self.assertEqual((0, 3), self.probe(["522", "525", status]))


if __name__ == "__main__":
    unittest.main()
