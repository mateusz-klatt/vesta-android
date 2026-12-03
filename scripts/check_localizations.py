#!/usr/bin/env python3
"""Check that Android offers the Vesta iOS locales and translates every app string."""

import sys
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path


# Vesta iOS 2.0.0 build 65 (55ff1bc1cce1eb73774ee2a818dc8c9c90184939),
# Vesta/Localizable.xcstrings sourceLanguage and all localization keys.
IOS_LOCALES = frozenset("""
    ar bn bs cs da de el en es fa fi fil fr ga he hi hr hu hy id
    is it ja ko lt lv ms my nb nl pl pt-BR ro ru sk sq sr-Latn sv
    sw th tr uk vi zh-Hans zh-Hant
""".split())
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"
LEGACY_QUALIFIERS = {"he": "iw", "id": "in"}
TEXT_TYPES = {"string", "plurals", "string-array"}


def values_directory(locale):
    if locale == "en":
        return "values"
    if len(locale) > 2:
        return "values-b+" + locale.replace("-", "+")
    return "values-" + LEGACY_QUALIFIERS.get(locale, locale)


def translated_resources(directory):
    return {
        (item.tag, item.attrib["name"])
        for path in directory.glob("*.xml")
        for item in ET.parse(path).getroot()
        if item.tag in TEXT_TYPES and item.get("translatable") != "false"
    }


def check_localizations(app):
    resources = app / "res"
    manifest = ET.parse(app / "AndroidManifest.xml").getroot()
    locale_config = manifest.find("application").get(ANDROID_NS + "localeConfig")
    if locale_config != "@xml/locales_config":
        return ["AndroidManifest.xml must declare @xml/locales_config."]

    declared_locales = Counter(
        item.attrib[ANDROID_NS + "name"]
        for item in ET.parse(resources / "xml/locales_config.xml").getroot()
    )
    problems = [
        f"{locale}: missing from locale-config."
        for locale in sorted(IOS_LOCALES - declared_locales.keys())
    ]
    problems.extend(
        f"{locale}: unsupported locale-config entry."
        for locale in sorted(declared_locales.keys() - IOS_LOCALES)
    )
    problems.extend(
        f"{locale}: duplicate locale-config entries."
        for locale, count in sorted(declared_locales.items())
        if count > 1
    )

    default_text = translated_resources(resources / "values")
    for locale in sorted(IOS_LOCALES - {"en"}):
        translations = translated_resources(resources / values_directory(locale))
        for kind, name in sorted(default_text - translations):
            problems.append(f"{locale}: missing {kind}/{name}.")
    return problems


def main():
    app = Path(__file__).resolve().parents[1] / "app/src/main"
    problems = check_localizations(app)
    if problems:
        print("\n".join(problems), file=sys.stderr)
        return 1
    print(f"Android locale configuration and app translations cover {len(IOS_LOCALES)} Vesta iOS locales.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
