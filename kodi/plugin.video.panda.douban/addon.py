# SPDX-License-Identifier: GPL-2.0-or-later
import os
import sys
import json
from concurrent.futures import ThreadPoolExecutor
from urllib.parse import urlencode, parse_qs
import xbmc
import xbmcaddon
import xbmcgui
import xbmcplugin
import xbmcvfs
from resources.lib.core import Catalog, parse_link, valid_spec, match_library, playable_file

ADDON=xbmcaddon.Addon()
HANDLE=int(sys.argv[1])
BASE=sys.argv[0]
PARAMS={k:v[-1] for k,v in parse_qs(sys.argv[2][1:]).items()}
PROFILE=xbmcvfs.translatePath(ADDON.getAddonInfo("profile"))
os.makedirs(PROFILE,exist_ok=True)
CAT=Catalog(os.path.join(PROFILE,"catalog.sqlite3"),tmdb_key=ADDON.getSetting("tmdb_key"))

def route(**kw):
    return BASE+"?"+urlencode(kw)

def directory(title,**kw):
    li=xbmcgui.ListItem(label=title)
    xbmcplugin.addDirectoryItem(HANDLE,route(**kw),li,True)

def rpc(method, params=None):
    response=json.loads(xbmc.executeJSONRPC(json.dumps({"jsonrpc":"2.0","id":1,"method":method,"params":params or {}})))
    if "error" in response: return {}
    return response.get("result",{})

def library(kind):
    key="movies" if kind=="movie" else "tvshows"
    method="VideoLibrary.GetMovies" if kind=="movie" else "VideoLibrary.GetTVShows"
    return rpc(method,{"properties":["title","originaltitle","year","uniqueid","art"]}).get(key,[])

def media_item(item, local=None):
    li=xbmcgui.ListItem(label=item["title"])
    tag=li.getVideoInfoTag()
    tag.setTitle(item["title"])
    tag.setMediaType("movie" if item["kind"]=="movie" else "tvshow")
    if item["year"]: tag.setYear(item["year"])
    if item["plot"]: tag.setPlot(item["plot"])
    if item["genres"]: tag.setGenres(item["genres"])
    if item["rating"]: tag.setRating(item["rating"])
    if item["original"]: tag.setOriginalTitle(item["original"])
    tag.setUniqueIDs({"douban":item["id"]})
    art={"poster":item["poster"],"thumb":item["poster"],"fanart":item["fanart"],"clearlogo":item["clearlogo"]}
    if local:
        art.update({k:v for k,v in local.get("art",{}).items() if v})
    li.setArt({k:v for k,v in art.items() if v})
    return li

def display(items, with_art=True):
    # No automatic external player resolver; only match the user's indexed library.
    libs={kind:library(kind) for kind in {item["kind"] for item in items}}
    pairs=[(item,match_library(item,libs[item["kind"]])) for item in items]
    def enrich(pair):
        item,local=pair
        item=dict(item)
        if with_art and not (local or {}).get("art",{}).get("fanart"):
            try: item.update(CAT.art(item))
            except Exception: pass
        return item,local
    # Bounded requests; Kodi's widget paths may be refreshed independently.
    with ThreadPoolExecutor(max_workers=3) as executor:
        pairs=list(executor.map(enrich,pairs))
    rows=[]
    for item, local in pairs:
        li=media_item(item,local)
        if local and item["kind"]=="movie":
            li.setProperty("IsPlayable","true")
            path=route(mode="play",kind="movie",dbid=local["movieid"])
            folder=False
        elif local and item["kind"]=="tv":
            path=route(mode="episodes",dbid=local["tvshowid"])
            folder=True
        else:
            path=route(mode="details",kind=item["kind"],id=item["id"])
            folder=True
        rows.append((path,li,folder))
    xbmcplugin.addDirectoryItems(HANDLE,rows,len(rows))
    xbmcplugin.setContent(HANDLE,"movies" if items and all(i["kind"]=="movie" for i in items) else "videos")

