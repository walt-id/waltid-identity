"""Prepare the combined Dokka site and reject broken local links before publication."""

import argparse
from functools import lru_cache
from html import unescape
from pathlib import Path
import re
from urllib.parse import quote, unquote, urlsplit

# Match Dokka's generated anchors only. Preserve its markup, whitespace and search data.
LINK = re.compile(r'(<a\b[^>]*?\bhref=")([^"]+)("[^>]*>)(.*?)</a>', re.DOTALL)
HOSTED = "https://sdk.docs.walt.id/wallet-mobile/"


@lru_cache(maxsize=2048)
def anchors(page):
    return {unquote(name) for name in re.findall(r'\b(?:id|name)="([^"]+)"', page.read_text())}


def prepare(root):
    root = root.resolve()
    if not (root / "index.html").is_file():
        raise ValueError(f"No Dokka site at {root}")
    broken = set()
    changed = 0
    for page in root.rglob("*.html"):
        def resolve(match):
            prefix, href, suffix, label = match.groups()
            base = page.parent
            target = unescape(href)
            if target.startswith(HOSTED):
                base, target = root, target[len(HOSTED):] or "index.html"
            url = urlsplit(target)
            if url.scheme or url.netloc:
                return match[0]
            dest = (base / unquote(url.path)).resolve() if url.path else page
            if dest.is_dir():
                dest /= "index.html"
            fragment = unquote(url.fragment)
            if not dest.is_file():
                # Dokka links @Serializable(with = ...) to private implementation classes.
                if re.fullmatch(r"\w+Serializer::class", label) and dest.name == "index.html":
                    return label
            elif not fragment or fragment in anchors(dest):
                return match[0]
            elif re.fullmatch(r"-?\d+/Functions/-?\d+", fragment):
                # Dokka sometimes assigns the platform-specific source set to a shared function.
                key = fragment.rsplit("/", 1)[0] + "/"
                matches = [name for name in anchors(dest) if name.startswith(key)]
                if len(matches) == 1:
                    link = href.split("#", 1)[0] + "#" + quote(matches[0], safe="")
                    return prefix + link + suffix + label + "</a>"
                # Inherited overloads can have different IDs on the declaring and receiving types.
                # The generated row carries the actual anchor for this exact signature.
                row = original.rfind("<a data-name=", 0, match.start())
                entry = re.match(r'<a data-name="[^"]+" anchor-label="([^"]+)" id="([^"]+)"', original[row:])
                if entry and dest == page and re.fullmatch(r"[A-Z]", label):
                    return label  # Type parameter of the inherited function in this row.
                if entry and entry[1] == re.sub("<[^>]+>", "", label) and unquote(entry[2]) in anchors(page):
                    return prefix + "#" + entry[2] + suffix + label + "</a>"
            elif dest.name == "index.html" and re.fullmatch(r"-?\d+/Main/-?\d+", fragment):
                # A platform variant can point at a missing source-set anchor on the right type page.
                return prefix + href.split("#", 1)[0] + suffix + label + "</a>"
            broken.add(f"{page.relative_to(root)} -> {href}")
            return match[0]

        original = page.read_text()
        updated = LINK.sub(resolve, original)
        if updated != original:
            page.write_text(updated)
            changed += 1
    if broken:
        raise ValueError("Broken Dokka links\n" + "\n".join(sorted(broken)))
    print(f"Checked local Dokka links and adjusted {changed} pages.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("site", type=Path)
    prepare(parser.parse_args().site)
