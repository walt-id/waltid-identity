from pathlib import Path
import platform
import plistlib
import shutil
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[3]
CHECKER = ROOT / "waltid-libraries/protocols/waltid-wallet-sdk-ios/scripts/check-shared-runtime.py"
WALLET_CORE_CLASS = """
#import <Foundation/Foundation.h>
@interface WalletCoreBase : NSObject
@end
@implementation WalletCoreBase
@end
"""


def create_bundle(bundle, name):
    bundle.mkdir(parents=True)
    (bundle / "Info.plist").write_bytes(plistlib.dumps({"CFBundleExecutable": name}))
    return bundle / name


def compile_image(executable, source, *flags):
    subprocess.run(
        [
            "xcrun", "--sdk", "iphonesimulator", "clang",
            "-target", f"{platform.machine()}-apple-ios17.0-simulator",
            "-o", str(executable), *flags, "-x", "objective-c", "-",
        ],
        input=source, text=True, check=True,
    )


@unittest.skipUnless(sys.platform == "darwin", "requires Xcode's iOS Simulator SDK")
class SharedRuntimeTest(unittest.TestCase):
    def test_rejects_second_wallet_core_in_an_extension_helper(self):
        with tempfile.TemporaryDirectory() as directory:
            app = Path(directory) / "Wallet.app"
            extension = app / "Extensions" / "Provider.appex"
            host = create_bundle(app, "Wallet")
            provider = create_bundle(extension, "Provider")
            wallet = create_bundle(app / "Frameworks" / "WalletSDK.framework", "WalletSDK")
            helper = create_bundle(
                extension / "Frameworks" / "ProviderSupport.framework", "ProviderSupport",
            )

            compile_image(
                wallet, WALLET_CORE_CLASS + "int wallet(void) { return 0; }",
                "-dynamiclib", "-framework", "Foundation",
                "-Wl,-install_name,@rpath/WalletSDK.framework/WalletSDK",
            )
            package_frameworks = app.parent / "PackageFrameworks"
            build_copy = package_frameworks / wallet.relative_to(app / "Frameworks")
            build_copy.parent.mkdir(parents=True)
            shutil.copyfile(wallet, build_copy)
            helper_source = "int support(void) { return 0; }"
            helper_flags = (
                "-dynamiclib", "-Wl,-install_name,@rpath/ProviderSupport.framework/ProviderSupport",
            )
            compile_image(helper, helper_source, *helper_flags)
            compile_image(
                host, "int wallet(void); int main(void) { return wallet(); }",
                str(wallet), "-rpath", str(package_frameworks), "-Wl,-rpath,@executable_path/Frameworks",
            )
            compile_image(
                provider, "int wallet(void), support(void); int main(void) { return wallet() + support(); }",
                str(wallet), str(helper), "-rpath", str(package_frameworks), "-Wl,-rpath,@executable_path/Frameworks",
                "-Wl,-rpath,@executable_path/../../Frameworks",
            )

            command = [sys.executable, str(CHECKER), str(app), str(extension)]
            shared = subprocess.run(command, capture_output=True, text=True)
            self.assertEqual(0, shared.returncode, shared.stderr)
            self.assertIn("load WalletSDK.framework/WalletSDK", shared.stdout)

            compile_image(helper, WALLET_CORE_CLASS + helper_source, *helper_flags, "-framework", "Foundation")
            duplicate = subprocess.run(command, capture_output=True, text=True)
            self.assertEqual(1, duplicate.returncode, duplicate.stdout + duplicate.stderr)
            self.assertIn("Expected one image defining WalletCore", duplicate.stderr)
            for image in (wallet, helper):
                self.assertIn(str(image.relative_to(app)), duplicate.stderr)
