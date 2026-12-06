# SPDX-License-Identifier: GPL-2.0-or-later
"""Pure data and matching logic; no Kodi imports, no playback source scraping."""
import datetime
import hashlib
import html
import json
import random
import re
import sqlite3
import time
import unicodedata
from urllib.parse import urlencode, urlparse
from urllib.request import Request, build_opener, HTTPRedirectHandler

BASE = "https://m.douban.com/rexxar/api/v2/"
TMDB = "https://api.themoviedb.org/3/"
PRESETS = [
    ("chart", "movie_top250", "豆瓣 Top 250"),
    ("chart", "movie_weekly_best", "一周电影口碑榜"),
    ("chart", "tv_chinese_best_weekly", "华语口碑剧集榜"),
    ("chart", "tv_global_best_weekly", "全球口碑剧集榜"),
    ("list", "1518184", "IMDb 电影 Top 250"),
    ("list", "41573512", "IMDb 剧集 Top 250"),
    ("list", "11324", "意外结局电影"),
    ("chart", "EC7I7ZDRA", "第97届奥斯卡"),
]

def valid_spec(kind, ident):
    return kind in ("list", "chart") and bool(re.fullmatch(
        r"[0-9]{1,16}" if kind == "list" else r"[A-Za-z0-9_]{1,64}", str(ident)))

def parse_link(url, title="自定义豆瓣片单"):
    u = urlparse(url)
    parts = u.path.strip("/").split("/")
    if (u.scheme != "https" or u.hostname not in ("www.douban.com", "movie.douban.com", "m.douban.com")
        or u.username or len(parts) != 2 or parts[0] not in ("doulist", "subject_collection")):
        return None
    k = "list" if parts[0] == "doulist" else "chart"
    return (k, parts[1], title[:100]) if valid_spec(k, parts[1]) else None

def popular_lists(page):
    marker = re.search(r"<h[23]\b[^>]*>\s*热门片单\s*</h[23]>", page, re.I)
    if not marker:
        return []
    section = re.split(r"<h[23]\b", page[marker.end():marker.end()+48000], maxsplit=1, flags=re.I)[0]
    result = {}
    for u, label in re.findall(r'<a\b[^>]*\bhref\s*=\s*["\']((?:https:)?//(?:www|m|movie)\.douban\.com/doulist/\d{1,16}/?(?:\?[^"\']*)?)["\'][^>]*>(.*?)</a\s*>', section, re.I|re.S):
        title = " ".join(html.unescape(re.sub(r"<[^>]+>", "", label)).split())
        spec = parse_link("https:"+u if u.startswith("//") else u, title)
        if spec and title:
            result[(spec[0], spec[1])] = spec
    return list(result.values())[:20]

def daily_order(items, day=None):
    day = day or datetime.date.today().isoformat()
    result = list(items)
    random.Random(day).shuffle(result)
    return result

def text(v):
    return v.strip() if isinstance(v, str) else ""

def integer(v):
    try:
        return int(v)
    except (ValueError, TypeError, OverflowError):
        return 0

def image(v):
    if not isinstance(v, str):
        return ""
    if v.startswith("//"):
        v = "https:" + v
    u = urlparse(v)
    host = u.hostname or ""
    if u.scheme not in ("http", "https") or u.username or not (host == "doubanio.com" or host.endswith(".doubanio.com")):
        return ""
    return "https:" + v.split(":", 1)[1]

def mapping(v):
    return v if isinstance(v, dict) else {}

def normalize(raw, fallback="movie"):
    raw = mapping(raw)
    item = mapping(raw.get("target")) or raw
    kind = text(raw.get("target_type")) or text(item.get("type")) or fallback
    ident = str(item.get("id", ""))
    title = text(item.get("title"))
    if kind not in ("movie", "tv") or not re.fullmatch(r"\d{1,16}", ident) or not title:
        return None
    genres = [x for x in item.get("genres", []) if isinstance(x, str)] if isinstance(item.get("genres"), list) else []
    if "情色" in genres:
        return None
    subtitle = text(item.get("card_subtitle"))
    year = integer(item.get("year")) or integer(subtitle.split("/")[0].strip())
    year = year if 1880 <= year <= 2100 else 0
    pic = mapping(item.get("pic"))
    poster = next((u for u in (image(pic.get("large")), image(pic.get("normal")), image(item.get("cover_url")), image(item.get("cover")), image(mapping(item.get("cover")).get("url"))) if u), "")
    try:
        score = float(mapping(item.get("rating")).get("value") or item.get("rate") or 0)
    except (ValueError, TypeError):
        score = 0
    return dict(id=ident, kind=kind, title=title[:300], original=text(item.get("original_title")),
                year=year, plot=text(item.get("intro")), genres=genres[:20],
                rating=score if 0 < score <= 10 else 0, poster=poster, fanart="", clearlogo="")

