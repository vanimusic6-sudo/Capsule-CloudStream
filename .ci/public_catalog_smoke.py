import json, urllib.request, urllib.parse
def get(root, params=None):
    url=root+("?" + urllib.parse.urlencode(params) if params else "")
    req=urllib.request.Request(url, headers={"User-Agent":"CapsuleOnline/0.9 (https://github.com/vanimusic6-sudo/Capsule-CloudStream)", "Accept":"application/json"})
    with urllib.request.urlopen(req, timeout=20) as response:
        return json.load(response)
wiki="https://www.wikidata.org/w/api.php"
r=get(wiki,{"action":"wbgetentities","ids":"Q25188","props":"labels|descriptions|claims","languages":"ru|en","format":"json","formatversion":"2"})
assert "P4947" in r["entities"]["Q25188"]["claims"]
r=get(wiki,{"action":"query","list":"search","srnamespace":"0","srlimit":"12","srsearch":"haswbstatement:P31=Q11424 Inception","srprop":"","format":"json","formatversion":"2"})
assert any(x["title"]=="Q25188" for x in r["query"]["search"])
r=get("https://api.tvmaze.com/shows",{"page":0})
assert r and r[0]["id"]>0
r=get("https://api.tvmaze.com/search/shows",{"q":"The Office"})
assert r and r[0]["show"]["id"]>0
r=get("https://api.tvmaze.com/shows/1",{"embed":"episodes"})
assert r["_embedded"]["episodes"]
print("Public catalog API smoke checks passed")