def play(kind,dbid):
    method,key=("VideoLibrary.GetMovieDetails","moviedetails") if kind=="movie" else ("VideoLibrary.GetEpisodeDetails","episodedetails")
    value=rpc(method,{("movieid" if kind=="movie" else "episodeid"):dbid,"properties":["file"]}).get(key,{})
    path=value.get("file","")
    success=playable_file(path)
    xbmcplugin.setResolvedUrl(HANDLE,success,xbmcgui.ListItem(path=path if success else ""))
    if not success:
        xbmcgui.Dialog().notification("Panda","没有可用的媒体库直连文件")

def episodes(dbid):
    rows=rpc("VideoLibrary.GetEpisodes",{"tvshowid":dbid,"properties":["title","season","episode","art"],"sort":{"method":"episode"}}).get("episodes",[])
    xbmcplugin.setContent(HANDLE,"episodes")
    for row in rows:
        li=xbmcgui.ListItem(label="S%02dE%02d · %s"%(row.get("season",0),row.get("episode",0),row.get("title","")))
        tag=li.getVideoInfoTag()
        tag.setTitle(row.get("title",""))
        tag.setMediaType("episode")
        tag.setSeason(row.get("season",0))
        tag.setEpisode(row.get("episode",0))
        li.setArt(row.get("art",{}))
        li.setProperty("IsPlayable","true")
        xbmcplugin.addDirectoryItem(HANDLE,route(mode="play",kind="episode",dbid=row["episodeid"]),li,False)

def collection(kind,ident,title,start=0):
    if not valid_spec(kind,ident):
        raise ValueError("Bad list")
    items,nxt=CAT.collection(kind,ident,start)
    xbmcplugin.setPluginCategory(HANDLE,title)
    display(items)
    if nxt is not None: directory("下一页",mode="collection",kind=kind,id=ident,title=title,start=nxt)

def main():
    mode=PARAMS.get("mode","")
    if mode=="play":
        if PARAMS.get("kind") not in ("movie","episode"): raise ValueError("Bad media type")
        play(PARAMS["kind"],int(PARAMS["dbid"]))
        return
    if mode=="spotlight":
        display(CAT.spotlight())
    elif mode=="collections":
        for kind,ident,title in CAT.collections():
            directory(title,mode="collection",kind=kind,id=ident,title=title)
    elif mode=="slot":
        rows=CAT.collections()
        index=int(PARAMS.get("index","0"))
        if 0<=index<len(rows):
            kind,ident,title=rows[index]
            # Widget slots must contain only movies/TV items, not a pagination tile.
            xbmcplugin.setPluginCategory(HANDLE,title)
            display(CAT.collection(kind,ident)[0])
    elif mode=="collection":
        collection(PARAMS["kind"],PARAMS["id"],PARAMS.get("title","豆瓣片单"),int(PARAMS.get("start","0")))
    elif mode=="episodes":
        episodes(int(PARAMS["dbid"]))
    elif mode=="custom":
        url=xbmcgui.Dialog().input("输入豆瓣片单 URL")
        spec=parse_link(url) if url else None
        if spec: collection(*spec)
        elif url: xbmcgui.Dialog().notification("Panda","仅支持豆瓣公开片单链接")
    elif mode=="details":
        item=CAT.subject(PARAMS["kind"],PARAMS["id"])
        if item:
            xbmcgui.Dialog().textviewer(item["title"],(item.get("plot") or "暂无简介")+"\n\n未在 Kodi 媒体库中找到唯一匹配。请先添加有权访问的影片文件或直连资源。")
    else:
        directory("热门电影 · 每日随机10部",mode="spotlight")
        directory("每日豆瓣精选片单",mode="collections")
        for kind,ident,title in CAT.collections():
            directory(title,mode="collection",kind=kind,id=ident,title=title)
        directory("打开自定义豆瓣片单",mode="custom")
    xbmcplugin.endOfDirectory(HANDLE,succeeded=True,cacheToDisc=mode not in ("details","custom"))

if __name__=="__main__":
    try:
        main()
    except Exception as exc:
        # Exception strings can contain API keys; log only type.
        xbmc.log("Panda Douban: "+type(exc).__name__,xbmc.LOGWARNING)
        xbmcgui.Dialog().notification("Panda","数据暂时无法加载，请稍后重试")
        if PARAMS.get("mode")=="play":
            xbmcplugin.setResolvedUrl(HANDLE,False,xbmcgui.ListItem())
        else:
            xbmcplugin.endOfDirectory(HANDLE,succeeded=False)
