#!/usr/bin/env python3
"""Generate RXZone's offline Third-party licenses HTML from release reports."""
from __future__ import annotations

import csv
import html
import json
import re
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
REPORT_DIR = ROOT / "app/build/reports/licenses"
ASSET = ROOT / "app/src/main/assets/open_source_licenses.html"


def read_text(relative: str) -> str:
    path = ROOT / relative
    if not path.is_file():
        raise SystemExit(f"Required license file is missing: {relative}")
    return path.read_text(encoding="utf-8").strip()


def esc(value: object) -> str:
    return html.escape(str(value), quote=True)


def external_link(url: str | None, label: str) -> str:
    if not url or not url.startswith(("https://", "http://")):
        return esc(label)
    return f'<a href="{esc(url)}">{esc(label)}</a>'


def slug(value: str) -> str:
    return re.sub(r"[^a-z0-9]+", "-", value.lower()).strip("-") or "license"


def package_card(dep: dict, accordion: str = "package") -> str:
    project = dep.get("project") or dep.get("dependency", "Unknown dependency").split(":")[-1]
    developers = dep.get("developers") or []
    description = dep.get("description")
    source = dep.get("url")
    licenses = dep.get("licenses") or []

    license_links = []
    for license_info in licenses:
        label = license_info.get("license") or "License metadata unavailable"
        key = license_info.get("license_key")
        if key:
            license_links.append(f'<a href="#license-{esc(slug(key))}">{esc(label)}</a>')
        elif license_info.get("license_url"):
            license_links.append(external_link(license_info["license_url"], label))
        else:
            license_links.append(esc(label))

    meta = []
    if developers:
        meta.append(f'<div class="meta"><strong>Developers:</strong> {esc(", ".join(developers))}</div>')
    if description:
        meta.append(f'<p class="description">{esc(description)}</p>')
    if source:
        meta.append(f'<div class="meta"><strong>Project:</strong> {external_link(source, "Source / project page")}</div>')
    if license_links:
        meta.append(f'<div class="meta"><strong>License:</strong> {"; ".join(license_links)}</div>')

    return (
        f'<details class="package" data-accordion="{esc(accordion)}">'
        f'<summary>{esc(project)}</summary>'
        f'<div class="notice">{"".join(meta)}</div></details>'
    )


def component_card(component: dict) -> str:
    fields = [f'<div class="meta"><strong>License:</strong> {external_link(component.get("license_url"), component["license"])}</div>']
    if component.get("attribution"):
        fields.append(f'<div class="meta"><strong>Attribution:</strong> {esc(component["attribution"])}</div>')
    fields.append(f'<div class="meta"><strong>Project:</strong> {external_link(component["source"], "Source repository")}</div>')
    return (
        '<details class="package" data-accordion="built-on-entry">'
        f'<summary>{esc(component["name"])}</summary>'
        f'<div class="notice"><p class="description">{esc(component["description"])}</p>{"".join(fields)}</div>'
        '</details>'
    )


def license_text_card(title: str, text: str, accordion: str = "license-text", element_id: str | None = None) -> str:
    identifier = f' id="{esc(element_id)}"' if element_id else ""
    return (
        f'<details{identifier} class="license-text" data-accordion="{esc(accordion)}">'
        f'<summary>{esc(title)}</summary><pre>{esc(text)}</pre></details>'
    )


def go_source_url(module: str) -> str | None:
    parts = module.split("/")
    if len(parts) >= 3 and parts[0] == "github.com":
        return "https://github.com/" + "/".join(parts[:3])
    if len(parts) >= 3 and parts[:2] == ["golang.org", "x"]:
        return "https://go.googlesource.com/" + parts[2]
    if module.startswith("gopkg.in/"):
        return "https://gopkg.in/" + "/".join(parts[1:3])
    return None


