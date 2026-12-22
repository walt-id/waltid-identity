# Sourced by both reference checks so they inspect the same release product.
cd "$(dirname "${BASH_SOURCE[0]}")/.." || return 1
output="$PWD/build/public-api"
derived="$output/DerivedData"
products="$derived/Build/Products/Release-iphoneos"
mkdir -p "$output"

# The static and dynamic products for each adapter share one Swift module.
modules=(WalletSDK WalletSDKKeychainRecovery WalletSDKEnterpriseCustody)
for module in "${modules[@]}"; do
  WALLET_SDK_BRIDGE_FIXTURES=0 WALLET_SDK_PHYSICAL_FIXTURES=0 xcrun xcodebuild \
    -scheme "$module" -configuration Release -destination 'generic/platform=iOS' \
    ${WALLET_DOCS_IOS_MINIMUM:+"IPHONEOS_DEPLOYMENT_TARGET=$WALLET_DOCS_IOS_MINIMUM"} \
    -derivedDataPath "$derived" -onlyUsePackageVersionsFromResolvedFile ARCHS=arm64 CODE_SIGNING_ALLOWED=NO -quiet build
done

# Versioned release references use the distribution package's documented minimum.
swift_args=(
  -target "arm64-apple-ios${WALLET_DOCS_IOS_MINIMUM:-$(xcrun --sdk iphoneos --show-sdk-version)}"
  -sdk "$(xcrun --sdk iphoneos --show-sdk-path)" -I "$products" -F "$products"
  -module-cache-path "$output/module-cache"
)