def landscape_photos(data):
    candidates = []
    for row in mapping(data).get("photos", []):
        im = mapping(mapping(row).get("image"))
        p = mapping(im.get("large"))
        w, h = integer(p.get("width")), integer(p.get("height"))
        u = image(p.get("url"))
        if u and not im.get("is_animated") and w >= 1280 and h >= 720 and 1.5 <= w/h <= 2.4:
            candidates.append((min(w,1920)-abs(w/h-16/9)*200, u))
    return list(dict.fromkeys(u for _,u in sorted(candidates, reverse=True)))[:5]

def name_key(v):
    return "".join(c for c in unicodedata.normalize("NFKC", text(v)).casefold() if c.isalnum())

def match_library(item, rows):
    exact = []
    names = {name_key(item.get("title")), name_key(item.get("original"))} - {""}
    for row in rows:
        ids = mapping(row.get("uniqueid"))
        if str(ids.get("douban", "")) == item["id"]:
            exact.append(row)
    if exact:
        return exact[0] if len(exact) == 1 else None
    # Do not guess when year is missing, or when different editions share a name.
    if not item.get("year"):
        return None
    matches = [row for row in rows if integer(row.get("year")) == item["year"] and
               names.intersection({name_key(row.get("title")),name_key(row.get("originaltitle"))})]
    return matches[0] if len(matches) == 1 else None

def playable_file(path):
    if not isinstance(path, str) or not path or "|" in path:
        return False
    p = urlparse(path)
    if p.scheme in ("http", "https"):
        # User-managed Kodi library, not links extracted from websites.
        return not p.username and bool(p.hostname) and not any(x in p.hostname.lower() for x in ("pan.baidu.", "aliyundrive.", "alipan.", "quark.cn", "115.com"))
    return p.scheme in ("", "file", "smb", "nfs", "special") or bool(re.match(r"^[A-Za-z]:[\\/]", path))

class RestrictedRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if urlparse(newurl).scheme != "https" or urlparse(newurl).hostname != urlparse(req.full_url).hostname:
            raise ValueError("Unexpected metadata redirect")
        return super().redirect_request(req, fp, code, msg, headers, newurl)

def fetch(url, referer):
    if urlparse(url).scheme != "https" or urlparse(url).hostname not in ("m.douban.com", "movie.douban.com", "api.themoviedb.org"):
        raise ValueError("Unapproved metadata endpoint")
    req = Request(url, headers={"User-Agent":"PandaKodi/0.1 (Kodi metadata client)", "Referer":referer,
                               "Accept":"application/json, text/html"})
    with build_opener(RestrictedRedirect()).open(req, timeout=7) as response:
        body = response.read(2*1024*1024+1)
        if len(body) > 2*1024*1024:
            raise ValueError("Response too large")
        return body.decode("utf-8")

