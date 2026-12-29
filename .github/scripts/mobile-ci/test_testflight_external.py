"""Exercise the external distribution boundary without signing, uploading or notifying testers."""

import os
from pathlib import Path
import unittest
from unittest.mock import Mock, call, patch

import testflight_external as tf


LINK = "https://testflight.apple.com/join/Example1"


def response(state, *, assigned=True, notify=True, **overrides):
    attrs = dict(version="9", expired=False, processingState="VALID", buildAudienceType="APP_STORE_ELIGIBLE")
    attrs.update(overrides)
    groups = [{"type": "betaGroups", "id": "group"}] if assigned else []
    return {
        "data": [{"id": "build", "attributes": attrs, "relationships": {
            "betaGroups": {"data": groups}, "individualTesters": {"data": []},
        }}],
        "included": [
            {"type": "preReleaseVersions", "attributes": {"platform": "IOS", "version": "1.3.3"}},
            {"type": "buildBetaDetails", "id": "detail", "attributes": {
                "externalBuildState": state, "autoNotifyEnabled": notify,
            }},
        ],
    }


class TestExternalDistribution(unittest.TestCase):
    def setUp(self):
        self.group = {"publicLink": LINK, "publicLinkEnabled": True, "isInternalGroup": False}
        self.app = {"bundleId": "id.walt.wallet.compose"}
        self.targets = [{"data": [{"id": "app", "attributes": self.app}]},
                        {"data": [{"id": "group", "attributes": self.group}]}]
        self.api = self.patch("api")
        self.report = self.patch("report")
        self.sleep = self.patch("time.sleep")

    def patch(self, attr):
        mock = patch("testflight_external." + attr)
        self.addCleanup(mock.stop)
        return mock.start()

    def run_flow(self, *responses, apply=True, app="compose", number="9"):
        self.api.reset_mock()
        reads = iter(self.targets + list(responses))
        self.api.side_effect = lambda method, *args, **kwargs: next(reads) if method == "GET" else {}
        tf.distribute(app, "1.3.3", number, LINK, apply)

    def writes(self):
        return [c for c in self.api.call_args_list if c.args[0] != "GET"]

    def test_inspection_selects_the_exact_ios_build_and_has_no_side_effects(self):
        self.run_flow(response("READY_FOR_BETA_SUBMISSION", assigned=False), apply=False)
        app, group, builds = self.api.call_args_list
        self.assertEqual(app.kwargs["params"], {"filter[bundleId]": "id.walt.wallet.compose"})
        self.assertEqual(group.kwargs["params"], {"filter[app]": "app", "filter[publicLink]": LINK})
        params = builds.kwargs["params"]
        self.assertEqual([params[k] for k in ("filter[app]", "filter[preReleaseVersion.platform]",
                                             "filter[preReleaseVersion.version]", "filter[version]")],
                         ["app", "IOS", "1.3.3", "9"])
        self.assertFalse(self.writes())

    def test_verifier_targets_use_their_own_link_bundle_and_dotted_build(self):
        for app, bundle, variable in (
            ("verifier-compose", "id.walt.verifierdemo.compose", "TESTFLIGHT_VERIFIER_COMPOSE_PUBLIC_LINK"),
            ("verifier-native", "id.walt.verifierdemo.native", "TESTFLIGHT_VERIFIER_NATIVE_PUBLIC_LINK"),
        ):
            with self.subTest(app=app), patch.dict(self.app, bundleId=bundle):
                self.assertEqual(tf.link_variable(app), variable)
                self.run_flow(response(tf.SUBMIT, version="34.16.57"),
                              response("WAITING_FOR_BETA_REVIEW", version="34.16.57"), app=app, number="34.16.57")
                lookup, _, build = self.api.call_args_list[:3]
                self.assertEqual(lookup.kwargs["params"]["filter[bundleId]"], bundle)
                self.assertEqual(build.kwargs["params"]["filter[version]"], "34.16.57")
                self.assertEqual([c.args[1] for c in self.writes()], ["betaAppReviewSubmissions"])

    def test_submit_once_after_confirming_assignment_and_auto_notify(self):
        initial = response("READY_FOR_BETA_SUBMISSION", assigned=False, notify=False)
        ready = response("READY_FOR_BETA_SUBMISSION")
        assigned = response("READY_FOR_BETA_SUBMISSION", notify=False)
        self.run_flow(initial, initial, assigned, assigned, ready, ready, response("WAITING_FOR_BETA_REVIEW"))
        self.assertEqual(self.writes(), [
            call("POST", "builds/build/relationships/betaGroups", data=[{"type": "betaGroups", "id": "group"}]),
            call("PATCH", "buildBetaDetails/detail", data={
                "type": "buildBetaDetails", "id": "detail", "attributes": {"autoNotifyEnabled": True}}),
            call("POST", "betaAppReviewSubmissions", data={"type": "betaAppReviewSubmissions",
                 "relationships": {"build": {"data": {"type": "builds", "id": "build"}}}}),
        ])
        self.assertIn("pending", self.report.call_args.args[0])

    def test_assignment_that_starts_review_is_not_submitted_again(self):
        self.run_flow(response("READY_FOR_BETA_SUBMISSION", assigned=False), response("IN_BETA_REVIEW"))
        self.assertEqual([c.args[1] for c in self.writes()], ["builds/build/relationships/betaGroups"])

    def test_active_build_is_a_no_op_and_approved_build_is_not_renotified(self):
        self.run_flow(response("IN_BETA_TESTING"))
        self.assertFalse(self.writes())
        approved = response("BETA_APPROVED")
        with self.assertRaisesRegex(RuntimeError, "Start Testing"):
            self.run_flow(approved)
        self.assertFalse(self.writes())

    def test_recover_approved_build_by_assigning_missing_group_only(self):
        self.run_flow(response("BETA_APPROVED", assigned=False), response("IN_BETA_TESTING"))
        self.assertEqual([c.args[1] for c in self.writes()], ["builds/build/relationships/betaGroups"])
        self.assertIn("testing active", self.report.call_args.args[0])

    def test_no_submission_when_group_assignment_is_not_visible(self):
        missing = response("READY_FOR_BETA_SUBMISSION", assigned=False)
        with self.assertRaisesRegex(RuntimeError, "Could not confirm"):
            self.run_flow(missing, *([missing] * 5))
        self.assertEqual([c.args[1] for c in self.writes()], ["builds/build/relationships/betaGroups"])

    def test_unsafe_or_mismatched_build_blocks_all_writes(self):
        for build in [response("BETA_REJECTED"), response("MISSING_EXPORT_COMPLIANCE"),
                      response("READY_FOR_BETA_SUBMISSION", expired=True),
                      response("READY_FOR_BETA_SUBMISSION", buildAudienceType="INTERNAL_ONLY"),
                      response("READY_FOR_BETA_SUBMISSION", version="10"),
                      response("READY_FOR_BETA_SUBMISSION", processingState="INVALID"),
                      {"data": [{}, {}]}]:
            with self.subTest(build=build):
                with self.assertRaises(RuntimeError):
                    self.run_flow(build)
                self.assertFalse(self.writes())

    def test_wrong_group_does_not_reach_build_mutation(self):
        for change in [dict(isInternalGroup=True), dict(publicLinkEnabled=False), dict(publicLink=LINK + "X")]:
            with self.subTest(change=change), patch.dict(self.group, change):
                with self.assertRaisesRegex(RuntimeError, "external group"):
                    self.run_flow()
                self.assertFalse(self.writes())

    def test_waits_for_a_new_upload_without_choosing_another_build(self):
        self.run_flow({"data": []}, {"data": [{"attributes": {"processingState": "PROCESSING"}}]},
                      response("PROCESSING"), response(tf.SUBMIT), response("IN_BETA_REVIEW"))
        self.assertEqual(self.sleep.call_args_list, [call(30)] * 3)
        self.assertEqual([c.args[1] for c in self.writes()], ["betaAppReviewSubmissions"])

    def test_missing_build_does_not_wait_in_inspection_and_times_out_in_distribution(self):
        with self.assertRaisesRegex(RuntimeError, "still processing"):
            self.run_flow({"data": []}, apply=False)
        self.sleep.assert_not_called()
        with self.assertRaisesRegex(RuntimeError, "still processing"):
            self.run_flow(*([{"data": []}] * 11))
        self.assertEqual(self.sleep.call_count, 10)
        self.assertFalse(self.writes())

    def test_unrelated_audiences_block_both_assignment_and_build_wide_effects(self):
        for relation in ("individualTesters", "betaGroups"):
            with self.subTest(relation=relation):
                build = response(tf.SUBMIT, assigned=False, notify=False)
                build["data"][0]["relationships"][relation]["data"].append({"id": "other"})
                with self.assertRaisesRegex(RuntimeError, "Other external"):
                    self.run_flow(build)
                self.assertFalse(self.writes())

    def test_internal_groups_are_allowed_but_truncated_membership_is_unsafe(self):
        build = response(tf.SUBMIT)
        groups = build["data"][0]["relationships"]["betaGroups"]
        groups["data"].append({"id": "staff"})
        build["included"].append({"type": "betaGroups", "id": "staff", "attributes": {"isInternalGroup": True}})
        self.run_flow(build, response("IN_BETA_REVIEW"))
        self.assertEqual([c.args[1] for c in self.writes()], ["betaAppReviewSubmissions"])
        groups["meta"] = {"paging": {"total": 3}}
        with self.assertRaisesRegex(RuntimeError, "incomplete"):
            self.run_flow(build)
        self.assertFalse(self.writes())

    def test_build_or_audience_change_after_assignment_blocks_auto_notify(self):
        changed = response(tf.SUBMIT, notify=False)
        changed["data"][0]["id"] = "different"
        extra = response(tf.SUBMIT, notify=False)
        extra["data"][0]["relationships"]["individualTesters"]["data"].append({"id": "other"})
        for updated in (changed, extra):
            with self.subTest(updated=updated), self.assertRaises(RuntimeError):
                self.run_flow(response(tf.SUBMIT, assigned=False, notify=False), updated)
            self.assertEqual([c.args[1] for c in self.writes()], ["builds/build/relationships/betaGroups"])

    def test_no_submission_if_auto_notify_cannot_be_confirmed(self):
        with self.assertRaisesRegex(RuntimeError, "Could not confirm"):
            self.run_flow(*([response(tf.SUBMIT, notify=False)] * 6))
        self.assertEqual([c.args[1] for c in self.writes()], ["buildBetaDetails/detail"])

    def test_pending_review_is_never_resubmitted_even_if_readback_regresses(self):
        pending = response("IN_BETA_REVIEW", notify=False)
        with self.assertRaisesRegex(RuntimeError, "state changed"):
            self.run_flow(pending, response(tf.SUBMIT))
        self.assertEqual([c.args[1] for c in self.writes()], ["buildBetaDetails/detail"])
        self.run_flow(response("IN_BETA_REVIEW"))
        self.assertFalse(self.writes())

    def test_bad_inputs_and_wrong_app_fail_before_group_lookup(self):
        for version, number, link in [("latest", "9", LINK), ("1.3.3", "9,10", LINK), ("1.3.3", "9", LINK + "?x"),
                                      ("1.3.3", "1..2", LINK), ("1.3.3", "1.2.3.4", LINK)]:
            with self.assertRaises(ValueError):
                tf.distribute("compose", version, number, link, True)
        self.api.assert_not_called()
        with patch.dict(self.app, bundleId="id.walt.wallet.native"), self.assertRaisesRegex(RuntimeError, "different app"):
            self.run_flow()
        self.assertEqual(self.api.call_count, 1)


