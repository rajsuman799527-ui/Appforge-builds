import json, os, sys, re, io, urllib.request, urllib.parse
from PIL import Image, ImageDraw, ImageFont

cfg = json.load(open(sys.argv[1], encoding="utf-8"))
RES = "app/src/main/res"
ASSETS = "app/src/main/assets/appforge"
os.makedirs(ASSETS, exist_ok=True)

def esc(s):
    return (s or "").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("'", "\\'").replace('"', '\\"')

def hexcolor(v, d):
    return v if isinstance(v, str) and re.match(r"^#[0-9a-fA-F]{6}$", v) else d

def fetch(url):
    req = urllib.request.Request(url, headers={"User-Agent": "AppForge-Builder"})
    return urllib.request.urlopen(req, timeout=40).read()

def fetch_image(url):
    if not url:
        return None
    try:
        return Image.open(io.BytesIO(fetch(url))).convert("RGBA")
    except Exception as e:
        print("::warning::Could not load image " + url + ": " + str(e))
        return None

b = cfg.get("branding", {})
name = cfg.get("name") or "My App"
pkg = cfg.get("packageName") or "com.appforge.app"
theme = hexcolor(b.get("themeColor"), "#4352EB")
adaptive_bg = hexcolor(b.get("adaptiveBg"), "#FFFFFF")
print("Preparing " + name + " (" + pkg + ")")

with open("appforge.properties", "w") as f:
    f.write("applicationId=%s\nversionCode=%d\nversionName=%s\n" % (pkg, int(cfg.get("versionCode") or 1), cfg.get("versionName") or "1.0.0"))

# ---- Push provider: exactly one per APK (OneSignal default keeps older projects unchanged) ----
push = cfg.get("push") or {}
provider = "beams" if (push.get("enabled") and push.get("provider") == "beams") else "onesignal"
with open("appforge.properties", "a") as f:
    f.write("pushProvider=%s\n" % provider)
if provider == "beams":
    bm = push.get("beams") or {}
    if not re.match(r"^[0-9a-fA-F-]{36}$", bm.get("instanceId") or ""):
        print("::error::Beams setup failed: the Pusher Beams Instance ID is missing or invalid.")
        sys.exit(1)
    try:
        gs = json.loads(fetch(bm.get("googleServicesUrl") or "").decode("utf-8"))
    except Exception as e:
        print("::error::Beams setup failed: could not download google-services.json: " + str(e))
        sys.exit(1)
    pkgs = [c.get("client_info", {}).get("android_client_info", {}).get("package_name") for c in gs.get("client", [])]
    if pkg not in pkgs:
        print("::error::Beams setup failed: google-services.json is for " + ", ".join([x for x in pkgs if x]) + " but this app is " + pkg + ". Add an Android app with this package name in Firebase and upload the new file.")
        sys.exit(1)
    json.dump(gs, open("app/google-services.json", "w", encoding="utf-8"))
    print("::notice::Pusher Beams enabled (Firebase project " + str(gs.get("project_info", {}).get("project_id")) + "). OneSignal is not included in this APK.")
elif push.get("enabled"):
    print("::notice::OneSignal push enabled.")

os.makedirs(os.path.join(RES, "values"), exist_ok=True)
open(os.path.join(RES, "values/strings.xml"), "w", encoding="utf-8").write('<?xml version="1.0" encoding="utf-8"?>\n<resources><string name="app_name">%s</string></resources>\n' % esc(name))
open(os.path.join(RES, "values/colors.xml"), "w").write('<?xml version="1.0" encoding="utf-8"?>\n<resources><color name="theme">%s</color><color name="ic_launcher_background">%s</color></resources>\n' % (theme, adaptive_bg))

# ---- Icons (all densities, round + adaptive) ----
icon = fetch_image(b.get("iconUrl"))
if icon is None:
    icon = Image.new("RGBA", (512, 512), theme)
    d = ImageDraw.Draw(icon)
    try:
        font = ImageFont.truetype("/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf", 280)
    except Exception:
        font = ImageFont.load_default(size=280)
    d.text((256, 256), name[:1].upper(), fill="white", font=font, anchor="mm")