def go_module_card(module: str, license_url: str, license_types: tuple[str, ...]) -> str:
    source = go_source_url(module)
    anchors = {
        "Apache-2.0": "license-apache-2-0",
        "BSD-3-Clause": "license-bsd-3-clause",
        "BSD-2-Clause": "built-on-license-bsd-2-clause",
        "MIT": "built-on-license-mit",
        "MPL-2.0": "built-on-license-mpl-2-0",
        "GPL-3.0": "built-on-license-gpl-3-0",
        "GPL-3.0-only": "built-on-license-gpl-3-0",
        "LGPL-3.0": "built-on-license-lgpl-3-0",
        "LGPL-3.0-only": "built-on-license-lgpl-3-0",
    }
    license_labels = []
    for license_type in license_types:
        anchor = anchors.get(license_type)
        license_labels.append(f'<a href="#{esc(anchor)}">{esc(license_type)}</a>' if anchor else esc(license_type))
    fields = [f'<div class="meta"><strong>License:</strong> {"; ".join(license_labels)}</div>']
    if license_url:
        fields.append(f'<div class="meta"><strong>License file:</strong> {external_link(license_url, "Upstream license")}</div>')
    if source:
        fields.append(f'<div class="meta"><strong>Project:</strong> {external_link(source, "Source repository")}</div>')
    return (
        '<details class="package" data-accordion="package">'
        f'<summary>{esc(module)}</summary><div class="notice">{"".join(fields)}</div></details>'
    )


