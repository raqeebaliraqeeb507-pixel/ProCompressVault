import re, sys
from pathlib import Path

APP_ID = "211152866"
GRADLE = Path("app/build.gradle.kts")
MANIFEST = Path("app/src/main/AndroidManifest.xml")

def die(msg):
    sys.exit("Nothing changed: " + msg)

def mask(s):
    """Blank out comments and strings so braces can be counted safely."""
    return re.sub(r'(?s:/\*.*?\*/|""".*?""")|//[^\n]*|"(?:\\.|[^"\\\n])*"', lambda m: re.sub(r"[^\n]", " ", m.group()), s)

def block(s, name, start=0, end=None):
    """Return (body_start, body_end) of a direct child block, or None."""
    m = mask(s)
    end = len(s) if end is None else end
    for hit in re.finditer(r"\b%s\s*\{" % name, m[:end]):
        if hit.start() < start or m[start:hit.start()].count("{") != m[start:hit.start()].count("}"):
            continue
        depth = 0
        for i in range(hit.end() - 1, end):
            depth += {"{": 1, "}": -1}.get(m[i], 0)
            if depth == 0:
                return hit.end(), i
    return None

def insert(s, pos, line):
    return s[:pos] + "\n" + line + s[pos:]

def gradle(s):
    s = re.sub(r'(?m)^[ \t]*buildConfigField\(\s*"String"\s*,\s*"STARTIO_APP_ID".*\n', "", s)
    s = re.sub(r'(?m)^[ \t]*implementation\(\s*"com\.startapp:inapp-sdk:[^"]*"\s*\).*\n', "", s)
    android = block(s, "android") or die("no android block")
    features = block(s, "buildFeatures", *android)
    if not features:
        s = insert(s, android[0], "    buildFeatures {\n        buildConfig = true\n    }")
    else:
        body = s[features[0]:features[1]]
        if re.search(r"\bbuildConfig\s*=", body):
            body = re.sub(r"\bbuildConfig\s*=\s*\w+", "buildConfig = true", body)
        else:
            body = "\n        buildConfig = true" + ("\n        " if "\n" not in body else "") + body
        s = s[:features[0]] + body + s[features[1]:]
    android = block(s, "android")
    default = block(s, "defaultConfig", *android) or die("no defaultConfig block")
    s = insert(s, default[0], '        buildConfigField("String", "STARTIO_APP_ID", "\\"%s\\"")' % APP_ID)
    deps = block(s, "dependencies") or die("no dependencies block")
    return insert(s, deps[0], '    implementation("com.startapp:inapp-sdk:5.1.0")')

def manifest(s):
    s = re.sub(r'[ \t]*<meta-data\s[^>]*?com\.startapp\.sdk\.APPLICATION_ID[^>]*?/>[ \t]*\n?', "", s)
    for p in ("INTERNET", "ACCESS_NETWORK_STATE"):
        if 'android:name="android.permission.%s"' % p not in s:
            s = s.replace("<application", '<uses-permission android:name="android.permission.%s" />\n    <application' % p, 1)
    meta = '        <meta-data\n            android:name="com.startapp.sdk.APPLICATION_ID"\n            android:value="%s" />\n' % APP_ID
    if "</application>" not in s:
        die("no </application> tag in the manifest")
    return s.replace("</application>", meta + "    </application>", 1)

def activity(s, namespace):
    s = re.sub(r"(?m)^[ \t]*StartAppSDK\.init\([^()]*\)[ \t]*\n", "", s)
    hit = re.search(r"(?m)^([ \t]*)super\.onCreate\(\s*\w+\s*\)", s) or die("no super.onCreate in MainActivity")
    s = s[:hit.end()] + "\n" + hit[1] + "StartAppSDK.init(this, BuildConfig.STARTIO_APP_ID, false)" + s[hit.end():]
    package = re.search(r"(?m)^package\s+([\w.]+)", s) or die("no package line in MainActivity")
    wanted = ["com.startapp.sdk.adsbase.StartAppSDK"]
    if package[1] != namespace:
        wanted.append(namespace + ".BuildConfig")
    for name in wanted:
        if not re.search(r"(?m)^import\s+%s\s*$" % re.escape(name), s):
            end = s.index("\n", package.start())
            s = s[:end] + "\n\nimport " + name + s[end:]
    return s

found = list(Path("app/src/main").glob("*/com/procompress/vault/**/MainActivity.kt"))
if len(found) != 1:
    die("expected one com.procompress.vault MainActivity.kt, found %d" % len(found))
old_gradle = GRADLE.read_text()
ns = re.search(r'\bnamespace\s*=\s*"([\w.]+)"', old_gradle)
results = {
    GRADLE: gradle(old_gradle),
    MANIFEST: manifest(MANIFEST.read_text()),
    found[0]: activity(found[0].read_text(), ns[1] if ns else "com.procompress.vault"),
}
for path, text in results.items():
    path.write_text(text)
    print("Updated", path)
