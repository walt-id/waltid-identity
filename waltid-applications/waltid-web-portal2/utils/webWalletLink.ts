export function webWalletHref(walletUrl: string, openIdUrl: string, copies?: number): string {
  const url = new URL(walletUrl);
  url.search = "";
  url.hash = "";
  url.searchParams.set("link", openIdUrl);
  if (copies !== undefined) url.searchParams.set("copies", String(copies));
  return url.toString();
}
