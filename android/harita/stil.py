"""OpenFreeMap 'liberty' stilini SafRota renklerine çevirir; açık ve koyu iki stil üretir.
Karo, yazı ve simge adresleri değişmez, bu yüzden çevrimdışı indirilen veri iki stilde de çalışır."""
import json
import os

KOK = os.path.dirname(os.path.abspath(__file__))
HEDEF = os.path.join(KOK, "..", "app", "src", "main", "assets")

ACIK = dict(zemin="#EEF1F6", yerlesim="#E7EBF2", su="#B5D3E8", park="#D3E6D8", orman="#C5DDCC", kum="#EFE9D6", kurum="#E3E8F3", saglik="#F3E2E3",
            bina="#DCE1EA", binaKenar="#CFD6E2", yol="#FFFFFF", yolKenar="#D3DAE6", ana="#FFFFFF", anaKenar="#BECADC", otoyol="#C7D3E9", otoyolKenar="#A3B4D2",
            ray="#B3BCCB", sinir="#9AA5BA", yazi="#46536E", yaziGuclu="#1B2747", yaziSu="#4F7FA3", hale="#F7F9FC", yazSoluk="#7A879F")
KOYU = dict(zemin="#121A2E", yerlesim="#151E35", su="#0A2238", park="#142C2C", orman="#122828", kum="#22243A", kurum="#19233E", saglik="#241F36",
            bina="#1C2743", binaKenar="#233052", yol="#26324F", yolKenar="#17213A", ana="#33415F", anaKenar="#17213A", otoyol="#43547C", otoyolKenar="#1A2541",
            ray="#3D4A68", sinir="#5B6A8C", yazi="#A3B0CC", yaziGuclu="#E3E9F7", yaziSu="#5F8FB8", hale="#0E1528", yazSoluk="#7C8AA8")

SIL = {"natural_earth", "building-3d", "landcover_wetland", "poi_transit", "highway-shield-us-interstate", "road_shield_us", "road_area_pattern",
       "road_one_way_arrow", "road_one_way_arrow_opposite", "park_outline"}
DOLGU = {"park": "park", "landuse_residential": "yerlesim", "landcover_wood": "orman", "landcover_grass": "park", "landcover_ice": "su", "landuse_pitch": "park",
         "landuse_track": "park", "landuse_cemetery": "orman", "landuse_hospital": "saglik", "landuse_school": "kurum", "water": "su", "landcover_sand": "kum",
         "aeroway_fill": "kurum"}


def yol_rengi(k):
    kenar = k.endswith("_casing")
    if "rail" in k:
        return "ray"
    if "motorway" in k:
        return "otoyolKenar" if kenar else "otoyol"
    if any(x in k for x in ("trunk", "secondary", "_link")):
        return "anaKenar" if kenar else "ana"
    return "yolKenar" if kenar else "yol"


FONT_ESLE = {
    "Noto Sans Regular": "NotoSans-Regular",
    "Noto Sans Bold": "NotoSans-Bold",
    "Noto Sans Italic": "NotoSans-Italic",
}


def uret(stil, r, koyu=False):
    s = json.loads(json.dumps(stil))
    s["sources"].pop("ne2_shaded", None)
    s["sprite"] = "asset://sprites/ofm"
    s["glyphs"] = "asset://glyphs/{fontstack}/{range}.pbf"
    katman = []
    for l in s["layers"]:
        k, p = l["id"], l.setdefault("paint", {})
        if k in SIL or k.endswith("hatching"):
            continue
        if k == "background":
            p["background-color"] = r["zemin"]
        elif k in DOLGU:
            p["fill-color"] = r[DOLGU[k]]
            p.pop("fill-outline-color", None)
        elif k == "building":
            p.update({"fill-color": r["bina"], "fill-outline-color": r["binaKenar"]})
            l.pop("maxzoom", None)
            l["minzoom"] = 14.5
        elif k.startswith("waterway") and l["type"] == "line":
            p["line-color"] = r["su"]
        elif k.startswith(("tunnel", "road", "bridge")):
            p["line-color"] = r[yol_rengi(k)]
        elif k.startswith("aeroway"):
            p["line-color"] = r["yolKenar"]
        elif k.startswith("boundary"):
            p["line-color"] = r["sinir"]
        elif l["type"] == "symbol":
            g = l["layout"]
            if isinstance(g.get("text-font"), list):
                g["text-font"] = [FONT_ESLE.get(fn, fn) for fn in g["text-font"]]
            p["text-halo-color"], p["text-halo-width"], p["text-halo-blur"] = r["hale"], 1.4, 0
            if k.startswith(("water_name", "waterway")):
                p["text-color"] = r["yaziSu"]
            elif k.startswith("poi"):
                p["text-color"] = r["yazSoluk"]
                p["icon-opacity"] = 0.65
                l["minzoom"] = {"poi_r1": 15.5, "poi_r7": 16.5, "poi_r20": 17.5}[k]
            elif k.startswith("label"):
                p["text-color"] = r["yaziGuclu"]
            elif k.startswith("highway-name"):
                p["text-color"] = r["yazSoluk"]
            elif "shield" not in k:
                p["text-color"] = r["yazi"]
            if "shield" in k:
                p.pop("text-halo-color", None), p.pop("text-halo-width", None)
                l["minzoom"] = 11
            elif "text-field" in g:
                g["text-field"] = ["coalesce", ["get", "name:tr"], ["get", "name"]]
        katman.append(l)
        if k == "building":
            hn_paint = {
                "text-color": "#8E9DBB" if koyu else "#64748B",
                "text-halo-color": "#0E1528" if koyu else "rgba(255,255,255,0.85)",
                "text-halo-width": 1.2,
            }
            if koyu:
                hn_paint["text-halo-blur"] = 0
            katman.append({
                "id": "housenumber",
                "type": "symbol",
                "source": "openmaptiles",
                "source-layer": "housenumber",
                "minzoom": 16,
                "layout": {
                    "text-field": ["get", "housenumber"],
                    "text-font": ["NotoSans-Regular"],
                    "text-size": ["interpolate", ["linear"], ["zoom"], 16, 9.5, 19, 11.5],
                    "text-padding": 4,
                    "text-allow-overlap": False,
                },
                "paint": hn_paint,
            })
    s["layers"] = katman
    s["name"] = "SafRota"
    return s


if __name__ == "__main__":
    kaynak = json.load(open(os.path.join(KOK, "liberty.json"), encoding="utf8"))
    for ad, renk, koyu in (("harita-acik.json", ACIK, False), ("harita-koyu.json", KOYU, True)):
        with open(os.path.join(HEDEF, ad), "w", encoding="utf8") as f:
            json.dump(uret(kaynak, renk, koyu), f, ensure_ascii=False, separators=(",", ":"))
