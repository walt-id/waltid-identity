"""Inspect or distribute an existing iOS demo build without uploading a new binary."""

import json
import os
import re
import time
from dataclasses import dataclass
from http.client import HTTPSConnection
from urllib.parse import urlencode

BUNDLES = {
    "compose": "id.walt.wallet.compose",
    "native": "id.walt.wallet.native",
    "verifier-compose": "id.walt.verifierdemo.compose",
    "verifier-native": "id.walt.verifierdemo.native",
}
PENDING = {"WAITING_FOR_BETA_REVIEW", "IN_BETA_REVIEW"}
APPROVED = {"BETA_APPROVED", "READY_FOR_BETA_TESTING"}
SUBMIT = "READY_FOR_BETA_SUBMISSION"
TESTING = "IN_BETA_TESTING"


@dataclass(frozen=True)
class Build:
    id: str
    detail_id: str
    state: str
    assigned: bool
    notify: bool
    other_testers: bool


def api(method, path, *, params=None, data=None):
    import jwt

    now = int(time.time())
    token = jwt.encode(
        {"iss": os.environ["APP_STORE_CONNECT_ISSUER_ID"], "iat": now, "exp": now + 300,
         "aud": "appstoreconnect-v1"},
        os.environ["APP_STORE_CONNECT_PRIVATE_KEY"], algorithm="ES256",
        headers={"kid": os.environ["APP_STORE_CONNECT_KEY_ID"]},
    )
    connection = HTTPSConnection("api.appstoreconnect.apple.com", timeout=30)
    try:
        url = "/v1/" + path + ("?" + urlencode(params) if params else "")
        body = json.dumps({"data": data}) if data else None
        connection.request(method, url, body, {"Authorization": f"Bearer {token}", "Content-Type": "application/json"})
        response = connection.getresponse()
        raw = response.read()
        if not 200 <= response.status < 300:
            raise RuntimeError(f"Apple returned HTTP {response.status} for {method} {path.split('/')[0]}. "
                               "Check API permissions, beta metadata and pending reviews in App Store Connect.")
        return json.loads(raw) if raw else {}
    finally:
        connection.close()


def one(items, label):
    if len(items) != 1:
        raise RuntimeError(f"Expected exactly one {label}, found {len(items)}.")
    return items[0]


def find_target(bundle, link):
    app = one(api("GET", "apps", params={"filter[bundleId]": bundle})["data"], "app")
    if app["attributes"]["bundleId"] != bundle:
        raise RuntimeError("Apple returned a different app.")
    response = api("GET", "betaGroups", params={"filter[app]": app["id"], "filter[publicLink]": link})
    group = one(response["data"], "public group for this app")
    attrs = group["attributes"]
    if (attrs.get("publicLink") != link or attrs.get("isInternalGroup") is not False
            or not attrs.get("publicLinkEnabled")):
        raise RuntimeError("The configured link must belong to an enabled external group for this app.")
    return app["id"], group["id"]


def read_build(app_id, version, number, group):
    response = api("GET", "builds", params={
        "filter[app]": app_id, "filter[preReleaseVersion.platform]": "IOS",
        "filter[preReleaseVersion.version]": version, "filter[version]": number,
        "include": "preReleaseVersion,buildBetaDetail,betaGroups,individualTesters",
        "limit[betaGroups]": 50, "fields[betaGroups]": "isInternalGroup",
        "limit[individualTesters]": 1, "fields[betaTesters]": "state",
    })
    if not response["data"]:
        return None
    build = one(response["data"], f"iOS build {version} ({number})")
    attrs = build["attributes"]
    if attrs["processingState"] == "PROCESSING":
        return None
    if (attrs["expired"] or attrs.get("buildAudienceType") != "APP_STORE_ELIGIBLE"
            or attrs["processingState"] != "VALID"):
        raise RuntimeError("Build must be processed, unexpired and eligible for external testing.")
    included = response["included"]
    release = one([row for row in included if row["type"] == "preReleaseVersions"], "release")["attributes"]
    if (release["platform"], release["version"], attrs["version"]) != ("IOS", version, number):
        raise RuntimeError("Apple returned a different version or build.")
    detail = one([row for row in included if row["type"] == "buildBetaDetails"], "beta detail")
    state = detail["attributes"]["externalBuildState"]
    if state == "PROCESSING":
        return None
    if not re.fullmatch("[A-Z_]+", state):
        raise RuntimeError("Unexpected external build state.")

    # Auto-notify affects the whole build. Allow Apple's internal groups only
    # alongside the selected external group, without fetching tester identities.
    relationships = build["relationships"]
    for name in ("betaGroups", "individualTesters"):
        relation = relationships[name]
        if relation.get("meta", {}).get("paging", {}).get("total", 0) > len(relation["data"]):
            raise RuntimeError("Apple returned incomplete tester information.")
    assigned = {g["id"] for g in relationships["betaGroups"]["data"]}
    internal = {g["id"] for g in included if g["type"] == "betaGroups"
                and g["attributes"].get("isInternalGroup") is True}
    others = bool(assigned - internal - {group} or relationships["individualTesters"]["data"])
    return Build(build["id"], detail["id"], state, group in assigned,
                 detail["attributes"].get("autoNotifyEnabled") is True, others)


