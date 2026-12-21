"""First-run setup of the throwaway Jellyfin: user shots/shots, one film library. Usage: setup.py <port> <media dir>"""
import json, sys, time, urllib.request, urllib.error, urllib.parse
BASE, MEDIA = f"http://127.0.0.1:{sys.argv[1]}", sys.argv[2]
AUTH = 'MediaBrowser Client="shots", Device="shots", DeviceId="shots", Version="1"'
def call(method, path, body=None, token=None):
    head = {"Authorization": AUTH + (f', Token="{token}"' if token else ""), "Content-Type": "application/json"}
    r = urllib.request.Request(BASE + path, None if body is None else json.dumps(body).encode(), head, method=method)
    with urllib.request.urlopen(r, timeout=60) as a:
        data = a.read(); return json.loads(data) if data and data[:1] in b"{[" else data
def until(what, f, limit=180):
    end = time.time() + limit
    while time.time() < end:
        try:
            if v := f(): return v
        except (OSError, urllib.error.HTTPError): pass
        time.sleep(1)
    sys.exit(f"timed out: {what}")
until("startup", lambda: call("GET", "/Startup/User"))
call("POST", "/Startup/Configuration", {"UICulture": "en-US", "MetadataCountryCode": "US", "PreferredMetadataLanguage": "en"})
call("GET", "/Startup/User")
call("POST", "/Startup/User", {"Name": "shots", "Password": "shots"})
call("POST", "/Startup/Complete")
who = call("POST", "/Users/AuthenticateByName", {"Username": "shots", "Pw": "shots"}); token = who["AccessToken"]
options = {"LibraryOptions": {"EnableInternetProviders": False, "PathInfos": [{"Path": MEDIA}],
           "TypeOptions": [{"Type": "Movie", "MetadataFetchers": [], "ImageFetchers": []}]}}
call("POST", "/Library/VirtualFolders?" + urllib.parse.urlencode({"name": "Films", "collectionType": "movies", "refreshLibrary": "true"}), options, token)
asked = [time.time()]
def film():
    # A scan that ran before the folder was in place finds nothing: ask again every 20 s.
    if time.time() - asked[0] > 20: asked[0] = time.time(); call("POST", "/Library/Refresh", token=token)
    i = call("GET", f"/Items?userId={who['User']['Id']}&recursive=true&includeItemTypes=Movie&fields=MediaStreams", token=token)["Items"]
    return i and i[0].get("MediaStreams") and i[0]
try: f = until("film", film)
except SystemExit:
    print(call("GET", "/Library/VirtualFolders", token=token), call("GET", f"/Items?userId={who['User']['Id']}&recursive=true", token=token)); raise
print(f["Name"], f["Id"], [(s["Type"], s.get("Language"), s.get("IsExternal")) for s in f["MediaStreams"]])