def main() -> None:
    playstore_path = REPORT_DIR / "licensePlaystoreReleaseReport.full.json"
    fdroid_path = REPORT_DIR / "licenseFdroidReleaseReport.full.json"
    if not playstore_path.is_file() or not fdroid_path.is_file():
        raise SystemExit("Both Play Store and F-Droid release license reports are required.")

    report = json.loads(playstore_path.read_text(encoding="utf-8"))
    fdroid_report = json.loads(fdroid_path.read_text(encoding="utf-8"))
    if report != fdroid_report:
        raise SystemExit("Play Store and F-Droid release dependency reports differ; refusing to ship a shared inventory.")

    dependencies = report.get("dependencies", [])
    license_texts = report.get("license_texts", {})
    if not dependencies:
        raise SystemExit("The generated Gradle license report contains no dependencies.")

    go_report_path = REPORT_DIR / "androidlibxraylite-go.csv"
    if not go_report_path.is_file():
        raise SystemExit("The AndroidLibXrayLite Go module license report is missing.")
    go_license_overrides = {
        # go-licenses returned Unknown, but the upstream repository exposes an Apache-2.0 LICENSE file.
        "github.com/jackpal/go-nat-pmp": (
            "https://github.com/jackpal/go-nat-pmp/blob/master/LICENSE",
            "Apache-2.0",
        ),
    }
    go_entries: dict[tuple[str, str], set[str]] = defaultdict(set)
    overrides_used = 0
    with go_report_path.open(encoding="utf-8", newline="") as go_report:
        for row in csv.reader(go_report):
            if len(row) < 3 or row[0].strip().lower() in {"library", "module", "package"}:
                continue
            module, license_url, license_type = (part.strip() for part in row[:3])
            if (
                not module
                or module.startswith("github.com/2dust/AndroidLibXrayLite")
                or module.startswith("github.com/xtls/xray-core")
                or module.startswith("golang.org/x/mobile")
            ):
                continue
            if license_type in {"", "Unknown"} and module in go_license_overrides:
                license_url, license_type = go_license_overrides[module]
                overrides_used += 1
            go_entries[(module, license_url)].add(license_type or "Unknown")
    go_modules = [
        (module, license_url, tuple(sorted(license_types)))
        for (module, license_url), license_types in go_entries.items()
    ]
    go_modules = sorted(go_modules, key=lambda item: (item[2], item[0].casefold(), item[1]))
    if not go_modules:
        raise SystemExit("No AndroidLibXrayLite Go module dependencies were found in the license report.")

    featured_prefixes = (
        "androidx.camera:camera-core:",
        "com.google.zxing:core:",
    )
    featured = [d for d in dependencies if (d.get("dependency") or "").startswith(featured_prefixes)]
    if len(featured) != 2:
        raise SystemExit(f"Expected Camera Core and ZXing Core in Featured Libraries; found {len(featured)}.")

    remaining = [d for d in dependencies if d not in featured]
    apache = [d for d in remaining if {x.get("license_key") for x in (d.get("licenses") or [])} == {"apache-2.0"}]
    others = [d for d in remaining if d not in apache]

    components = [
        {
            "name": "v2rayNG",
            "description": "Upstream Android client source base for RXZone.",
            "source": "https://github.com/2dust/v2rayNG",
            "license": "GNU General Public License v3.0",
            "license_url": "https://www.gnu.org/licenses/gpl-3.0.html",
            "attribution": "Upstream project: 2dust",
        },
        {
            "name": "AndroidLibXrayLite / libv2ray",
            "description": "Android binding distributed as the libv2ray.aar used by the app build.",
            "source": "https://github.com/2dust/AndroidLibXrayLite",
            "license": "GNU Lesser General Public License v3.0",
            "license_url": "https://www.gnu.org/licenses/lgpl-3.0.html",
            "attribution": "Upstream project: 2dust",
        },
        {
            "name": "Xray-core",
            "description": "Core engine dependency bundled through AndroidLibXrayLite.",
            "source": "https://github.com/XTLS/Xray-core",
            "license": "Mozilla Public License 2.0",
            "license_url": "https://www.mozilla.org/en-US/MPL/2.0/",
            "attribution": "Upstream project: XTLS",
        },
        {
            "name": "hev-socks5-tunnel",
            "description": "Native tun2socks component compiled for Android by compile-hevtun.sh.",
            "source": "https://github.com/heiher/hev-socks5-tunnel",
            "license": "MIT License",
            "license_url": "https://opensource.org/license/mit",
            "attribution": "Copyright (c) 2022 hev",
        },
        {
            "name": "HevTaskSystem",
            "description": "Native task and coroutine system linked into the HEV Android build.",
            "source": "https://github.com/heiher/hev-task-system",
            "license": "MIT License",
            "license_url": "https://opensource.org/license/mit",
            "attribution": "Copyright (c) 2022 hev",
        },
        {
            "name": "libyaml (vendored fork)",
            "description": "YAML parser linked into the HEV Android build; the vendored README identifies it as a libyaml branch.",
            "source": "https://github.com/heiher/yaml",
            "license": "MIT License",
            "license_url": "https://opensource.org/license/mit",
            "attribution": "Copyright (c) 2017-2020 Ingy döt Net; Copyright (c) 2006-2016 Kirill Simonov",
        },
        {
            "name": "lwIP",
            "description": "TCP/IP stack linked into the HEV Android build.",
            "source": "https://github.com/lwip-tcpip/lwip",
            "license": "BSD 3-Clause License",
            "license_url": "https://opensource.org/license/bsd-3-clause",
            "attribution": "Copyright notices are included in the bundled lwIP license file.",
        },
    ]

    hev_mit = read_text("native/hev-socks5-tunnel/LICENSE")
    task_mit = read_text("native/hev-socks5-tunnel/third-part/hev-task-system/LICENSE")
    yaml_local_mit = read_text("native/hev-socks5-tunnel/third-part/yaml/LICENSE")
    yaml_upstream_mit = read_text("native/hev-socks5-tunnel/third-part/yaml/UPSTREAM-LICENSE")
    mit_notices = []
    for license_file in (hev_mit, task_mit, yaml_local_mit, yaml_upstream_mit):
        for line in license_file.splitlines():
            if line.startswith("Copyright") and line not in mit_notices:
                mit_notices.append(line)
    mit_terms = hev_mit.split("Permission is hereby granted", 1)
    if len(mit_terms) != 2:
        raise SystemExit("Could not locate the MIT terms in the HEV license file.")
    built_on_license_texts = {
        "gpl-3.0": read_text("LICENSE"),
        "lgpl-3.0": read_text("native/AndroidLibXrayLite/LICENSE"),
        "mpl-2.0": read_text("native/AndroidLibXrayLite/XRAY-LICENSE"),
        "mit": "\n".join(mit_notices) + "\n\nPermission is hereby granted" + mit_terms[1],
        "bsd-3-clause": read_text("native/hev-socks5-tunnel/third-part/lwip/LICENSE"),
        "bsd-2-clause": read_text("native/AndroidLibXrayLite/GO-LICENSE-BSD-2-Clause"),
    }

    apache_text = license_texts.get("apache-2.0", "")
    bsd_text = license_texts.get("bsd-3-clause", "")
    # MMKV's upstream LICENSE.TXT identifies THL A29 Limited as the BSD-3-Clause copyright holder.
    bsd_text = re.sub(
        r"Copyright \(c\) \[year\], \[fullname\]",
        "Copyright (C) 2018 THL A29 Limited, a Tencent company. All rights reserved.",
        bsd_text,
        flags=re.IGNORECASE,
    )
    bsd_text = bsd_text.replace(
        "Neither the name of [copyright holder]",
        "Neither the name of THL A29 Limited",
    )
    if re.search(r"\[(?:year|fullname|copyright holder)\]", bsd_text, flags=re.IGNORECASE):
        raise SystemExit("The BSD 3-Clause license still contains an unresolved copyright placeholder.")
    if not apache_text or not bsd_text:
        raise SystemExit("The Gradle report is missing the Apache 2.0 or BSD 3-Clause full license text.")

    html_parts = ["""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Third-party licenses</title>
<style>
:root{color-scheme:light dark;font-family:Roboto,"Noto Sans",Arial,sans-serif;background:#f6f7f9;color:#20252b}
*{box-sizing:border-box}body{margin:0;padding:10px;line-height:1.4;background:#f6f7f9;color:#20252b}
h1{font-size:18px;line-height:1.25;margin:0 0 5px;font-weight:700}
.intro,.note{font-size:11px;color:#65707b;margin:0 0 8px}
.section-card,.license-group,.package,.letter-group,.license-text{margin:0 0 6px;border:1px solid #dfe3e8;border-radius:9px;background:#fff;overflow:hidden}
summary{cursor:pointer;list-style:none;display:flex;align-items:center;justify-content:space-between;gap:8px;min-height:44px;font-weight:600}
summary::-webkit-details-marker{display:none}summary:after{content:"⌄";font-size:16px;color:#687078;flex:0 0 auto}
details[open]>summary:after{content:"⌃"}
.section-card>summary{padding:8px 10px;font-size:13px;background:#f4f6f8}
.license-group>summary,.package>summary,.letter-group>summary,.license-text>summary{min-height:34px;padding:3px 8px}
.license-group>summary,.package>summary{font-size:12px}
.letter-group>summary,.license-text>summary{font-size:11px;background:#f4f6f8}
.section-content{padding:8px}
.group-content{padding:0 8px 8px}.packages{display:grid;gap:5px}.letter-groups{display:grid;gap:5px}.letter-content{padding:5px;display:grid;gap:5px}
.notice{padding:0 10px 9px;font-size:11px;color:#4b5661}.meta{margin:4px 0}.meta strong{color:#303840}
.description{font-size:11px;margin:4px 0;color:#4b5661}.count{font-size:10px;font-weight:500;color:#78828d;margin-left:auto}
.featured-group{border-color:#b8d9c8}.featured-group>summary{background:#f0faf4}
.license-text pre{white-space:pre-wrap;overflow-wrap:anywhere;padding:8px;margin:0;font:10px/1.4 ui-monospace,SFMono-Regular,Consolas,monospace;background:#f7f8fa;color:#303840}
a{color:#087d55;text-decoration:underline;text-underline-offset:2px}.license-text{margin-top:5px}.built-on{display:grid;gap:5px}
@media(prefers-color-scheme:dark){:root,body{background:#111519;color:#edf1f4}.section-card,.license-group,.package,.letter-group,.license-text{background:#1b2127;border-color:#343d46}.section-card>summary,.letter-group>summary,.license-text>summary{background:#222a31}.notice,.description{color:#c0c8d0}.meta strong{color:#e4e9ed}.count,.intro,.note{color:#aeb8c1}.featured-group{border-color:#2d7252}.featured-group>summary{background:#172b22}.license-text pre{background:#151a1f;color:#dbe2e8}a{color:#6fe0ae}}
</style>
</head>
<body>
<h1>Third-party licenses</h1>
<p class="intro">Upstream components and resolved release dependencies bundled with RXZone. External project and license references open only when tapped.</p>
<div class="sections">
<details class="section-card" data-accordion="section"><summary>Built on <span class="count">7 components</span></summary><div class="section-content">
<p class="note">Core and native components are listed separately because the Android Gradle report does not inspect bundled native sources or the libv2ray AAR.</p>
<div class="built-on">"""]

    for component in components:
        html_parts.append(component_card(component))

    built_on_text_titles = {
        "gpl-3.0": "Full GNU GPL-3.0 License (v2rayNG)",
        "lgpl-3.0": "Full GNU LGPL-3.0 License (AndroidLibXrayLite)",
        "mpl-2.0": "Full Mozilla Public License 2.0 (Xray-core)",
        "mit": "Full MIT License (HEV, HevTaskSystem, libyaml)",
        "bsd-3-clause": "Full BSD 3-Clause License (lwIP)",
        "bsd-2-clause": "Full BSD 2-Clause License (Go modules)",
    }
    built_on_ids = {key: "built-on-license-" + slug(key) for key in built_on_text_titles}
    for key, title in built_on_text_titles.items():
        html_parts.append(license_text_card(title, built_on_license_texts[key], accordion="built-on-entry", element_id=built_on_ids[key]))

    html_parts.append('</div></div></details>')
    html_parts.append(f'<details class="section-card" data-accordion="section"><summary>AndroidLibXrayLite Go modules <span class="count">{len(go_modules)} modules</span></summary><div class="section-content">')
    html_parts.append(f'<p class="note">{len(go_modules)} unique Go library/license records used by the Android/arm64 core dependency graph. The direct Xray-core module and gomobile build tooling are listed separately or excluded from this runtime list.</p>')
    go_groups: dict[tuple[str, ...], list[tuple[str, str, tuple[str, ...]]]] = defaultdict(list)
    for entry in go_modules:
        go_groups[entry[2]].append(entry)
    for license_types, entries in sorted(go_groups.items(), key=lambda item: item[0]):
        group_title = " + ".join(license_types) + " Go modules"
        html_parts.append(f'<details class="license-group" data-accordion="go-license"><summary>{esc(group_title)} <span class="count">{len(entries)}</span></summary><div class="group-content"><div class="packages">')
        for module, license_url, module_licenses in sorted(entries, key=lambda item: item[0].casefold()):
            html_parts.append(go_module_card(module, license_url, module_licenses))
        html_parts.append('</div></div></details>')

    html_parts.append('</div></details>')
    html_parts.append(f'<details class="section-card" data-accordion="section"><summary>Libraries <span class="count">{len(dependencies)} entries</span></summary><div class="section-content">')
    html_parts.append(
        f'<p class="note">Generated from matching Play Store Release and F-Droid Release dependency reports: {len(dependencies)} resolved artifacts. '
        'The two release reports are identical.</p>'
    )

    html_parts.append(f'<details class="license-group featured-group" data-accordion="library-license"><summary>Featured Libraries <span class="count">{len(featured)}</span></summary><div class="group-content"><p class="note">Direct libraries used by RXZone QR scanning. Camera Core declares both Apache 2.0 and BSD 3-Clause.</p><div class="packages">')
    for dep in sorted(featured, key=lambda d: (d.get("project") or "").casefold()):
        html_parts.append(package_card(dep))
    html_parts.append('</div></div></details>')

    if apache:
        by_letter: dict[str, list[dict]] = defaultdict(list)
        for dep in apache:
            name = (dep.get("project") or dep.get("dependency", "Unknown").split(":")[-1]).strip()
            initial = name[0].upper() if name else "#"
            by_letter[initial if initial.isalpha() else "#"].append(dep)
        letter_groups = []
        for letter in sorted(by_letter):
            entries = sorted(by_letter[letter], key=lambda d: ((d.get("project") or "").casefold(), (d.get("dependency") or "").casefold()))
            letter_groups.append(
                f'<details class="letter-group" data-accordion="letter"><summary>{esc(letter)}<span class="count">{len(entries)}</span></summary><div class="letter-content">'
                + "".join(package_card(d) for d in entries)
                + "</div></details>"
            )
        html_parts.append(f'<details id="license-apache-2-0" class="license-group" data-accordion="library-license"><summary>All Apache 2.0 Libraries <span class="count">{len(apache)}</span></summary><div class="group-content"><div class="letter-groups">{"".join(letter_groups)}</div>')
        html_parts.append(license_text_card("Full Apache License 2.0", apache_text))
        html_parts.append("</div></details>")

    grouped_others: dict[tuple[str, ...], list[dict]] = defaultdict(list)
    for dep in others:
        keys = tuple(sorted(x.get("license_key") or x.get("license") or "unknown" for x in (dep.get("licenses") or [])))
        grouped_others[keys].append(dep)

    for keys, entries in sorted(grouped_others.items(), key=lambda item: item[0]):
        labels = []
        for key in keys:
            labels.append({"bsd-3-clause": "BSD 3-Clause"}.get(key, key.replace("-", " ").title()))
        title = " + ".join(labels) if labels else "License metadata unavailable"
        group_id = "license-" + slug("-".join(keys))
        html_parts.append(f'<details id="{esc(group_id)}" class="license-group" data-accordion="library-license"><summary>{esc(title)} <span class="count">{len(entries)}</span></summary><div class="group-content"><div class="packages">')
        for dep in sorted(entries, key=lambda d: ((d.get("project") or "").casefold(), (d.get("dependency") or "").casefold())):
            html_parts.append(package_card(dep))
        html_parts.append("</div>")
        for key in keys:
            if key in license_texts:
                full_text = bsd_text if key == "bsd-3-clause" else license_texts[key]
                full_title = "Full BSD 3-Clause License (MMKV)" if key == "bsd-3-clause" else f"Full {labels[keys.index(key)]} License"
                html_parts.append(license_text_card(full_title, full_text))
        html_parts.append("</div></details>")

    missing = sum(1 for d in dependencies if not d.get("licenses"))
    html_parts.append(
        f'<p class="note">Inventory check: {len(dependencies)} Gradle artifacts; {missing} without Gradle license metadata. {overrides_used} Go license metadata record(s) verified directly from upstream LICENSE files. '
        'Only Android-compiled native components are listed in Built on; Windows-only Wintun sources are excluded.</p>'
    )
    html_parts.append("</div></details></div>")
    html_parts.append("""
<script>
function openHashTarget(){
 const hash=location.hash;
 if(!hash)return;
 const target=document.getElementById(hash.slice(1));
 if(!target)return;
 for(let element=target;element;element=element.parentElement){
  if(element instanceof HTMLDetailsElement)element.open=true;
 }
 target.scrollIntoView();
}
window.addEventListener("hashchange",openHashTarget);
openHashTarget();
document.addEventListener("click",function(event){
 const summary=event.target.closest("summary");
 if(!summary)return;
 const current=summary.parentElement;
 if(!(current instanceof HTMLDetailsElement)||current.open)return;
 const accordion=current.dataset.accordion;
 const parent=current.parentElement;
 if(!accordion||!parent)return;
 for(const sibling of parent.children){
  if(sibling!==current&&sibling instanceof HTMLDetailsElement&&sibling.dataset.accordion===accordion){
   sibling.open=false;
  }
 }
});
</script>
</body>
</html>
""")

    ASSET.parent.mkdir(parents=True, exist_ok=True)
    ASSET.write_text("\n".join(html_parts), encoding="utf-8")
    print(f"Generated {ASSET.relative_to(ROOT)}")
    print(f"Gradle dependencies: {len(dependencies)}; Go libraries: {len(go_modules)}; Go metadata overrides: {overrides_used}; Featured: {len(featured)}; Apache A-Z: {len(apache)}; other license groups: {len(grouped_others)}; missing Gradle license metadata: {missing}")


if __name__ == "__main__":
    main()