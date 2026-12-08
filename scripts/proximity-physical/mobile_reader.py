#!/usr/bin/env python3
"""Local Android synthetic holder to a separately installed VerifierSDK iPhone test host."""

import argparse
import hashlib
import json
import os
import shlex
import ssl
import subprocess
import tempfile
import time
import uuid
from contextlib import ExitStack
from datetime import datetime, timedelta, timezone
from pathlib import Path

from run import (Android, FIXTURE, PACKAGE, ROOT, SDK, PreconditionError, adb, android_device,
                 command, reject_ci, validate_event, wait_event)

APP = "id.walt.verifierdemo.native"


def issue_reader_chain(public_pem):
    """Issue a short-lived synthetic identity. Only the public reader key leaves the phone."""
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec

    key = serialization.load_pem_public_key(public_pem.encode("ascii"))
    if not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(key.curve, ec.SECP256R1):
        raise PreconditionError("Expected the disposable reader's P-256 public key")
    ca = ec.generate_private_key(ec.SECP256R1())
    now = datetime.now(timezone.utc)

    def name(label):
        return x509.Name([x509.NameAttribute(x509.NameOID.COUNTRY_NAME, "AT"),
                          x509.NameAttribute(x509.NameOID.COMMON_NAME, label)])

    issuer = name("Disposable reader test CA")

    def issue(subject, public, root):
        usage = x509.KeyUsage(digital_signature=not root, content_commitment=False, key_encipherment=False,
                              data_encipherment=False, key_agreement=False, key_cert_sign=root, crl_sign=root,
                              encipher_only=False, decipher_only=False)
        builder = (x509.CertificateBuilder().subject_name(subject).issuer_name(issuer).public_key(public)
                   .serial_number(x509.random_serial_number()).not_valid_before(now - timedelta(minutes=2))
                   .not_valid_after(now + timedelta(hours=1))
                   .add_extension(x509.BasicConstraints(root, 0 if root else None), critical=True)
                   .add_extension(usage, True)
                   .add_extension(x509.SubjectKeyIdentifier.from_public_key(public), False)
                   .add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(ca.public_key()), False))
        if not root:
            builder = builder.add_extension(x509.ExtendedKeyUsage([x509.ObjectIdentifier("1.0.18013.5.1.6")]), False)
        return builder.sign(ca, hashes.SHA256()).public_bytes(serialization.Encoding.PEM).decode("ascii")

    return issue(name("Disposable proximity reader"), key, False) + issue(issuer, ca.public_key(), True)


def launch_reader(phone, environment):
    with tempfile.TemporaryDirectory() as folder:
        launch = Path(folder) / "launch.json"
        command(["xcrun", "devicectl", "device", "process", "launch", "--device", phone,
                 "--terminate-existing", "--json-output", launch, APP], environment=environment)
        return int(json.loads(launch.read_text())["result"]["process"]["processIdentifier"])


def reader_environment(**values):
    clean = {key: value for key, value in os.environ.items() if not key.startswith("DEVICECTL_CHILD_WAL_READER_")}
    return clean | {"DEVICECTL_CHILD_WAL_READER_" + key: value for key, value in values.items()}


def terminate_reader(phone, pid):
    command(["xcrun", "devicectl", "device", "process", "terminate", "--device", phone, "--pid", str(pid)])


def provision_reader(phone):
    run_id = str(uuid.uuid4())
    pid = launch_reader(phone, reader_environment(RUN=run_id, EXPORT_KEY="1"))
    try:
        result = read_result(phone, run_id)
        if result.get("phase") != "keyReady":
            raise PreconditionError("The iPhone could not prepare its test reader identity")
        return issue_reader_chain(result["publicKey"])
    finally:
        terminate_reader(phone, pid)


def check_result(result, run_id, wrong_root):
    expected = dict(run=run_id, phase="completed", verdict="untrusted" if wrong_root else "verified",
                    matched=True, trusted=not wrong_root, authentication="DeviceSignature", failedCheck="", failure="")
    if any(result.get(key) != value for key, value in expected.items()):
        raise PreconditionError("Reader verdict, authentication, disclosure or issuer trust did not match")


