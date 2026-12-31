import json, os, re, subprocess, sys, time, urllib.request
PKG = "org.schabi.newpipe.sync"
def adb(*a):
    r = subprocess.run(["adb", *a], capture_output=True); return (r.stdout + r.stderr).decode(errors="replace")
def sh(c): return adb("shell", c)
def nodes():
    sh("rm -f /sdcard/u.xml; uiautomator dump /sdcard/u.xml")
    return re.findall(r"<node [^>]*>", sh("cat /sdcard/u.xml 2>/dev/null"))
def attr(n, k): return re.search(rf' {k}="([^"]*)"', n).group(1)
def texts(): return [attr(n, "text") for n in nodes() if attr(n, "text")]
def fail(m): print("screen:", texts()); print(sh("logcat -d | grep -E 'ProfileSync|AndroidRuntime' | tail -30")); sys.exit("FAILED: " + m)
def tap(key, pattern, wait=40):
    end = time.time() + wait
    while time.time() < end:
        for n in nodes():
            if re.fullmatch(pattern, attr(n, key), re.I):
                x1, y1, x2, y2 = map(int, re.findall(r"\d+", attr(n, "bounds")))
                sh(f"input tap {(x1+x2)//2} {(y1+y2)//2}"); time.sleep(1); return
        time.sleep(1)
    fail("not found: " + pattern)
def wait_text(pattern, wait=40):
    end = time.time() + wait
    while time.time() < end:
        for t in texts():
            if re.search(pattern, t): return t
        time.sleep(1)
    fail("no text " + pattern)
server = subprocess.Popen(["node", "syncServer/src/main.mjs"], stdout=subprocess.PIPE, text=True,
                          env={**os.environ, "NEWPIPE_SYNC_LAN_PORT": "8788", "NEWPIPE_SYNC_DATA": "/tmp/sync"})
print(server.stdout.readline().strip()); line = server.stdout.readline().strip(); print(line)
code = line.split()[-1]
def api(path, body=None, token=None):
    q = urllib.request.Request("http://127.0.0.1:8787/api/v1/" + path, json.dumps(body).encode() if body else None,
                               {"Content-Type": "application/json", **({"Authorization": "Bearer " + token} if token else {})})
    return json.load(urllib.request.urlopen(q))
token = api("register", {"username": "me", "password": "correcthorse", "device": "test"})["token"]
q = urllib.request.Request("http://127.0.0.1:8787/api/v1/profile", json.dumps({"baseRevision": 0, "device": "test", "profile": {
    "schema": 1, "subscriptions": [{"serviceId": 0, "url": "https://www.youtube.com/channel/UCtest", "name": "Synced channel"}],
    "remotePlaylists": [], "localPlaylists": [{"id": "p1", "name": "Synced playlist", "streams": []}]}}).encode(),
    {"Content-Type": "application/json", "Authorization": "Bearer " + token}, method="PUT")
print("server has", json.load(urllib.request.urlopen(q)))
adb("root"); time.sleep(4); adb("wait-for-device"); print(adb("install", "app-sync.apk"))
sh(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS")
sh(f"am start -n {PKG}/org.schabi.newpipe.MainActivity"); time.sleep(12)
sh(f"am start -n {PKG}/org.schabi.newpipe.settings.SettingsActivity"); time.sleep(3)
tap("text", "Online profile"); tap("text", "Sign in")
for field, value in (("server", "10.0.2.2"), ("username", "me"), ("password", "correcthorse")):
    tap("resource-id", f"{PKG}:id/profile_{field}"); sh(f"input text {value}"); time.sleep(1)
if "mInputShown=true" in sh("dumpsys input_method"): sh("input keyevent BACK"); time.sleep(1)
tap("resource-id", "android:id/button1")
question = wait_text("check code"); print("app asks:", repr(question))
if code not in question: fail("another code than the server's " + code)
tap("resource-id", "android:id/button1")
print("app:", wait_text("Last sync:", 60)); print("screen:", texts())
for _ in range(20):
    names = sh(f"sqlite3 /data/data/{PKG}/databases/newpipe.db 'select name from subscriptions; select name from playlists'").split("\n")
    if "Synced channel" in [n.strip() for n in names]: break
    time.sleep(1)
print("on the device:", names)
if not {"Synced channel", "Synced playlist"} <= {n.strip() for n in names}: fail("nothing arrived")
sh(f"am force-stop {PKG}"); server.terminate(); server.wait()
server = subprocess.Popen(["node", "syncServer/src/main.mjs"], env={**os.environ, "NEWPIPE_SYNC_LAN_PORT": "8788", "NEWPIPE_SYNC_DATA": "/tmp/other"})
time.sleep(2); sh(f"am start -n {PKG}/org.schabi.newpipe.MainActivity"); time.sleep(8)
sh(f"am start -n {PKG}/org.schabi.newpipe.settings.SettingsActivity"); time.sleep(3); tap("text", "Online profile")
print("with another server:", wait_text("last sync failed", 60)); server.terminate()
print("PASSED")
