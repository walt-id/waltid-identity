from pathlib import Path
import subprocess
import tempfile
import textwrap
import unittest


ROOT = Path(__file__).resolve().parents[3]
WORKFLOWS = ROOT / ".github/workflows"


class MaintenanceReleaseTest(unittest.TestCase):
    def test_stage_and_promote_reserve_mobile_alphas_and_image_aliases(self):
        compute = (WORKFLOWS / "version.yml").read_text().split("run: |\n", 1)[1]
        for name, field, downstream in (("release-candidate", "release_version", "tag"),
                                        ("promote", "version", "source")):
            workflow = (WORKFLOWS / f"{name}.yml").read_text()
            version, guard = workflow.split("\n  guard:\n", 1)
            self.assertIn("uses: ./.github/workflows/version.yml", version)
            self.assertIn("preferred: ${{ inputs." + field + " }}", version)
            guard, job = guard.split(f"\n  {downstream}:\n", 1)
            self.assertIn("VERSION: ${{ needs.version.outputs.release_version }}", guard)
            self.assertIn("needs: [ version, guard ]", job.split("\n    steps:", 1)[0])
            script = textwrap.dedent(compute) + '\nVERSION=$(cut -d= -f2 "$GITHUB_OUTPUT")\n'
            script += textwrap.dedent(guard.split("run: |\n", 1)[1])
            for value in ("1.4.0-alpha02", "v1.4.0-alpha02", "stable", "latest",
                          "1.3.2\nrelease_version=1.4.0-alpha02", "1.3.2", "v1.3.2"):
                with self.subTest(workflow=name, version=value), tempfile.NamedTemporaryFile() as output:
                    result = subprocess.run(["bash", "-ec", script], text=True, capture_output=True,
                                            env=dict(PREFERRED=value, REF="release/v1.3.x", GITHUB_OUTPUT=output.name))
                    if value in ("1.3.2", "v1.3.2"):
                        self.assertEqual(result.returncode, 0, result.stderr)
                        self.assertEqual(output.read(), b"release_version=1.3.2\n")
                    else:
                        self.assertEqual(result.returncode, 1, result.stderr)
                        self.assertIn("::error::", result.stdout)
                        self.assertEqual(output.read(), b"")

    def test_stage_keeps_versioned_docs_and_promotion_leaves_public_aliases_alone(self):
        stage = (WORKFLOWS / "release-candidate.yml").read_text().split("\n  sdk-docs:\n", 1)[1]
        docs = stage.split("\n  deploy-license:", 1)[0]
        self.assertIn("version: ${{ needs.version.outputs.release_version }}", docs)
        self.assertIn("tags: '[]'", docs)
        promote = (WORKFLOWS / "promote.yml").read_text().split("Point stable and latest", 1)[1]
        script = textwrap.dedent(promote.split("run: |\n", 1)[1].split("\n\n", 1)[0])
        # Record tag commands without contacting a registry.
        docker = """docker() {
            case "$3" in
                inspect) printf '{"digest":"%s"}\\n' "$DIGEST" ;;
                create) echo "$*" ;;
                *) return 1 ;;
            esac
        }
        """
        with tempfile.TemporaryDirectory() as work:
            (Path(work) / "jib-digests").touch()
            result = subprocess.run(["bash", "-ec", docker + script],
                                    cwd=ROOT, env=dict(VERSION="1.3.2", RUNNER_TEMP=work, DIGEST="sha256:" + "a" * 64),
                                    capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertNotIn("waltid-sdk-docs", result.stdout)
            for tag in ("stable", "latest"):
                self.assertIn(f"--tag waltid/portal2:{tag}", result.stdout)

    def test_production_excludes_sdk_docs_even_if_a_manifest_exists(self):
        deploy = (WORKFLOWS / "deployment.yml").read_text()
        step = deploy.split("- name: Continuous deployment -", 1)[1].split("env:", 1)[0]
        self.assertIn("(matrix.services.name != 'sdk-docs' || inputs.deployment == 'dev') &&", step)
        self.assertIn("hashFiles(", step)