def read_result(phone, run_id, *, snapshot=False):
    deadline = time.monotonic() + 45
    last = "no matching observation"
    with tempfile.TemporaryDirectory() as folder:
        while time.monotonic() < deadline:
            target = Path(folder) / str(uuid.uuid4())
            copied = command(["xcrun", "devicectl", "device", "copy", "from", "--device", phone,
                              "--domain-type", "appDataContainer", "--domain-identifier", APP,
                              "--source", "Documents/verification.json", "--destination", target], check=False)
            if not copied.returncode:
                result = json.loads(target.read_text())
                if result.get("run") == run_id:
                    last = result.get("phase")
                    if snapshot or last in {"completed", "failed", "cancelled", "invalidFixture", "configurationFailed",
                                             "keyReady", "keyUnavailable"}:
                        return result
            if snapshot:
                return {}
            time.sleep(0.5)
    raise PreconditionError(f"Timed out waiting for the reader ({last})")


def record_reader(report, result):
    # Never copy the full app container or an arbitrary diagnostic payload into the report.
    report.update({key: result[key] for key in ("phase", "verdict", "failedCheck", "failure",
                                               "trusted", "matched", "authentication") if key in result})


def install_holder(serial, apk, digest, nfc):
    # Reuse the exact test binary between taps. A reinstall can reset foreground HCE routing.
    paths = adb(serial, "shell", "pm", "path", PACKAGE, check=False).stdout.splitlines()
    installed = []
    if len(paths) == 1 and paths[0].startswith("package:/data/app/"):
        path = paths[0].removeprefix("package:")
        installed = adb(serial, "shell", "sha256sum", shlex.quote(path), check=False).stdout.split()
    if installed[:1] != [digest]:
        adb(serial, "install", "-r", "-g", apk, timeout=120)
    components = [("resolve-activity", "PhysicalActivity")]
    if nfc:
        components.append(("query-services", "PhysicalMdocService"))
    for query, name in components:
        component = f"{PACKAGE}/.{name}"
        resolved = adb(serial, "shell", "cmd", "package", query, "--brief", "-n", component)
        if component not in resolved.stdout.split():
            raise PreconditionError(f"Missing {name} in the installed physical test APK")


