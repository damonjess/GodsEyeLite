#!/usr/bin/env python3
"""Build app/src/main/assets/webcamtaxi_catalog.json from a crawl of the site.

Webcamtaxi sits behind a Cloudflare challenge: every HTML page answers a plain
GET with the "Just a moment" interstitial (HTTP 403), so the catalog cannot be
crawled on the phone and is shipped as an asset instead. The site's own map
page embeds one GeoJSON with every camera's name, page URL and coordinates; the
player for each camera lives in its page.

Refreshing it takes two steps:

1. In a real browser (the only client the challenge lets through), on
   https://www.webcamtaxi.com/en/map.html run

       const feats = JSON.parse(/* the GeoJSON the map page fetches */).features;

   then fetch each camera page and collect one row per camera:

       {id, name, lat, lon, url, thumb, yt, ch, m3, tw}

   with `yt` the id from `youtube.com/embed/<id>`, `ch` from
   `youtube.com/live_stream?channel=<id>`, `tw` any twitch channel, and the
   rest empty. Write the rows as a JSON array to a file.

2. Run this script with the path to that file:

       python3 tools/build_webcamtaxi_catalog.py rows.json

   and rewrite `app/src/main/assets/webcamtaxi_catalog.json` from its output.
   (The script prints where it wrote; pass the asset path as a second argument
   to write it in place.)

Both the thumbnails (`/images/template/thumbs/...`) and the streams are served
without the challenge, so only the catalog needs this offline build.
"""


import collections
import json
import re
import sys

SRC = sys.argv[1] if len(sys.argv) > 1 else "rows.json"
OUT = sys.argv[2] if len(sys.argv) > 2 else "webcamtaxi_catalog.json"

NA = {
    "usa", "united-states", "canada", "mexico", "alaska", "hawaii",
    "puerto-rico", "costa-rica", "panama", "guatemala", "honduras",
    "el-salvador", "nicaragua", "belize", "cuba", "jamaica",
    "dominican-republic", "bahamas", "barbados", "aruba", "curacao",
    "bermuda", "cayman-islands", "anguilla-island", "trinidad-and-tobago",
    "saint-lucia", "turks-and-caicos", "british-virgin-islands",
    "us-virgin-islands", "martinique", "guadeloupe", "saint-barthelemy",
}
APAC = {
    "japan", "south-korea", "korea", "china", "hong-kong", "taiwan",
    "singapore", "thailand", "vietnam", "malaysia", "indonesia",
    "philippines", "india", "sri-lanka", "nepal", "bangladesh",
    "australia", "new-zealand", "fiji", "french-polynesia", "guam",
    "uae", "united-arab-emirates", "qatar", "saudi-arabia", "jordan",
    "kazakhstan", "pakistan", "cambodia", "laos", "myanmar", "mongolia",
    "maldives", "mauritius", "seychelles", "reunion",
}


def prettify(slug):
    small = {"and", "of", "the"}
    words = re.split(r"-", slug)
    out = []
    for i, w in enumerate(words):
        if not w:
            continue
        if w.isupper():
            out.append(w)
        elif i > 0 and w in small:
            out.append(w)
        else:
            out.append(w[:1].upper() + w[1:])
    return " ".join(out)


def region_of(slug):
    if slug in NA:
        return "na"
    if slug in APAC:
        return "apac"
    return "europe"


raw = json.load(open(SRC))
rows = raw if raw and isinstance(raw[0], dict) else [
    dict(zip(("id","name","lat","lon","url","thumb","yt","ch","m3","tw"), r)) for r in raw
]
seen = set()
entries = []
stats = collections.Counter()
for r in rows:
    url = (r.get("url") or "").strip()
    m = re.match(r"^/en/([a-z0-9-]+)/", url)
    if not m:
        stats["no-country"] += 1
        continue
    country_slug = m.group(1)
    lat, lon = r.get("lat"), r.get("lon")
    try:
        lat, lon = float(lat), float(lon)
    except (TypeError, ValueError):
        stats["no-coords"] += 1
        continue
    if not (-90 <= lat <= 90 and -180 <= lon <= 180) or (lat == 0 and lon == 0):
        stats["bad-coords"] += 1
        continue
    cid = str(r.get("id") or "").strip()
    if not cid:
        stats["no-id"] += 1
        continue
    if cid in seen:
        stats["duplicate"] += 1
        continue
    seen.add(cid)

    yt = (r.get("yt") or "").strip()
    ch = (r.get("ch") or "").strip()
    m3 = (r.get("m3") or "").strip()
    tw = (r.get("tw") or "").strip()
    if yt and yt != "live_stream":
        kind, ref = "yt", yt
    elif ch:
        kind, ref = "ch", ch
    elif m3:
        # The app plays YouTube embeds only; an m3u8 page would land in the
        # still bucket, so keep it out of the kind so the count stays honest.
        kind, ref = "", ""
    else:
        kind, ref = "", ""

    thumb = (r.get("thumb") or "").strip()
    if not thumb.startswith("/images/"):
        thumb = ""
    name = (r.get("name") or "").strip() or "Webcamtaxi camera"

    entries.append({
        "id": "webcamtaxi:" + cid,
        "name": name,
        "lat": round(lat, 5),
        "lon": round(lon, 5),
        "country": prettify(country_slug),
        "region": region_of(country_slug),
        "page": url,
        "thumb": thumb,
        "kind": kind,
        "ref": ref,
    })
    stats["live" if kind else ("still-twitch" if tw else "still")] += 1

payload = {
    "version": 1,
    "source": "https://www.webcamtaxi.com/en/map.html",
    "note": "Built from the site's own map GeoJSON plus one page per camera. "
            "The HTML sits behind a Cloudflare challenge, so this cannot be crawled on the phone.",
    "entries": entries,
}
json.dump(payload, open(OUT, "w"), ensure_ascii=False, separators=(",", ":"))
print("wrote", OUT, len(entries), "entries", dict(stats))
print("countries", len({e["country"] for e in entries}))
