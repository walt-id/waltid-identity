"""Hardware-independent acceptance checks for the two-device driver."""

import unittest
from importlib.util import find_spec
from subprocess import CompletedProcess
from unittest.mock import patch

from mobile_reader import PACKAGE, PreconditionError, check_result, install_holder, issue_reader_chain


class MobileReaderOracleTests(unittest.TestCase):
    @unittest.skipUnless(find_spec("cryptography"), "Optional signed-reader fixture requires cryptography")
    def test_disposable_ca_binds_the_device_key_and_rejects_other_curves(self):
        from cryptography import x509
        from cryptography.hazmat.primitives import serialization
        from cryptography.hazmat.primitives.asymmetric import ec

        def pem(key):
            return key.public_bytes(serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo).decode()

        public = ec.generate_private_key(ec.SECP256R1()).public_key()
        # The hardware-free CI runner also exercises older cryptography versions.
        marker = b"-----BEGIN CERTIFICATE-----"
        blocks = issue_reader_chain(pem(public)).encode().split(marker)
        leaf, root = (x509.load_pem_x509_certificate(marker + block) for block in blocks[1:])
        self.assertEqual(leaf.issuer, root.subject)
        root.public_key().verify(leaf.signature, leaf.tbs_certificate_bytes, ec.ECDSA(leaf.signature_hash_algorithm))
        self.assertEqual(public.public_numbers(), leaf.public_key().public_numbers())
        self.assertFalse(leaf.extensions.get_extension_for_class(x509.BasicConstraints).value.ca)
        with self.assertRaises(PreconditionError):
            issue_reader_chain(pem(ec.generate_private_key(ec.SECP384R1()).public_key()))

    @patch("mobile_reader.adb")
    def test_installed_apk_must_resolve_the_selected_host_components(self, adb):
        def response(*args, **kwargs):
            output = {
                "path": "package:/data/app/test/base.apk",
                "sha256sum": "same  /data/app/test/base.apk",
                "resolve-activity": f"{PACKAGE}/.PhysicalActivity",
                "query-services": "No services found",
            }
            return CompletedProcess(args, 0, next(value for key, value in output.items() if key in args))

        adb.side_effect = response
        install_holder("device", "fixture.apk", "same", False)
        with self.assertRaisesRegex(PreconditionError, "PhysicalMdocService"):
            install_holder("device", "fixture.apk", "same", True)

    def test_stale_or_partial_results_never_qualify(self):
        valid = dict(run="fresh", phase="completed", verdict="verified", matched=True, trusted=True,
                     authentication="DeviceSignature", failedCheck="", failure="")
        check_result(valid, "fresh", False)
        for change in (dict(run="old"), dict(matched=False), dict(trusted=False), dict(phase="failed"),
                       dict(authentication=""), dict(failedCheck="issuer_digests")):
            with self.subTest(change=change), self.assertRaises(PreconditionError):
                check_result(valid | change, "fresh", False)
        with self.assertRaises(PreconditionError):
            check_result(valid, "fresh", True)
        check_result(valid | dict(trusted=False, verdict="untrusted"), "fresh", True)