def run(args):
    reject_ci(os.environ)
    device = android_device(args.android)
    if not device.available or not device.physical or device.os_major < 30 or "ble" not in device.capabilities:
        raise PreconditionError("Select a connected physical Android BLE holder running API 30 or later")
    with tempfile.TemporaryDirectory() as folder:
        details = Path(folder) / "device.json"
        command(["xcrun", "devicectl", "device", "info", "details", "--device", args.iphone,
                 "--json-output", details])
        phone = json.loads(details.read_text())["result"]
    if not phone["hardwareProperties"]["productType"].startswith("iPhone"):
        raise PreconditionError("Select a physical iPhone reader")
    apk_dir = SDK / "build/outputs/apk/androidTest"
    metadata = json.loads((apk_dir / "output-metadata.json").read_text())
    if metadata["applicationId"] != PACKAGE or len(metadata["elements"]) != 1:
        raise PreconditionError("Build the isolated physical holder APK first")
    apk = apk_dir / metadata["elements"][0]["outputFile"]
    run_id = str(uuid.uuid4())
    output = ROOT / "build/reports/physical-reader" / run_id
    output.mkdir(parents=True, mode=0o700)
    holder = Android(args.android, run_id, "holder")
    nfc = args.engagement != "qr"
    if nfc and "nfc-host" not in device.capabilities:
        raise PreconditionError("NFC engagement requires an HCE-capable holder")
    configuration = (args.engagement if nfc else "ble-gatt") + "-" + args.holder_role
    options = dict(physicalOptIn=args.opt_in, selectedDeviceId=args.android, controllerIsLocal="true",
                   runId=run_id, configuration=configuration, fixture=FIXTURE, readerProduct="VerifierSDK",
                   annotation="id.walt.mobile.test.PhysicalDeviceTest")
    options["class"] = "id.walt.proximity.physical.MobileReaderHolderPhysicalTest"
    invocation = ["am", "instrument", "-w", "-r"]
    for key, value in options.items():
        invocation.extend(["-e", key, value])
    invocation.append(PACKAGE + "/androidx.test.runner.AndroidJUnitRunner")
    report = dict(status="failed", started=datetime.now(timezone.utc).isoformat(),
                  androidModel=adb(args.android, "shell", "getprop", "ro.product.model").stdout.strip(),
                  readerModel=phone["hardwareProperties"]["productType"],
                  readerOS=phone["deviceProperties"]["osVersionNumber"],
                  holderRole=args.holder_role, retrieval="GATT", engagement=args.engagement if nfc else "injected holder QR",
                  wrongRoot=args.wrong_root, androidApi=device.os_major, apkSha256=hashlib.sha256(apk.read_bytes()).hexdigest(),
                  source=command(["git", "rev-parse", "HEAD"]).stdout.strip(),
                  dirty=bool(command(["git", "status", "--porcelain"]).stdout.strip()))
    install_holder(args.android, apk, report["apkSha256"], nfc)
    chain = provision_reader(args.iphone) if args.signed else None
    pid = None
    log = output / "instrumentation.log"
    with log.open("w") as stream:
        worker = subprocess.Popen(["adb", "-s", args.android, "shell", shlex.join(invocation)],
                                  stdout=stream, stderr=subprocess.STDOUT)
        try:
            def observe(name):
                event = wait_event(holder, name, [worker])
                validate_event(event, name, configuration)
                report["lastHolderEvent"] = name
                return event

            observe("holder-started")
            ready = observe("holder-ready-1")
            root = bytes.fromhex(ready["wrongRoot" if args.wrong_root else "root"])
            environment = reader_environment(ENGAGEMENT="nfc" if nfc else "qr", ROOT=ssl.DER_cert_to_PEM_cert(root),
                                             QR=ready["qr"], RUN=run_id,
                                             ROLE="central" if args.holder_role == "peripheral" else "peripheral")
            if chain:
                environment["DEVICECTL_CHILD_WAL_READER_CHAIN"] = chain
            pid = launch_reader(args.iphone, environment)
            if nfc:
                print("Tap only while the iPhone reader sheet is visible. Separate the phones when it closes.", flush=True)
            review = observe("holder-review-1")
            report["readerAuthentication"] = review.get("readerAuthentication")
            if report["readerAuthentication"] != ("ValidButUntrusted" if chain else "Absent"):
                raise PreconditionError("Holder observed unexpected reader authentication")
            report["observedTransport"] = review["transport"]
            report["observedEngagement"] = review["engagement"]
            holder.send("approve-1", {})
            observe("holder-completed-1")
            result = read_result(args.iphone, run_id)
            record_reader(report, result)
            check_result(result, run_id, args.wrong_root)
            if worker.wait(timeout=30) or "OK (1 test)" not in log.read_text():
                raise PreconditionError("Holder instrumentation did not pass exactly one test")
            report["status"] = "passed"
        finally:
            try:
                with ExitStack() as cleanup:
                    cleanup.callback(holder.cleanup)
                    if pid is not None:
                        cleanup.callback(terminate_reader, args.iphone, pid)
                        if "phase" not in report:
                            record_reader(report, read_result(args.iphone, run_id, snapshot=True))
            except Exception:
                report["status"] = "failed"
                raise
            finally:
                (output / "result.json").write_text(json.dumps(report, indent=2) + "\n")
                print(output / "result.json")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--opt-in", choices=["physical-local"], required=True)
    parser.add_argument("--android", required=True)
    parser.add_argument("--iphone", required=True)
    parser.add_argument("--holder-role", choices=["central", "peripheral"], required=True)
    parser.add_argument("--engagement", choices=["qr", "nfc-static", "nfc-negotiated"], default="qr")
    parser.add_argument("--wrong-root", action="store_true")
    parser.add_argument("--signed", action="store_true", help="Use the iPhone signing key and a disposable test CA")
    run(parser.parse_args())
