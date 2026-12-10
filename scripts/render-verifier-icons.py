"""Render both opaque iOS launcher assets from the Android vector with librsvg on macOS."""

from pathlib import Path
import subprocess
import xml.etree.ElementTree as ET


apps = Path(__file__).resolve().parents[1] / "waltid-applications"
compose = apps / "waltid-verifier-demo-compose"
res = compose / "androidApp/src/main/res"
android = "{http://schemas.android.com/apk/res/android}"
blue = ET.parse(res / "values/colors.xml").find("color[@name='verifier_blue']").text


def artwork(node):
    if node.tag == "path":
        color = node.attrib[android + "fillColor"]
        rule = {"evenOdd": "evenodd", "nonZero": "nonzero"}[node.get(android + "fillType", "nonZero")]
        return f'<path fill="{color}" fill-rule="{rule}" d="{node.attrib[android + "pathData"]}"/>'
    if node.tag == "group":
        x, y, sx, sy = (node.attrib[android + key] for key in ("translateX", "translateY", "scaleX", "scaleY"))
        return f'<g transform="translate({x} {y}) scale({sx} {sy})">' + "".join(map(artwork, node)) + "</g>"
    raise ValueError(node.tag)


mark = "".join(map(artwork, ET.parse(res / "drawable/verifier_mark.xml").getroot()))
for host, native in [(compose / "iosApp", False), (apps / "waltid-verifier-demo-ios", True)]:
    # iOS masks the full square. Android reserves extra space around the foreground for launcher masks.
    label = ""
    if native:
        label = (
            '<text x="118" y="118" text-anchor="end" font-family="Helvetica Neue" '
            'font-size="11" fill="white">Native</text>'
        )
    top = 22 if native else 16
    svg = f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="26 {top} 108 108">{mark}{label}</svg>'
    output = host / "App/Assets.xcassets/AppIcon.appiconset/app-icon.png"
    subprocess.run(
        ["rsvg-convert", "--width", "1024", "--height", "1024", "--background-color", blue, "--output", output],
        input=svg.encode(), check=True,
    )
