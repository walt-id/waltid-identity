import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from test_conformance_eligibility import BUILD, step_script


class BrowserJdkConfigurationTest(unittest.TestCase):
    def test_jdk_discovery_keeps_the_checkout_clean(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            checkout = root / "checkout"
            checkout.mkdir()
            properties = checkout / "gradle.properties"
            properties.write_text("org.gradle.parallel=true\n")
            subprocess.run(["git", "init", "-q"], cwd=checkout, check=True)
            subprocess.run(["git", "add", "gradle.properties"], cwd=checkout, check=True)
            subprocess.run(["git", "-c", "user.name=CI test", "-c", "user.email=ci@example.com",
                            "commit", "-qm", "fixture"], cwd=checkout, check=True)
            user_dir = root / "gradle user home"
            environment = {**os.environ, "GRADLE_USER_HOME": str(user_dir),
                           "JAVA_HOME_17_X64": "/opt/jdk17", "JAVA_HOME_21_X64": "/opt/jdk21"}
            subprocess.run(["sh", "-eu", "-c", step_script(BUILD, "Expose installed JDKs to Gradle")],
                           cwd=checkout, env=environment, check=True)
            self.assertEqual("", subprocess.check_output(["git", "status", "--porcelain"],
                                                       cwd=checkout, text=True))
            self.assertIn("org.gradle.java.installations.paths=/opt/jdk17,/opt/jdk21",
                          (user_dir / "gradle.properties").read_text())


if __name__ == "__main__":
    unittest.main()
