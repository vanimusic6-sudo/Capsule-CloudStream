"""Build a bounded public metadata snapshot; no private credentials or stream URLs."""
import base64, concurrent.futures, json, pathlib, time, urllib.parse, urllib.request
UA="CapsuleOnline/0.11 (https://github.com/vanimusic6-sudo/Capsule-CloudStream)"
WIKI="https://www.wikidata.org/w/api.php"
def get(url, params):
    url += "?" + urllib.parse.urlencode(params)
    for attempt in range(3):
        try:
            req=urllib.request.Request(url,headers={"User-Agent":UA,"Accept":"application/json"})
            with urllib.request.urlopen(req,timeout=20) as response:
                payload=response.read(4_000_001)
                if len(payload)>4_000_000: raise ValueError("Response too large")
                return json.loads(payload)
        except ValueError:
            raise
        except Exception:
            if attempt==2: raise
            time.sleep(2*(attempt+1))
def wiki(params):
    return get(WIKI,dict(format="json",formatversion="2",**params))
def films(genre):
    q="haswbstatement:P31=Q11424"+(" haswbstatement:P136="+genre if genre else "")
    ids=[x["title"] for x in wiki(dict(action="query",list="search",srnamespace="0",srlimit="24",srsearch=q,srprop=""))["query"]["search"]]
    ids=[x for x in ids if x.startswith("Q") and x[1:].isdigit()]
    if not ids: return []
    # Each response has the original byte limit; split only oversized requests.
    def batch(part):
        try:
            return wiki(dict(action="wbgetentities",ids="|".join(part),props="labels|claims",languages="ru|en"))["entities"]
        except ValueError as exc:
            if str(exc)!="Response too large": raise
            if len(part)==1:
                print("Skipping oversized public entity",part[0])
                return {}
            mid=len(part)//2
            return {**batch(part[:mid]),**batch(part[mid:])}
    entities={}
    for start in range(0,len(ids),4):
        entities.update(batch(ids[start:start+4]))
    result=[]
    for key in ids:
        e=entities.get(key,{})
        labels=e.get("labels",{})
        name=(labels.get("ru") or labels.get("en") or {}).get("value")
        if not name: continue
        def vals(prop):
            return [c.get("mainsnak",{}).get("datavalue",{}).get("value") for c in e.get("claims",{}).get(prop,[]) if c.get("rank")!="deprecated"]
        if not any(isinstance(v,dict) and v.get("id")=="Q11424" for v in vals("P31")):continue
        if genre and not any(isinstance(v,dict) and v.get("id")==genre for v in vals("P136")):continue
        year=None
        for v in vals("P577"):
            if isinstance(v,dict):
                x=v.get("time","").lstrip("+")[:4]
                if x.isdigit() and 1880<=int(x)<=2100: year=int(x);break
        result.append(dict(source="wiki",id=key,name=name[:300],year=year))
    return result[:12]
def shows():
    raw=get("https://api.tvmaze.com/shows",{"page":"0"})
    rows=[]
    for s in raw:
        if not s.get("name") or not isinstance(s.get("id"),int) or s["id"]<=0:continue
        poster=(s.get("image") or {}).get("medium")
        if not isinstance(poster,str) or urllib.parse.urlsplit(poster).hostname!="static.tvmaze.com" or not poster.startswith("https://"):poster=None
        year=(s.get("premiered") or "")[:4]
        rows.append(dict(source="maze",id=str(s["id"]),name=s["name"][:300],year=int(year) if year.isdigit() else None,poster=poster,genres=s.get("genres") or [],rating=(s.get("rating") or {}).get("average")))
    return rows
groups={"movie":None,"movie_action":"Q188473","movie_comedy":"Q157443","movie_scifi":"Q471839","movie_animation":"Q202866","movie_thriller":"Q2484376","movie_documentary":"Q93204"}
with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
    futures={key:pool.submit(films,genre) for key,genre in groups.items()}
    tv=pool.submit(shows)
    data={}
    for key,f in futures.items():
        data[key]=f.result()
        print(key,len(data[key]))
    rows=tv.result()
data["tv"]=rows[:24]
data["tv_top"]=sorted([r for r in rows if isinstance(r["rating"],(int,float))],key=lambda r:r["rating"],reverse=True)[:24]
for k,g in {"tv_drama":"Drama","tv_comedy":"Comedy","tv_crime":"Crime","tv_scifi":"Science-Fiction","tv_action":"Action","tv_mystery":"Mystery"}.items():
    data[k]=[r for r in rows if g in r["genres"]][:24]
# Do not fake missing genres. Require at least a dozen independent, nonempty shelves.
usable={k:v for k,v in data.items() if len(v)>=3}
assert len(usable)>=12, "Too few verified independent sections: "+str(list(usable))
encoded=base64.b64encode(json.dumps(usable,ensure_ascii=False,separators=(",",":")).encode()).decode()
chunks=[encoded[i:i+8000] for i in range(0,len(encoded),8000)]
target=pathlib.Path("CapsuleOnline/build/generated/catalog/com/capsule/online/SeedData.kt")
target.parent.mkdir(parents=True,exist_ok=True)
target.write_text("package com.capsule.online\ninternal object SeedData { val encoded = listOf(\n"+",\n".join(json.dumps(x) for x in chunks)+"\n).joinToString(\"\") }\n")
print("Verified snapshot shelves:",len(usable),"cards:",sum(map(len,usable.values())))
