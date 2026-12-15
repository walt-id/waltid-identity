"""Find fresh Android test evidence for metadata changes to the same pull request."""
import hashlib
import json
import os
from datetime import datetime, timedelta, timezone
from pathlib import Path
import subprocess


def fingerprint(event, env):
    pr = event["pull_request"]
    values = [str(pr["number"]), pr["head"]["sha"], pr["base"]["sha"]]
    values.extend(env[key] for key in ("GITHUB_REPOSITORY", "GITHUB_SHA", "GITHUB_WORKFLOW_SHA",
                                       "PHASE", "RUNNER_ARCH", "ImageOS", "ImageVersion", "API", "TARGET"))
    if env["PHASE"] in ("compose-demo", "enterprise-mobile"):
        values.append(env.get("ANDROID_GOOGLE_SERVICES_CONFIG_REVISION", "").strip())
        app_src = (Path(env["GITHUB_WORKSPACE"]) / "waltid-identity/waltid-applications"
                   / "waltid-wallet-demo-compose/androidApp/src")
        for flavor in ("preview", "production"):
            values.append("present" if (app_src / flavor / "google-services.json").is_file() else "absent")
    for repo in (".", "waltid-identity", "waltid-identity-enterprise", "waltid-identity-enterprise-license"):
        values.append(subprocess.check_output(["git", "-C", repo, "rev-parse", "HEAD"], text=True).strip())
    if not all(values):
        raise ValueError("incomplete Android phase identity")
    digest = hashlib.sha256(json.dumps(values).encode())
    sdk = Path(env["ANDROID_HOME"])
    packages = ["emulator", "platform-tools", "build-tools/37.0.0", "platforms/android-34",
                f"platforms/android-{env['API']}", f"system-images/android-{env['API']}/{env['TARGET']}/x86_64"]
    for file in [Path(env["JAVA_HOME"]) / "release", *(sdk / p / "package.xml" for p in packages)]:
        digest.update(hashlib.sha256(file.read_bytes()).digest())
    return digest.hexdigest()


def api(path):
    return json.loads(subprocess.check_output(["gh", "api", path], text=True, timeout=20))


def previous_job(repository, head, run_id, phase, key, now, fetch=api):
    root = f"repos/{repository}/actions"
    runs = fetch(f"{root}/workflows/build.yml/runs?event=pull_request&head_sha={head}&per_page=10")
    prior = next((r for r in runs["workflow_runs"] if r["id"] < run_id), None)
    # A sibling can still be running or cancelled after this phase published its result.
    if not prior or prior["head_sha"] != head:
        return None
    if now - datetime.fromisoformat(prior["created_at"].replace("Z", "+00:00")) > timedelta(hours=24):
        return None
    jobs = fetch(f"{root}/runs/{prior['id']}/attempts/{prior['run_attempt']}/jobs?per_page=100")
    for job in jobs["jobs"]:
        if (job["name"] != f"android-device-tests / android-device-tests ({phase})"
                or job["conclusion"] != "success" or job["run_attempt"] != prior["run_attempt"]):
            continue
        passed = {s["name"] for s in job["steps"] if s["conclusion"] == "success"}
        marker = f"Validated Android phase {key} with artifact "
        if "Run Android device tests" not in passed or not any(name.startswith(marker) for name in passed):
            continue
        report_name = f"android-device-test-reports-{phase}"
        artifacts = fetch(f"{root}/runs/{prior['id']}/artifacts?name={report_name}")
        for report in artifacts["artifacts"]:
            if (report["name"] == report_name and not report["expired"]
                    and f"{marker}{report['id']}" in passed):
                return job["html_url"]
    return None


def main():
    env = os.environ
    try:
        event = json.loads(Path(env["GITHUB_EVENT_PATH"]).read_text())
        key = fingerprint(event, env)
        with open(env["GITHUB_OUTPUT"], "a") as out:
            print(f"fingerprint={key}", file=out)
        if event["action"] not in ("labeled", "unlabeled", "ready_for_review") or env["GITHUB_RUN_ATTEMPT"] != "1":
            return
        url = previous_job(env["GITHUB_REPOSITORY"], event["pull_request"]["head"]["sha"],
                           int(env["GITHUB_RUN_ID"]), env["PHASE"], key, datetime.now(timezone.utc))
        if url:
            with open(env["GITHUB_STEP_SUMMARY"], "a") as summary:
                print(f"Reused the [successful {env['PHASE']} device test and report]({url}).", file=summary)
            with open(env["GITHUB_OUTPUT"], "a") as out:
                print("reuse=true", file=out)
    except (KeyError, OSError, ValueError, subprocess.SubprocessError) as error:
        print(f"Android evidence unavailable ({type(error).__name__}). Running device tests.")


if __name__ == "__main__":
    main()
