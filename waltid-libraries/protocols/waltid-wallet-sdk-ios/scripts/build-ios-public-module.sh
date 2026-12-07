# Sourced by both reference checks so they inspect the same release product.
cd "$(dirname "${BASH_SOURCE[0]}")/.."
output="$PWD/build/public-api"
derived="$output/DerivedData"
products="$derived/Build/Products/Release-iphoneos"
mkdir -p "$output"

WALLET_SDK_BRIDGE_FIXTURES=0 WALLET_SDK_PHYSICAL_FIXTURES=0 xcrun xcodebuild \
  -scheme WalletSDK -configuration Release -destination 'generic/platform=iOS' \
  -derivedDataPath "$derived" -onlyUsePackageVersionsFromResolvedFile ARCHS=arm64 CODE_SIGNING_ALLOWED=NO -quiet build

swift_args=(
  -target "arm64-apple-ios$(xcrun --sdk iphoneos --show-sdk-version)"
  -sdk "$(xcrun --sdk iphoneos --show-sdk-path)" -I "$products" -F "$products"
  -module-cache-path "$output/module-cache"
)
