import type { WalletId } from "./walletCatalog.ts";
import { webWalletHref } from "./webWalletLink.ts";

type Action = "issue" | "verify";
type NativeWallet = Exclude<WalletId, "walt-id">;

interface NativeLaunch {
  issue?: string;
  verify: string;
  androidPackage?: string;
}

const nativeLaunch: Record<NativeWallet, NativeLaunch> = {
  "eudi-reference-wallet": {
    issue: "openid-credential-offer",
    verify: "eudi-openid4vp",
    androidPackage: "eu.europa.ec.euidi",
  },
  "france-identite": { verify: "openid4vp" },
  "d-you": {
    issue: "haip-vci",
    verify: "haip-vp",
    androidPackage: "org.sprind.wallet.sandbox",
  },
};

type Device = Pick<Navigator, "userAgent" | "maxTouchPoints">;

export function isMobileWalletDevice(nav: Device) {
  // iPadOS can use the macOS user agent even in the default browser mode.
  return /Android|iPhone|iPad|iPod/i.test(nav.userAgent) ||
    (/Macintosh/i.test(nav.userAgent) && nav.maxTouchPoints > 1);
}

export function walletLaunchHref(
  wallet: WalletId, nav: Device, action: Action, value: string, webWalletUrl: string, copies?: number,
): string | undefined {
  if (wallet === "walt-id") return webWalletHref(webWalletUrl, value, copies);
  if (!isMobileWalletDevice(nav)) return undefined;

  const allowed = action === "issue"
    ? /^(?:openid-credential-offer|haip-vci):\/\//i
    : /^(?:openid4vp|eudi-openid4vp|mdoc-openid4vp|haip-vp):\/\//i;
  if (!allowed.test(value)) return undefined;
  // Keep the issuer/verifier's complete encoded query, including signed requests.
  const target = nativeLaunch[wallet];
  const scheme = target[action];
  if (!scheme) return undefined;
  const { androidPackage } = target;
  if (androidPackage && /Android.*Chrome\//i.test(nav.userAgent) && !value.includes("#")) {
    return value.replace(allowed, "intent://") + `#Intent;scheme=${scheme};package=${androidPackage};end`;
  }
  return value.replace(allowed, scheme + "://");
}
