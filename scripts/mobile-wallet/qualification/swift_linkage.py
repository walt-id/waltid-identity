"""Check which binary supplies WalletCore to the demo app and its extension."""
import json
from pathlib import Path
import plistlib
import subprocess
import sys


def check_linkage(app):
    extension = app / "Extensions/IdentityDocumentProvider.appex/IdentityDocumentProvider"
    facade = app / "Frameworks/WalletSDK.framework/WalletSDK"
    minimums = {}
    for product, minimum in ((app, "18.5"), (facade.parent, "18.5"), (extension.parent, "26.0")):
        actual = plistlib.loads((product / "Info.plist").read_bytes())["MinimumOSVersion"]
        if actual != minimum:
            raise ValueError(f"{product.name} minimum iOS version changed from {minimum} to {actual}")
        minimums[product.name] = actual
    consumers = [app / "iosApp", extension,
                 app / "Frameworks/WalletSDKShared.framework/WalletSDKShared",
                 app / "Frameworks/WalletSDKKeychainRecovery.framework/WalletSDKKeychainRecovery"]
    for consumer in consumers:
        linked = subprocess.check_output(["xcrun", "otool", "-L", consumer], text=True)
        if "@rpath/WalletSDK.framework/WalletSDK " not in linked:
            raise ValueError(f"{consumer.name} must link the shared WalletSDK framework")

    # Xcode can embed an empty WalletCore.framework alongside the linked facade.
    # Inspect defined classes, since filenames alone cannot identify duplicate runtimes.
    owners = []
    binaries = [app / "iosApp", extension]
    binaries.extend(path / path.stem for path in app.rglob("*.framework") if path.is_dir())
    for binary in binaries:
        symbols = subprocess.check_output(["xcrun", "nm", "-jpU", "--no-demangle", binary])
        if any(symbol.startswith(b"_OBJC_CLASS_$_WalletCore") for symbol in symbols.splitlines()):
            owners.append(binary)
    if owners != [facade]:
        raise ValueError(f"Expected WalletCore classes only in the shared facade, found {owners}")
    return dict(walletCoreOwner=str(facade.relative_to(app)), consumers=[path.name for path in consumers],
                minimums=minimums)


if __name__ == "__main__":
    print(json.dumps(check_linkage(Path(sys.argv[1])), indent=2))