class TestAppleTransport(unittest.TestCase):
    def test_rejections_and_redirects_never_replay_the_write_or_expose_response_details(self):
        credentials = dict(APP_STORE_CONNECT_ISSUER_ID="issuer", APP_STORE_CONNECT_KEY_ID="key",
                           APP_STORE_CONNECT_PRIVATE_KEY="test-key")
        with patch.dict(os.environ, credentials), patch.dict("sys.modules", jwt=Mock()), \
                patch.object(tf, "HTTPSConnection") as connect:
            for status in (307, 403, 429):
                connect.reset_mock()
                http = connect.return_value
                http.getresponse.return_value.status = status
                http.getresponse.return_value.read.return_value = b"private response"
                with self.assertRaisesRegex(RuntimeError, f"HTTP {status}") as error:
                    tf.api("POST", "betaAppReviewSubmissions", data={"type": "betaAppReviewSubmissions"})
                self.assertNotIn("private response", str(error.exception))
                connect.assert_called_once_with("api.appstoreconnect.apple.com", timeout=30)
                http.request.assert_called_once()
                http.close.assert_called_once()


class TestExternalWorkflow(unittest.TestCase):
    workflows = Path(__file__).resolve().parents[2] / "workflows"

    def test_release_distributes_only_after_opted_in_uploads_with_matching_build(self):
        promote = (self.workflows / "promote.yml").read_text()
        upload, external = promote.split("  testflight:\n")[1].split("  testflight-external:\n")
        external = external.split("  enterprise-release:\n")[0]
        self.assertIn("app: all", upload)
        self.assertNotIn("version_code:", upload)
        self.assertIn("needs.testflight.result == 'success' && vars.TESTFLIGHT_AUTO_DISTRIBUTE == 'true'", external)
        self.assertIn("distribute: true", external)
        uploader = (self.workflows / "distribute-ios-testflight.yml").read_text()
        self.assertIn("include: ${{ fromJSON(needs.prepare.outputs.targets) }}", uploader)
        self.assertIn("value: ${{ jobs.prepare.outputs.targets }}", uploader)
        self.assertIn("VERSION_NAME: ${{ matrix.version }}", uploader)
        self.assertIn("VERSION_CODE: ${{ matrix.build }}", uploader)
        self.assertIn("include: ${{ fromJSON(needs.testflight.outputs.targets) }}", external)
        for key in ("app", "version", "build"):
            self.assertIn(key + ": ${{ matrix." + key + " }}", external)
        self.assertNotIn("testflight-external", uploader)

    def test_manual_dispatch_defaults_to_read_only_and_rejects_unknown_apps(self):
        workflow = (self.workflows / "testflight-external.yml").read_text()
        manual = workflow.split("  workflow_call:")[0]
        self.assertIn("default: false", manual.split("      distribute:")[1])
        self.assertIn("DISTRIBUTE: ${{ inputs.distribute }}", workflow)
        self.assertIn("""inputs.app == 'both' && '["compose","native"]'""", workflow)
        self.assertIn("""inputs.app == 'verifier' && '["verifier-compose","verifier-native"]'""", workflow)
        for app in tf.BUNDLES:
            variable = tf.link_variable(app)
            self.assertIn(variable + ": ${{ vars." + variable + " }}", workflow)
            self.assertIn(f"""inputs.app == '{app}' && '["{app}"]'""", workflow)
        self.assertIn("|| '[]') }}", workflow)
