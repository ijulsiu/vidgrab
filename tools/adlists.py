#!/usr/bin/env python3
"""
Builds the browser's ad-blocking data (app/src/main/assets/adblock/) from EasyList and EasyList Adult.

    python3 tools/adlists.py

Only the parts VidGrab's simple matcher understands are kept:
  hosts.txt     ad servers: every request to them, or below them, is refused
  paths.txt     host<TAB>path pattern: ad addresses on otherwise normal sites (pornhub.*/_xa/ads)
  hide.txt      site<TAB>CSS selector: ad boxes hidden on that site
  nosocket.txt  sites whose ads arrive over a WebSocket: the page's WebSockets are switched off there
EasyList is by The EasyList authors (https://easylist.to/), dual licensed GPL v3 and CC BY-SA 3.0.
"""
import os
import re
import sys
import urllib.request

BASE = "https://raw.githubusercontent.com/easylist/easylist/master/"
SERVERS = ["easylist/easylist_adservers.txt", "easylist_adult/adult_adservers.txt",
           "easylist/easylist_thirdparty.txt", "easylist_adult/adult_thirdparty.txt"]
SPECIFIC = ["easylist/easylist_specific_block.txt", "easylist_adult/adult_specific_block.txt"]
HIDE = ["easylist/easylist_specific_hide.txt", "easylist_adult/adult_specific_hide.txt"]
ALLOW = ["easylist/easylist_allowlist.txt", "easylist_adult/adult_allowlist.txt"]

# Request types a refused request can be; rules limited to anything else (or to certain pages) are skipped.
TYPES = {"third-party", "script", "image", "subdocument", "xmlhttprequest", "media", "object", "other", "popup", "ping", "stylesheet", "font"}
# Selectors only uBlock/AdBlock Plus understand; plain CSS (including :has) is kept.
EXTENDED = re.compile(r":-abp-|:has-text|:contains|:matches-|:xpath|:upward|:remove|:style|:min-text|:watch-attr|:others|:if|\[-ext-")
HOST = re.compile(r"^[a-z0-9.*-]+$")


def fetch(path):
    local = os.environ.get("ADLISTS_DIR")
    if local:
        with open(os.path.join(local, os.path.basename(path)), encoding="utf-8") as f:
            return f.read().splitlines()
    with urllib.request.urlopen(BASE + path, timeout=60) as r:
        return r.read().decode("utf-8").splitlines()


def options(rule):
    if "$" not in rule:
        return rule, set()
    body, _, opts = rule.rpartition("$")
    return body, {o.strip() for o in opts.split(",") if o.strip()}


def main(out):
    allowed_hosts = set()
    for name in ALLOW:
        for line in fetch(name):
            body, opts = options(line.strip())
            if body.startswith("@@||") and body.endswith("^") and not opts:
                allowed_hosts.add(body[4:-1].lower())

    hosts, paths, nosocket = set(), set(), set()
    for name in SERVERS + SPECIFIC:
        for line in fetch(name):
            line = line.strip()
            if not line or line.startswith(("!", "[", "@@")) or "##" in line or "#@#" in line or "#?#" in line:
                continue
            body, opts = options(line)
            if body in ("", "*") and "websocket" in opts:
                for o in opts:
                    if o.startswith("domain="):
                        nosocket.update(d for d in o[7:].split("|") if d and not d.startswith("~"))
                continue
            if not body.startswith("||") or any(o not in TYPES for o in opts):
                continue
            rest = body[2:]
            cut = min([i for i in (rest.find("/"), rest.find("^"), rest.find("?")) if i >= 0] or [len(rest)])
            host, tail = rest[:cut].lower(), rest[cut:]
            if not HOST.match(host) or host.startswith(".") or host.count("*") > (1 if host.endswith(".*") else 0):
                continue
            if host in allowed_hosts:
                continue
            if tail in ("", "^"):
                if "*" not in host:
                    hosts.add(host)
            elif tail.startswith("/"):
                paths.add(f"{host}\t{tail}")

    hide, unhide = set(), set()
    for name in HIDE:
        for line in fetch(name):
            line = line.strip()
            if line.startswith("!") or "#?#" in line or "#$#" in line:
                continue
            m = re.match(r"^([^#]+)#(@?)#(.+)$", line)
            if not m:
                continue
            sites, exception, selector = m.groups()
            if EXTENDED.search(selector) or "\t" in selector:
                continue
            for site in sites.split(","):
                site = site.strip().lower()
                if not site or site.startswith("~") or not HOST.match(site):
                    continue
                (unhide if exception else hide).add(f"{site}\t{selector}")
    hide -= unhide

    os.makedirs(out, exist_ok=True)
    head = "# Built by tools/adlists.py from EasyList and EasyList Adult (https://easylist.to/), GPL v3 / CC BY-SA 3.0.\n"
    for fname, items in (("hosts.txt", hosts), ("paths.txt", paths), ("hide.txt", hide), ("nosocket.txt", nosocket)):
        with open(os.path.join(out, fname), "w", encoding="utf-8") as f:
            f.write(head)
            f.write("\n".join(sorted(items)) + "\n")
        print(f"{fname}: {len(items)}")


if __name__ == "__main__":
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    main(sys.argv[1] if len(sys.argv) > 1 else os.path.join(root, "app/src/main/assets/adblock"))