icon = icon.resize((512, 512), Image.LANCZOS)
sizes = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
fg_sizes = {"mdpi": 108, "hdpi": 162, "xhdpi": 216, "xxhdpi": 324, "xxxhdpi": 432}
flat = Image.new("RGBA", (512, 512), adaptive_bg)
flat.alpha_composite(icon)
for dens, s in sizes.items():
    folder = os.path.join(RES, "mipmap-" + dens)
    os.makedirs(folder, exist_ok=True)
    flat.resize((s, s), Image.LANCZOS).save(os.path.join(folder, "ic_launcher.png"))
    small = flat.resize((s, s), Image.LANCZOS)
    mask = Image.new("L", (s, s), 0)
    ImageDraw.Draw(mask).ellipse((0, 0, s, s), fill=255)
    rnd = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    rnd.paste(small, (0, 0), mask)
    rnd.save(os.path.join(folder, "ic_launcher_round.png"))
    fs = fg_sizes[dens]
    inner = int(fs * 0.62)
    fg = Image.new("RGBA", (fs, fs), (0, 0, 0, 0))
    fg.alpha_composite(icon.resize((inner, inner), Image.LANCZOS), ((fs - inner) // 2, (fs - inner) // 2))
    fg.save(os.path.join(folder, "ic_launcher_foreground.png"))
anyd = os.path.join(RES, "mipmap-anydpi-v26")
os.makedirs(anyd, exist_ok=True)
xml = '<?xml version="1.0" encoding="utf-8"?>\n<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android"><background android:drawable="@color/ic_launcher_background"/><foreground android:drawable="@mipmap/ic_launcher_foreground"/></adaptive-icon>\n'
for n in ("ic_launcher.xml", "ic_launcher_round.xml"):
    open(os.path.join(anyd, n), "w").write(xml)

# ---- Splash ----
sp = b.get("splash") or {}
logo = fetch_image(sp.get("logoUrl")) or icon
logo.thumbnail((512, 512))
logo.save(os.path.join(ASSETS, "splash.png"))

# ---- Lottie (bundled locally: works with no internet) ----
LOTTIE_JS_URL = "https://cdnjs.cloudflare.com/ajax/libs/lottie-web/5.12.2/lottie.min.js"
def load_lottie(url, what):
    try:
        data = json.loads(fetch(url).decode("utf-8"))
        for k in ("v", "fr", "ip", "op", "w", "h", "layers"):
            if k not in data:
                raise Exception("missing " + k)
        return data
    except Exception as e:
        print("::error::Could not load the " + what + " Lottie file: " + str(e))
        sys.exit(1)
need_player = False
if sp.get("type") == "lottie" and sp.get("lottieUrl"):
    anim = load_lottie(sp["lottieUrl"], "startup")
    open(os.path.join(ASSETS, "splash_anim.js"), "w", encoding="utf-8").write("window.AF_ANIM=" + json.dumps(anim) + ";")
    px = {"small": "35vw", "medium": "55vw", "large": "75vw", "full": "100vw"}.get(sp.get("size"), "55vw")
    bg = hexcolor(sp.get("bg"), "#FFFFFF")
    tag = (sp.get("tagline") or "").replace("&", "&amp;").replace("<", "&lt;")
    loop = "true" if sp.get("loop", True) else "false"
    speed = float(sp.get("speed") or 1)
    html = ('<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">'
        '<style>html,body{margin:0;height:100%%;background:%s;overflow:hidden}body{display:flex;flex-direction:column;align-items:center;justify-content:center;font-family:sans-serif}'
        '#a{width:%s;height:%s;max-height:80vh}p{margin:12px 0 0;font-size:16px;opacity:.8;color:%s}</style></head><body><div id="a"></div>%s'
        '<script src="lottie.min.js"></script><script src="splash_anim.js"></script>'
        '<script>var x=lottie.loadAnimation({container:document.getElementById("a"),renderer:"svg",loop:%s,autoplay:true,animationData:window.AF_ANIM});x.setSpeed(%s);</script></body></html>') % (
        bg, px, px, "#111" if bg.upper() in ("#FFFFFF", "#F4F5F8") else "#fff", ("<p>" + tag + "</p>") if tag else "", loop, speed)
    open(os.path.join(ASSETS, "splash.html"), "w", encoding="utf-8").write(html)
    need_player = True
    print("::notice::Your startup Lottie file is included in this build.")
ol = (cfg.get("offline") or {}).get("lottie") or {}
if ol.get("url"):
    anim = load_lottie(ol["url"], "offline")
    open(os.path.join(ASSETS, "offline_anim.js"), "w", encoding="utf-8").write("window.AF_ANIM=" + json.dumps(anim) + ";")
    need_player = True
    print("::notice::Your offline Lottie file is included in this build.")
if need_player:
    try:
        js = fetch(LOTTIE_JS_URL)
        if len(js) < 50000:
            raise Exception("player file too small")
        open(os.path.join(ASSETS, "lottie.min.js"), "wb").write(js)
        print("Bundled lottie.min.js (" + str(len(js)) + " bytes) inside the APK")
    except Exception as e:
        print("::error::Could not bundle the Lottie player: " + str(e))
        sys.exit(1)

# ---- Manifest: permissions + deep links ----
f = cfg.get("features", {})
perms = []
if f.get("camera"): perms.append("android.permission.CAMERA")
if f.get("microphone"): perms += ["android.permission.RECORD_AUDIO", "android.permission.MODIFY_AUDIO_SETTINGS"]
if f.get("location"): perms += ["android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION"]
if f.get("vibration", True): perms.append("android.permission.VIBRATE")
if provider == "beams": perms.append("android.permission.POST_NOTIFICATIONS")
# ---- Native bridge (window.AppBridge): permissions for the enabled features ----
nat = cfg.get("native") or {}
bridge_on = bool(nat.get("bridge"))
use_usage = bridge_on and bool(nat.get("usageStats"))
if bridge_on and nat.get("notifications", True): perms.append("android.permission.POST_NOTIFICATIONS")
if use_usage: perms.append("android.permission.PACKAGE_USAGE_STATS")
for raw_perm in (nat.get("customPermissions") or [])[:30]:
    cp = str(raw_perm or "").strip()
    if not cp:
        continue
    full = cp if "." in cp else "android.permission." + cp.upper()
    if not re.match(r"^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)*$", full):
        print("::warning::Skipped invalid permission name: " + cp)
        continue
    perms.append(full)
# ---- Phase 3 native modules (bundled app files only): permissions they need, nothing more ----
p3_own = (cfg.get("offline") or {}).get("mode") == "html"
p3 = (nat.get("modules") or {}) if p3_own else {}
if p3.get("context") and p3.get("contextWifiName"):
    perms += ["android.permission.ACCESS_WIFI_STATE", "android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION"]
if p3.get("focus"):
    perms.append("android.permission.PACKAGE_USAGE_STATS")
perms = list(dict.fromkeys(perms))
lines = ['<uses-permission android:name="%s"%s/>' % (p, ' tools:ignore="ProtectedPermissions"' if p == "android.permission.PACKAGE_USAGE_STATS" else "") for p in perms]
if f.get("downloads", True):
    lines.append('<uses-permission android:name="android.permission.WRITE_EXTERNAL_STORAGE" android:maxSdkVersion="28"/>')
mpath = "app/src/main/AndroidManifest.xml"
m = open(mpath, encoding="utf-8").read()
m = m.replace("<!--AF_PERMISSIONS-->", "\n    ".join(lines))
host = urllib.parse.urlparse(cfg.get("url", "")).hostname or ""
deep = ""
if host and cfg.get("navigation", {}).get("deepLinks", True):
    deep = '<intent-filter android:autoVerify="true"><action android:name="android.intent.action.VIEW"/><category android:name="android.intent.category.DEFAULT"/><category android:name="android.intent.category.BROWSABLE"/><data android:scheme="https" android:host="%s"/></intent-filter>' % host
# Custom-scheme callback (<packageName>://...) so OAuth flows opened in a secure browser tab return to this APK.
deep += '<intent-filter><action android:name="android.intent.action.VIEW"/><category android:name="android.intent.category.DEFAULT"/><category android:name="android.intent.category.BROWSABLE"/><data android:scheme="%s"/></intent-filter>' % pkg.lower()
own_mode = (cfg.get("offline") or {}).get("mode") == "html"
mods = nat.get("modules") or {}
if own_mode and mods.get("launcher"):
    # Home app: HOME intent filter + package visibility for launchable apps only (no QUERY_ALL_PACKAGES).
    deep += '<intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.HOME"/><category android:name="android.intent.category.DEFAULT"/></intent-filter>'
    m = m.replace("<queries>", '<queries>\n        <intent><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent>', 1)
    print("::notice title=Native modules::Launcher module on: the app can be chosen as the home app.")
if own_mode and mods.get("store"):
    print("::notice title=Native modules::Storage module on: NativeBridge.storage keeps data in an on-device database.")
m = m.replace("<!--AF_DEEPLINKS-->", deep)
svc = ""
if provider == "beams":
    svc = '<service android:name=".BeamsMessagingService" android:exported="false"><intent-filter><action android:name="com.google.firebase.MESSAGING_EVENT"/></intent-filter></service>'
if p3.get("focus"):
    svc += '<service android:name=".FocusNotificationService" android:exported="true" android:label="@string/app_name" android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"><intent-filter><action android:name="android.service.notification.NotificationListenerService"/></intent-filter></service>'
    print("::notice title=Native modules::Focus module on: usage access and notification filtering (the user grants both in Android Settings).")
if p3.get("widgets"):
    svc += '<receiver android:name=".HomeWidget" android:exported="true" android:label="@string/app_name"><intent-filter><action android:name="android.appwidget.action.APPWIDGET_UPDATE"/></intent-filter><meta-data android:name="android.appwidget.provider" android:resource="@xml/af_widget_info"/></receiver>'
    print("::notice title=Native modules::Widgets module on: a home-screen widget is included.")
m = m.replace("<!--AF_SERVICES-->", svc)
open(mpath, "w", encoding="utf-8").write(m)

# ---- Injected JS / CSS ----
SHIM = """(function(){if(window.AppForge)return;var n=window.AppForgeNative;if(!n)return;
window.AppForge={isApp:true,
share:function(t,u){n.share(String(t||''),String(u||''))},
toast:function(m){n.toast(String(m))},
vibrate:function(ms){n.vibrate(Math.round(ms||200))},
openExternal:function(u){n.openExternal(String(u))},
getDeviceInfo:function(){return JSON.parse(n.getDeviceInfo())},
requestPermission:function(p){n.requestPermission(String(p))},
hasPermission:function(p){return n.hasPermission(String(p))},
saveFile:function(u,f){n.saveFile(String(u),String(f||''))},
setStatusBarColor:function(c){n.setStatusBarColor(String(c))},
getPushToken:function(){return n.getPushToken()},
beams:{
addInterest:function(i){return n.pushAddInterest(String(i))},
removeInterest:function(i){return n.pushRemoveInterest(String(i))},
getInterests:function(){try{return JSON.parse(n.pushGetInterests())}catch(e){return []}},
setUserId:function(id){return new Promise(function(res,rej){var k='c'+Date.now()+Math.random();window.__afCb=window.__afCb||{};window.__afCb[k]=function(ok,err){delete window.__afCb[k];ok?res():rej(new Error(err||'setUserId failed'))};n.pushSetUserId(String(id),k)})},
clearAllState:function(){n.pushClearUser()},
getStatus:function(){try{return JSON.parse(n.pushStatus())}catch(e){return {active:false}}}},
openSaved:function(u){n.openSaved(String(u||''))},
cache:{clear:function(){n.cacheClear()},size:function(){return n.cacheSize()},pages:function(){try{return JSON.parse(n.savedPages())}catch(e){return []}}},
retry:function(){n.retry()}};
try{window.dispatchEvent(new Event('appforgeready'))}catch(e){}})();"""

def guard(pattern, body):
    p = (pattern or "").strip()
    if p in ("", "*"):
        return body
    rx = "^" + ".*".join(re.escape(x) for x in p.split("*")) + "$"
    return "if (new RegExp(" + json.dumps(rx) + ").test(location.href)) {\n" + body + "\n}"

def css_js(css):
    return "(function(){var s=document.createElement('style');s.textContent=" + json.dumps(css) + ";(document.head||document.documentElement).appendChild(s);})();"

start, end = [SHIM], []
if bridge_on:
    try:
        start.append(open("scripts/appbridge.js", encoding="utf-8").read())
    except Exception as e:
        print("::error title=AppBridge::scripts/appbridge.js is missing - reinstall the template in Settings. " + str(e))
        sys.exit(1)
    print("::notice title=AppBridge::window.AppBridge is enabled in this build.")
for s in cfg.get("code", {}).get("snippets", []):
    if not s.get("enabled", True) or not (s.get("code") or "").strip():
        continue
    body = s["code"] if s.get("type") == "js" else css_js(s["code"])
    label = re.sub(r"[^A-Za-z0-9 _-]", "", s.get("name", ""))
    body = "try {\n" + body + "\n} catch (e) { console.error('AppForge snippet " + label + "', e); }"
    (start if s.get("runAt") == "start" else end).append(guard(s.get("urlPattern", ""), body))
open(os.path.join(ASSETS, "inject_start.js"), "w", encoding="utf-8").write("\n".join(start))
open(os.path.join(ASSETS, "inject_end.js"), "w", encoding="utf-8").write("\n".join(end))

# ---- Custom native code: uploaded Kotlin / Java plugins that implement AppPlugin ----
plugin_files = ((nat.get("plugins") or {}).get("files") or []) if bridge_on else []
if plugin_files:
    if len(plugin_files) > 10:
        print("::error title=Plugins::At most 10 plugin files are allowed.")
        sys.exit(1)
    CUSTOM_DIR = "app/src/main/java/com/appforge/shell/custom"
    os.makedirs(CUSTOM_DIR, exist_ok=True)
    registry, total_chars = [], 0
    for pf in plugin_files:
        fname = str(pf.get("name") or "")
        code = str(pf.get("code") or "")
        total_chars += len(code)
        if not re.match(r"^[A-Za-z][A-Za-z0-9_]{0,60}\.(kt|java)$", fname) or not code.strip() or len(code) > 60000 or total_chars > 200000:
            print("::error title=Plugins::Plugin file " + fname + " is invalid, empty or too large.")
            sys.exit(1)
        is_kt = fname.endswith(".kt")
        pkg_m = re.search(r"^\s*package\s+([A-Za-z0-9_.]+)", code, re.M)
        plugin_pkg = pkg_m.group(1) if pkg_m else "com.appforge.shell.custom"
        if not pkg_m:
            semi = "" if is_kt else ";"
            code = "package " + plugin_pkg + semi + "\nimport com.appforge.shell.AppPlugin" + semi + "\n" + code
        if is_kt:
            found = re.findall(r"\b(object|class)\s+([A-Za-z_][A-Za-z0-9_]*)[^{=\n]*:[^{\n]*\bAppPlugin\b", code)
        else:
            found = [("class", c_) for c_ in re.findall(r"\bclass\s+([A-Za-z_][A-Za-z0-9_]*)[^{]*\bimplements\b[^{]*\bAppPlugin\b", code)]
        for kind, cls in found:
            registry.append(plugin_pkg + "." + cls + ("" if kind == "object" else "()"))
        open(os.path.join(CUSTOM_DIR, fname), "w", encoding="utf-8").write(code)
    if not registry:
        print("::error title=Plugins::No class that implements AppPlugin was found in your plugin files.")
        sys.exit(1)
    open("app/src/main/java/com/appforge/shell/CustomPlugins.kt", "w", encoding="utf-8").write("package com.appforge.shell\n\nobject CustomPlugins {\n    val all: List<AppPlugin> = listOf(\n        " + ",\n        ".join(registry) + "\n    )\n}\n")
    print("::notice title=Plugins::" + str(len(plugin_files)) + " custom plugin file(s), " + str(len(registry)) + " plugin(s) registered.")

# ---- Bundled site (fully offline): crawl the website and pack it inside the APK ----
OFF = cfg.get("offline") or {}
if OFF.get("mode") == "bundled":
    import hashlib, time, mimetypes
    from concurrent.futures import ThreadPoolExecutor
    from html.parser import HTMLParser
    from urllib.parse import urlparse, urljoin, urldefrag

    OB = OFF.get("bundled") or {}
    if not OB.get("ownershipConfirmed"):
        print("::error title=Ownership not confirmed::Bundled site needs the ownership confirmation in the Offline step.")
        sys.exit(1)

    def bnum(v, lo, hi, d):
        try:
            v = int(v)
        except Exception:
            v = d
        return max(lo, min(hi, v))

    B_START_RAW = (OB.get("startUrl") or cfg.get("url") or "").strip()
    B_DIR = os.path.join(ASSETS, "site")
    os.makedirs(B_DIR, exist_ok=True)
    B_DEPTH = bnum(OB.get("depth"), 1, 5, 2)
    B_PAGES = bnum(OB.get("maxPages"), 1, 500, 100)
    B_MAX = bnum(OB.get("maxSizeMB"), 5, 150, 50) * 1024 * 1024
    B_EXT = OB.get("includeExternalAssets", True) is not False
    B_RENDER = bool(OB.get("renderJs"))
    B_FILE_CAP = 30 * 1024 * 1024
    B_DEADLINE = time.time() + 20 * 60
    B_BLOCK = re.compile(r"(google-analytics|googletagmanager|doubleclick|facebook\.net|connect\.facebook|hotjar|clarity\.ms|segment\.com|mixpanel|sentry\.io|onesignal|adsbygoogle)", re.I)
    B_SKIP_EXT = (".zip", ".apk", ".exe", ".dmg", ".iso", ".gz", ".rar", ".7z", ".mp4", ".mov", ".avi", ".mkv", ".tar")
    B_UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36 AppForge-Builder"

    def bclean(u):
        u = urldefrag((u or "").strip())[0]
        p = urlparse(u)
        path = urllib.parse.quote(p.path, safe="/:@!&()*+,;=~'%") or "/"
        query = urllib.parse.quote(p.query, safe="=&+,;:/?@!~*'()%") if p.query else ""
        return p.scheme.lower() + "://" + p.netloc.lower() + path + ("?" + query if query else "")

    def bkey(u):
        return u.split("://", 1)[-1]

    def bbare(h):
        return h[4:] if h.startswith("www.") else h

    def bhost(u):
        return (urlparse(u).netloc or "").lower()

    B_START = bclean(B_START_RAW)
    B_HOST = bbare(bhost(B_START))
    if not B_START.startswith("https://") or not B_HOST:
        print("::error title=Bundled site::The start URL must be a valid https:// address.")
        sys.exit(1)

    def bsame(u):
        return bbare(bhost(u)) == B_HOST

    def bresolve(base, ref):
        ref = (ref or "").strip()
        if not ref or ref.lower().startswith(("data:", "#", "javascript:", "mailto:", "tel:", "about:", "blob:", "sms:", "whatsapp:")):
            return None
        try:
            u = bclean(urljoin(base, ref))
        except Exception:
            return None
        return u if u.startswith(("http://", "https://")) else None

    class BLinks(HTMLParser):
        SKIP_REL = ("canonical", "alternate", "dns-prefetch", "preconnect", "author", "prev", "next", "search", "shortlink")

        def __init__(self):
            HTMLParser.__init__(self, convert_charrefs=True)
            self.pages, self.assets, self.css, self._style = [], [], [], False

        def handle_starttag(self, tag, attrs):
            a = dict(attrs)
            if tag in ("a", "area"):
                if a.get("href"):
                    self.pages.append(a["href"])
            elif tag == "link":
                rel = (a.get("rel") or "").lower()
                if a.get("href") and not any(r in rel for r in self.SKIP_REL):
                    self.assets.append(a["href"])
            elif tag in ("script", "img", "source", "audio", "video", "track", "embed", "input"):
                for k in ("src", "poster", "data-src", "data-poster"):
                    if a.get(k):
                        self.assets.append(a[k])
                for k in ("srcset", "data-srcset"):
                    for part in (a.get(k) or "").split(","):
                        tok = part.strip().split(" ")[0]
                        if tok:
                            self.assets.append(tok)
            if a.get("style"):
                self.css.append(a["style"])
            if tag == "style":
                self._style = True

        def handle_endtag(self, tag):
            if tag == "style":
                self._style = False

        def handle_data(self, data):
            if self._style:
                self.css.append(data)

    B_CSS_URL = re.compile(r"url\(\s*['\"]?([^'\")]+?)['\"]?\s*\)", re.I)
    B_CSS_IMP = re.compile(r"@import\s+['\"]([^'\"]+)['\"]", re.I)

    def bcss_refs(text):
        return B_CSS_URL.findall(text) + B_CSS_IMP.findall(text)

    def bfetch(u):
        try:
            req = urllib.request.Request(u, headers={"User-Agent": B_UA, "Accept": "*/*", "Accept-Language": "en"})
            with urllib.request.urlopen(req, timeout=25) as r:
                final = r.geturl()
                ctype = (r.headers.get("Content-Type") or "").split(";")[0].strip().lower()
                charset = r.headers.get_content_charset() or ""
                etag = r.headers.get("ETag") or ""
                lmod = r.headers.get("Last-Modified") or ""
                data = r.read(B_FILE_CAP + 1)
            if len(data) > B_FILE_CAP:
                return {"url": u, "err": "file is larger than 30 MB"}
            if not ctype or ctype == "application/octet-stream":
                ctype = mimetypes.guess_type(urlparse(final).path)[0] or ctype or "application/octet-stream"
            return {"url": u, "final": bclean(final), "ctype": ctype, "charset": charset, "data": data, "etag": etag, "lm": lmod}
        except Exception as e:
            return {"url": u, "err": str(e)[:120]}

    B_POOL = ThreadPoolExecutor(max_workers=8)
    b_manifest, b_fallback, b_failed = {}, {}, []
    b_st = {"total": 0, "files": 0, "pages": 0}
    b_meta = {"start": B_START, "etag": "", "lm": ""}

    def bsave(res):
        final, ctype = res["final"], res["ctype"]
        k = bkey(final)
        if k not in b_manifest:
            ext = {"text/javascript": ".js", "application/javascript": ".js", "text/html": ".html", "application/json": ".json", "image/jpeg": ".jpg", "image/svg+xml": ".svg"}.get(ctype) or mimetypes.guess_extension(ctype) or os.path.splitext(urlparse(final).path)[1][:8] or ".bin"
            name = hashlib.sha1(k.encode("utf-8")).hexdigest()[:20] + ext
            open(os.path.join(B_DIR, name), "wb").write(res["data"])
            entry = {"f": name, "m": ctype}
            if res["charset"]:
                entry["c"] = res["charset"]
            b_manifest[k] = entry
            b_st["total"] += len(res["data"])
            b_st["files"] += 1
            if b_st["total"] > B_MAX:
                print("::error title=Bundled site is too large::The site is bigger than your limit of " + str(B_MAX // (1024 * 1024)) + " MB. Raise the limit or lower the depth/pages in the Offline step.")
                sys.exit(1)
        entry = b_manifest[k]
        for u in (res["url"], final):
            kk = bkey(u)
            b_manifest.setdefault(kk, entry)
            b_fallback.setdefault(kk.split("?")[0], entry)
        return entry

    def btext(res):
        return res["data"].decode(res["charset"] or "utf-8", "ignore")

    def bfetch_assets(urls):
        pending = list(urls)
        while pending and time.time() < B_DEADLINE:
            batch = []
            for u in pending:
                if not u or bkey(u) in b_manifest or bkey(u) in b_seen_assets or B_BLOCK.search(u):
                    continue
                if not B_EXT and not bsame(u):
                    continue
                b_seen_assets.add(bkey(u))
                batch.append(u)
            pending = []
            for res in B_POOL.map(bfetch, batch):
                if "err" in res:
                    b_failed.append(res["url"] + "  (" + res["err"] + ")")
                    continue
                bsave(res)
                if res["ctype"] == "text/css":
                    for ref in bcss_refs(btext(res)):
                        r = bresolve(res["final"], ref)
                        if r:
                            pending.append(r)

    b_pw = {"tried": False, "mod": None}

    def bplaywright():
        if not b_pw["tried"]:
            b_pw["tried"] = True
            try:
                import subprocess
                try:
                    import playwright
                except ImportError:
                    subprocess.check_call([sys.executable, "-m", "pip", "install", "--quiet", "--break-system-packages", "playwright==1.47.0"])
                subprocess.check_call([sys.executable, "-m", "playwright", "install", "--with-deps", "chromium"])
                from playwright.sync_api import sync_playwright
                b_pw["mod"] = sync_playwright
            except Exception as e:
                print("::warning title=JavaScript rendering unavailable::" + str(e)[:150] + " - the pages are saved without JavaScript rendering.")
        return b_pw["mod"]

    def brender(urls):
        """Open each page in a real browser: collect the links it shows and every file it loads (scripts, JSON, images, fonts)."""
        out = {}
        sp = bplaywright()
        if not sp or not urls:
            return out
        try:
            with sp() as pw:
                browser = pw.chromium.launch(args=["--no-sandbox", "--disable-dev-shm-usage"])
                ctx = browser.new_context(user_agent=B_UA, viewport={"width": 412, "height": 915})
                for u in urls:
                    if time.time() > B_DEADLINE:
                        break
                    seen_resp = []
                    page = ctx.new_page()
                    page.on("response", lambda r, acc=seen_resp: acc.append(r))
                    links = []
                    try:
                        page.goto(u, wait_until="networkidle", timeout=30000)
                    except Exception:
                        pass
                    try:
                        page.wait_for_timeout(800)
                        page.evaluate("window.scrollTo(0, document.body.scrollHeight)")
                        page.wait_for_timeout(500)
                        links = page.eval_on_selector_all("a[href]", "els => els.map(e => e.href)")
                    except Exception:
                        pass
                    cap = []
                    for r in seen_resp:
                        try:
                            if r.request.method != "GET" or r.status != 200 or r.request.resource_type in ("document", "websocket", "eventsource", "ping"):
                                continue
                            ru = bclean(r.url)
                            if not ru.startswith(("http://", "https://")) or B_BLOCK.search(ru) or bkey(ru) in b_manifest:
                                continue
                            if not B_EXT and not bsame(ru):
                                continue
                            body = r.body()
                            if len(body) > B_FILE_CAP:
                                continue
                            hdr = r.headers.get("content-type") or ""
                            ct = hdr.split(";")[0].strip().lower() or mimetypes.guess_type(urlparse(ru).path)[0] or "application/octet-stream"
                            cm = re.search(r"charset=([A-Za-z0-9_-]+)", hdr)
                            cap.append({"url": ru, "final": ru, "ctype": ct, "charset": cm.group(1) if cm else "", "data": body})
                        except Exception:
                            pass
                    out[u] = {"links": links, "captured": cap}
                    page.close()
                browser.close()
        except Exception as e:
            print("::warning title=JavaScript rendering stopped::" + str(e)[:150])
        return out

    b_seen_assets, b_seen_pages = set(), {bkey(B_START)}
    level = [B_START]
    for depth in range(B_DEPTH + 1):
        if not level or time.time() > B_DEADLINE:
            break
        print("::group::Bundled site - level " + str(depth) + " (" + str(len(level)) + " pages)")
        nxt, assets_found = [], []
        level_results = list(B_POOL.map(bfetch, level))
        rend = {}
        if B_RENDER:
            rend = brender([r["final"] for r in level_results if "err" not in r and r["ctype"] in ("text/html", "application/xhtml+xml") and bsame(r["final"])])
        for res in level_results:
            if "err" in res:
                b_failed.append(res["url"] + "  (" + res["err"] + ")")
                if res["url"] == B_START:
                    print("::error title=Bundled site::Could not open the start page: " + res["err"])
                    sys.exit(1)
                continue
            if res["ctype"] in ("text/html", "application/xhtml+xml"):
                if not bsame(res["final"]):
                    continue
                bsave(res)
                b_st["pages"] += 1
                if res["url"] == B_START:
                    b_meta["etag"], b_meta["lm"] = res.get("etag", ""), res.get("lm", "")
                lp = BLinks()
                try:
                    lp.feed(btext(res))
                except Exception:
                    pass
                for ref in lp.assets:
                    r = bresolve(res["final"], ref)
                    if r:
                        assets_found.append(r)
                for css in lp.css:
                    for ref in bcss_refs(css):
                        r = bresolve(res["final"], ref)
                        if r:
                            assets_found.append(r)
                rr = rend.get(res["final"]) or {"links": [], "captured": []}
                for c in rr["captured"]:
                    bsave(c)
                    if c["ctype"] == "text/css":
                        for ref in bcss_refs(btext(c)):
                            r = bresolve(c["final"], ref)
                            if r:
                                assets_found.append(r)
                for ref in lp.pages + rr["links"]:
                    r = bresolve(res["final"], ref)
                    if not r or not bsame(r) or r.lower().split("?")[0].endswith(B_SKIP_EXT):
                        continue
                    if bkey(r) in b_seen_pages or bkey(r) in b_manifest or len(b_seen_pages) >= B_PAGES:
                        continue
                    b_seen_pages.add(bkey(r))
                    nxt.append(r)
            else:
                bsave(res)
                if res["ctype"] == "text/css":
                    for ref in bcss_refs(btext(res)):
                        r = bresolve(res["final"], ref)
                        if r:
                            assets_found.append(r)
        bfetch_assets(assets_found)
        print("::endgroup::")
        level = nxt

    if b_st["pages"] == 0:
        print("::error title=Bundled site::No pages could be saved. Check the start URL.")
        sys.exit(1)

    b_files = dict(b_manifest)
    for k, v in b_fallback.items():
        b_files.setdefault(k, v)
    for k in list(b_files.keys()):
        if "?" not in k and b_files[k].get("m") in ("text/html", "application/xhtml+xml"):
            b_files.setdefault(k[:-1] if k.endswith("/") else k + "/", b_files[k])
    for k in list(b_files.keys()):
        h = k.split("/", 1)[0]
        if bbare(h) == B_HOST:
            b_files.setdefault(k[4:] if h.startswith("www.") else "www." + k, b_files[k])
    json.dump({"v": 1, "host": B_HOST, "start": b_meta["start"], "etag": b_meta["etag"], "lm": b_meta["lm"], "files": b_files}, open(os.path.join(B_DIR, "manifest.json"), "w", encoding="utf-8"))

    print("::group::Bundled site report")
    print("Pages saved: " + str(b_st["pages"]))
    print("Files saved: " + str(b_st["files"]))
    print("Total size: " + str(round(b_st["total"] / 1048576.0, 2)) + " MB")
    print("Failed files: " + str(len(b_failed)))
    for line in b_failed[:50]:
        print("  - " + line)
    print("::endgroup::")
    print("::notice title=Bundled site::" + str(b_st["pages"]) + " pages and " + str(b_st["files"]) + " files (" + str(round(b_st["total"] / 1048576.0, 1)) + " MB) are packed inside the app, " + str(len(b_failed)) + " failed.")
    B_POOL.shutdown()

# ---- Own HTML / app files (the uploaded bundle is the whole app) ----
# Bundled into app/src/main/assets/www and served from https://appassets.androidplatform.net/ by WebViewAssetLoader.
WWW = "app/src/main/assets/www"
if os.path.isdir(WWW):
    import shutil as _sh
    _sh.rmtree(WWW)  # never mix files from an earlier build
if (cfg.get("offline") or {}).get("mode") == "html":
    import zipfile, shutil, hashlib, stat
    OWN = (cfg.get("offline") or {}).get("own") or {}
    O_KIND = OWN.get("kind")
    O_SRC = sys.argv[1][:-5] + ".own"
    MAX_FILES, MAX_UNPACKED = 5000, 500 * 1024 * 1024
    def own_fail(msg):
        print("::error title=App files::" + msg)
        sys.exit(1)
    if OWN.get("url"):
        if not re.match(r"^https://(eu-)?uploads\.zite\.com/", OWN["url"]):
            own_fail("The app files URL is not an AppForge upload.")
        try:
            urls = OWN.get("parts") or [OWN["url"]]
            for u in urls:
                if not re.match(r"^https://(eu-)?uploads\.zite\.com/", u):
                    own_fail("An app files part URL is not an AppForge upload.")
            def fetch_retry(u):
                for t_ in range(4):
                    try:
                        return urllib.request.urlopen(urllib.request.Request(u, headers={"User-Agent": "AppForge-Builder"}), timeout=180).read()
                    except Exception as e_:
                        if t_ == 3:
                            raise e_
            data = b"".join(fetch_retry(u) for u in urls)
            print("::notice title=App files::Downloaded " + str(len(urls)) + " part(s), " + str(round(len(data) / 1048576.0, 1)) + " MB")
        except Exception as e:
            own_fail("Could not download the app files: " + str(e))
        if hashlib.sha256(data).hexdigest() != (OWN.get("sha256") or "").lower():
            own_fail("The downloaded app files do not match their checksum. Add them again in the Offline step.")
        open(O_SRC, "wb").write(data)
        O_KIND = "zip"
    if not os.path.exists(O_SRC):
        own_fail("The uploaded file did not reach the build. Upload it again in the Offline step.")
    os.makedirs(WWW, exist_ok=True)
    def safe_rel(n):
        n = n.replace("\\", "/")
        if n.startswith("/") or re.match(r"^[A-Za-z]:", n) or any(ord(ch) < 32 for ch in n):
            return None
        parts = [p_ for p_ in n.split("/") if p_ not in ("", ".")]
        if not parts or ".." in parts:
            return None
        return parts
    if O_KIND == "zip":
        try:
            zf = zipfile.ZipFile(O_SRC)
            bad_member = zf.testzip()
        except zipfile.BadZipFile:
            own_fail("The ZIP is corrupt or not a ZIP file.")
        if bad_member:
            own_fail("The ZIP is corrupt (" + bad_member + " fails its CRC check).")
        infos = [i for i in zf.infolist() if not i.is_dir() and not i.filename.startswith("__MACOSX/") and not os.path.basename(i.filename).startswith(".")]
        if len(infos) > MAX_FILES:
            own_fail("The ZIP has more than " + str(MAX_FILES) + " files.")
        if sum(i.file_size for i in infos) > MAX_UNPACKED:
            own_fail("The ZIP is bigger than 500 MB once unpacked.")
        for i in infos:
            if stat.S_ISLNK(i.external_attr >> 16):
                own_fail("The ZIP contains a symbolic link (" + i.filename + "). Links are not allowed.")
            if safe_rel(i.filename) is None:
                own_fail("Unsafe path in the ZIP: " + i.filename)
            if i.compress_size > 0 and i.file_size > 1024 * 1024 and i.file_size / i.compress_size > 200:
                own_fail("Suspicious compression ratio for " + i.filename + " (possible ZIP bomb).")
        names = [i.filename.replace("\\", "/") for i in infos]
        prefix = ""
        if "index.html" not in names and (OWN.get("startPage") or "index.html") not in names:
            tops = set(n.split("/")[0] for n in names if "/" in n)
            if len(tops) == 1:
                top = list(tops)[0] + "/"
                if all(n.startswith(top) for n in names):
                    prefix = top
        root = os.path.realpath(WWW)
        written = 0
        for i, n in zip(infos, names):
            parts = safe_rel(n[len(prefix):] if prefix else n)
            out = os.path.realpath(os.path.join(WWW, *parts))
            if not out.startswith(root + os.sep):
                own_fail("Unsafe path in the ZIP: " + n)
            os.makedirs(os.path.dirname(out), exist_ok=True)
            with zf.open(i) as s_, open(out, "wb") as d_:
                while True:
                    chunk = s_.read(1 << 20)
                    if not chunk:
                        break
                    written += len(chunk)
                    if written > MAX_UNPACKED:
                        own_fail("The ZIP is bigger than 500 MB once unpacked.")
                    d_.write(chunk)
    else:
        shutil.copyfile(O_SRC, os.path.join(WWW, "index.html"))
    # ---- Split files: name.zip.001 / name.part1 are joined in order, checked, and unzipped if a ZIP ----
    SPLITS = dict((s_.get("path"), (s_.get("sha256") or "").lower()) for s_ in (OWN.get("splits") or []))
    def split_key(fn):
        m_ = re.match(r"^(.+)[.]([0-9]{3})$", fn) or re.match(r"^(.+)[.][Pp][Aa][Rr][Tt]([0-9]+)$", fn)
        return (m_.group(1), int(m_.group(2))) if m_ else None
    s_groups = {}
    for d, _, fs in os.walk(WWW):
        for f_ in fs:
            k_ = split_key(f_)
            if k_:
                s_groups.setdefault(os.path.join(d, k_[0]), []).append((k_[1], os.path.join(d, f_)))
    for target, plist in sorted(s_groups.items()):
        plist.sort()
        rel = os.path.relpath(target, WWW).replace(os.sep, "/")
        nums = [n_ for n_, _ in plist]
        if nums != list(range(nums[0], nums[0] + len(nums))):
            own_fail("Split file " + rel + " is missing a part (found parts " + ", ".join(str(n_) for n_ in nums) + ").")
        h_ = hashlib.sha256()
        with open(target, "wb") as d_:
            for _, p_ in plist:
                with open(p_, "rb") as s_:
                    for chunk in iter(lambda: s_.read(1 << 20), b""):
                        h_.update(chunk)
                        d_.write(chunk)
        for _, p_ in plist:
            os.remove(p_)
        want = SPLITS.get(rel, "")
        if not want:
            own_fail("Split file " + rel + " has no checksum. Press Pack and save files again in the Offline step.")
        if h_.hexdigest() != want:
            own_fail("Split file " + rel + " does not match its checksum after joining. Add all its parts again.")
        if zipfile.is_zipfile(target):
            dest = os.path.dirname(target)
            droot = os.path.realpath(dest)
            sz_ = zipfile.ZipFile(target)
            if sz_.testzip():
                own_fail("The joined ZIP " + rel + " is corrupt.")
            s_infos = [i for i in sz_.infolist() if not i.is_dir() and not i.filename.startswith("__MACOSX/") and not os.path.basename(i.filename).startswith(".")]
            if sum(i.file_size for i in s_infos) > MAX_UNPACKED:
                own_fail("The joined ZIP " + rel + " is bigger than 500 MB once unpacked.")
            for i in s_infos:
                if stat.S_ISLNK(i.external_attr >> 16):
                    own_fail("The joined ZIP " + rel + " contains a symbolic link.")
                parts = safe_rel(i.filename)
                if parts is None:
                    own_fail("Unsafe path in " + rel + ": " + i.filename)
                out = os.path.realpath(os.path.join(dest, *parts))
                if not out.startswith(droot + os.sep):
                    own_fail("Unsafe path in " + rel + ": " + i.filename)
                os.makedirs(os.path.dirname(out), exist_ok=True)
                with sz_.open(i) as s_, open(out, "wb") as d_:
                    shutil.copyfileobj(s_, d_, 1 << 20)
            sz_.close()
            os.remove(target)
            print("::notice title=Split files::Joined " + str(len(plist)) + " parts of " + rel + ", checksum OK, unzipped " + str(len(s_infos)) + " files.")
        else:
            print("::notice title=Split files::Joined " + str(len(plist)) + " parts into " + rel + ", checksum OK.")
    START = OWN.get("startPage") or "index.html"
    if safe_rel(START) is None or not os.path.isfile(os.path.join(WWW, *safe_rel(START))):
        own_fail("The start page " + START + " was not found in your files.")
    o_count = sum(len(fs) for _, _, fs in os.walk(WWW))
    o_size = sum(os.path.getsize(os.path.join(d, f_)) for d, _, fs in os.walk(WWW) for f_ in fs)
    print("::notice title=App files::" + str(o_count) + " files (" + str(round(o_size / 1048576.0, 1)) + " MB) are packed in assets/www and open with no internet. Start page: " + START)

# ---- Offline page + bundled files ----
open(os.path.join(ASSETS, "offline.html"), "w", encoding="utf-8").write(cfg.get("offlineHtml") or "<h1>Offline</h1>")
for a in cfg.get("offline", {}).get("assets", []):
    try:
        os.makedirs(os.path.join(ASSETS, "offline"), exist_ok=True)
        safe = re.sub(r"[^A-Za-z0-9._-]", "_", a.get("name", "file"))
        open(os.path.join(ASSETS, "offline", safe), "wb").write(fetch(a["url"]))
    except Exception as e:
        print("::warning::Could not bundle offline asset: " + str(e))

cfg.pop("offlineHtml", None)
json.dump(cfg, open(os.path.join(ASSETS, "config.json"), "w", encoding="utf-8"))
print("Project prepared.")