class Catalog:
    def __init__(self, db, getter=fetch, tmdb_key=""):
        self.db, self.getter, self.tmdb_key = db, getter, tmdb_key.strip()
        with sqlite3.connect(db, timeout=5) as c:
            c.execute("CREATE TABLE IF NOT EXISTS cache (key TEXT PRIMARY KEY, stamp REAL NOT NULL, value TEXT NOT NULL)")

    def cached(self, key, ttl, load, stale=True):
        with sqlite3.connect(self.db, timeout=5) as c:
            old = c.execute("SELECT stamp,value FROM cache WHERE key=?", (key,)).fetchone()
        if old and time.time()-old[0] < ttl:
            return json.loads(old[1])
        try:
            data = load()
        except Exception:
            if old and stale:
                return json.loads(old[1])
            raise
        with sqlite3.connect(self.db, timeout=5) as c:
            c.execute("INSERT OR REPLACE INTO cache VALUES (?,?,?)",(key,time.time(),json.dumps(data,ensure_ascii=False)))
            c.execute("DELETE FROM cache WHERE stamp < ?", (time.time()-45*86400,))
        return data

    def api(self, path, params=None, ttl=86400):
        url = BASE+path+"?"+urlencode(params or {})
        return self.cached(url, ttl, lambda: json.loads(self.getter(url,"https://movie.douban.com/explore")))

    def subject(self, kind, ident):
        if kind not in ("movie", "tv") or not re.fullmatch(r"\d{1,16}",ident):
            raise ValueError("Bad subject")
        item = normalize(self.api(kind+"/"+ident),kind)
        return item if item and item["id"] == ident else None

    def collection(self, kind, ident, start=0):
        if not valid_spec(kind,ident) or not 0<=start<=10000:
            raise ValueError("Bad collection")
        params = dict(start=start,count=12,items_only=1,for_mobile=1,updated_at="",type_tag="")
        if ident == "EC7I7ZDRA" and kind == "chart":
            params["type"]="rank"
        data = self.api(("doulist/" if kind=="list" else "subject_collection/")+ident+"/items",params)
        rows = data.get("items" if kind=="list" else "subject_collection_items")
        if not isinstance(rows,list):
            raise ValueError("Missing collection data")
        items = {}
        for row in rows:
            row = mapping(row)
            if kind == "list":
                target = mapping(row.get("target"))
                typ = text(target.get("type")) or text(row.get("target_type")) or text(row.get("type"))
                tid = str(row.get("target_id") or target.get("id") or "")
                if typ not in ("movie","tv") or not re.fullmatch(r"\d{1,16}",tid):
                    continue
                item = normalize(target,typ) if target else None
                if not item or item["id"] != tid:
                    try: item = self.subject(typ,tid)
                    except Exception: continue
            else:
                item = normalize(row)
            if item:
                items[item["id"]] = item
        nxt = start+len(rows)
        total=integer(data.get("total"))
        return list(items.values()), nxt if rows and nxt<=10000 and (nxt<total if total else len(rows)>=12) else None

    def spotlight(self):
        data = self.api("subject_collection/movie_real_time_hotest/items", {"start":0,"count":14}, ttl=600)
        candidates = [item for row in data.get("subject_collection_items",[]) for item in [normalize(row)] if item and item["kind"]=="movie"]
        return daily_order(list({i["id"]:i for i in candidates}.values())[:10])

    def collections(self):
        try:
            page = self.cached("popular-html",86400,lambda:self.getter("https://movie.douban.com/","https://movie.douban.com/"))
            discovered = popular_lists(page)
        except Exception:
            discovered = []
        ordered = daily_order(discovered)[:5] + daily_order(PRESETS)
        return list({(x[0],x[1]):x for x in ordered}.values())[:8]

    def art(self,item):
        """Artwork from TMDB (optional) and verified landscape photos, no guessed poster enlargement."""
        key = "art:"+item["kind"]+":"+item["id"]+":"+hashlib.sha256(self.tmdb_key.encode()).hexdigest()[:12]
        def load():
            result={}
            if re.fullmatch(r"[0-9a-fA-F]{32}",self.tmdb_key) and item.get("year"):
                try:
                    result.update(self.tmdb_art(item))
                except Exception:
                    pass
            if not result.get("fanart"):
                try:
                    photos=landscape_photos(self.api(item["kind"]+"/"+item["id"]+"/photos",{"count":8}))
                    if photos: result["fanart"]=photos[0]
                except Exception:
                    pass
            return result
        return self.cached(key, 86400,load)

    def tmdb_art(self,item):
        kind=item["kind"]
        def get(path,params):
            q=dict(params,api_key=self.tmdb_key)
            return json.loads(self.getter(TMDB+path+"?"+urlencode(q),"https://www.themoviedb.org/"))
        dates="release_date" if kind=="movie" else "first_air_date"
        label="title" if kind=="movie" else "name"
        original="original_title" if kind=="movie" else "original_name"
        names={name_key(item["title"]),name_key(item["original"])}-{""}
        data=get("search/"+kind,{"query":item["title"],"language":"zh-CN","include_adult":"false",
                                ("year" if kind=="movie" else "first_air_date_year"):item["year"]})
        matches=[r for r in data.get("results",[]) if integer(text(r.get(dates))[:4])==item["year"] and
                 names.intersection({name_key(r.get(label)),name_key(r.get(original))}) and not r.get("adult")]
        if len(matches)!=1 or integer(matches[0].get("id"))<=0:
            return {}
        pictures=get(kind+"/"+str(matches[0]["id"])+"/images",{"include_image_language":"zh,en,null"})
        def path(row):
            p=text(row.get("file_path"))
            return "https://image.tmdb.org/t/p/original"+p if re.fullmatch(r"/[A-Za-z0-9_.-]+\.(?:jpg|jpeg|png|webp|svg)",p,re.I) else ""
        backgrounds=[r for r in pictures.get("backdrops",[]) if integer(r.get("width"))>=1280 and integer(r.get("height"))>=720 and 1.5<=integer(r["width"])/integer(r["height"])<=2.4 and not r.get("iso_639_1") and path(r)]
        logos=[r for r in pictures.get("logos",[]) if text(r.get("file_path")).lower().endswith(".png") and integer(r.get("width"))>=300 and path(r)]
        result={}
        if backgrounds: result["fanart"]=path(max(backgrounds,key=lambda r:(integer(r.get("width")),r.get("vote_average") or 0)))
        if logos: result["clearlogo"]=path(max(logos,key=lambda r:(r.get("iso_639_1")=="zh",r.get("iso_639_1")=="en",integer(r.get("width")))))
        return result