def report(message):
    print(message, flush=True)
    if path := os.getenv("GITHUB_STEP_SUMMARY"):
        with open(path, "a", encoding="utf-8") as summary:
            print(message, file=summary)


def link_variable(app):
    return f"TESTFLIGHT_{app.upper().replace('-', '_')}_PUBLIC_LINK"


def distribute(app_name, version, number, link, apply):
    if not re.fullmatch(r"[0-9]+([.][0-9]+){1,2}", version) or not re.fullmatch(r"[0-9]+([.][0-9]+){0,2}", number):
        raise ValueError("Specify an exact X.Y or X.Y.Z version and one to three numeric build components.")
    if not re.fullmatch(r"https://testflight\.apple\.com/join/[a-zA-Z0-9]+", link):
        raise ValueError(f"Configure {link_variable(app_name)} with the app's TestFlight invitation URL.")
    app, group = find_target(BUNDLES[app_name], link)
    label = f"{app_name} {version} ({number})"

    def inspect():
        return read_build(app, version, number, group)

    # Fastlane can return as soon as the build appears, before processing finishes.
    build = inspect()
    if build is None and apply:
        for _ in range(10):
            time.sleep(30)
            build = inspect()
            if build is not None:
                break
    if build is None:
        raise RuntimeError(f"{label}: build missing or still processing. Check Apple and retry this build later.")
    report(f"{label}: {build.state}, public group assigned={build.assigned}, "
           f"auto-notify={build.notify}, other external testers or groups={build.other_testers}")
    if not apply or (build.state == TESTING and build.assigned):
        return

    def check_target(current):
        if current.state not in PENDING | APPROVED | {SUBMIT, TESTING}:
            raise RuntimeError(f"Resolve {current.state} in App Store Connect before distribution.")
        if current.other_testers:
            raise RuntimeError("Other external groups or individual testers are assigned. Distribute manually.")

    def confirm(previous, visible=None):
        # Apple can lag a successful write. Retry only reads, never the write.
        for delay in (0, 2, 5, 10, 20):
            if delay:
                time.sleep(delay)
            current = inspect()
            if current is None:
                continue
            if (current.id, current.detail_id) != (previous.id, previous.detail_id):
                raise RuntimeError("Build changed during distribution.")
            check_target(current)
            if previous.state != SUBMIT and current.state == SUBMIT:
                raise RuntimeError("Review state changed unexpectedly. Check Apple before retrying.")
            if current.assigned and (visible is None or visible(current)):
                return current
        raise RuntimeError("Could not confirm group, auto-notify or submission. Check the build before retrying.")

    check_target(build)
    if not build.assigned:
        api("POST", f"builds/{build.id}/relationships/betaGroups", data=[{"type": "betaGroups", "id": group}])
        build = confirm(build)
    if build.state in PENDING | {SUBMIT} and not build.notify:
        api("PATCH", f"buildBetaDetails/{build.detail_id}", data={
            "type": "buildBetaDetails", "id": build.detail_id, "attributes": {"autoNotifyEnabled": True},
        })
        build = confirm(build, lambda current: current.notify or current.state in APPROVED | {TESTING})
    if build.state == SUBMIT:
        api("POST", "betaAppReviewSubmissions", data={
            "type": "betaAppReviewSubmissions",
            "relationships": {"build": {"data": {"type": "builds", "id": build.id}}},
        })
        build = confirm(build, lambda current: current.state != SUBMIT)

    state = build.state
    if state in PENDING:
        report(f"{label}: {state}. Apple review pending. External access is not confirmed.")
    elif state == TESTING:
        report(f"{label}: external testing active with the configured group.")
    elif state in APPROVED:
        raise RuntimeError(f"{label}: {state}. Confirm Start Testing in App Store Connect before announcing availability.")


if __name__ == "__main__":
    app_name = os.environ["APP"]
    distribute(app_name, os.environ["APP_VERSION"], os.environ["BUILD_NUMBER"],
               os.getenv(link_variable(app_name), ""), os.environ.get("DISTRIBUTE") == "true")
