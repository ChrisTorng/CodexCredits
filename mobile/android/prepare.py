#!/usr/bin/env python3
"""Stage the original Java Android scheduler as a platform implementation."""
import argparse
from pathlib import Path
import xml.etree.ElementTree as ET

NS="http://schemas.android.com/apk/res/android"
ET.register_namespace("android",NS)
A=lambda field:"{%s}%s"%(NS,field)
p=argparse.ArgumentParser()
p.add_argument("--release-keystore",type=Path,default=None)
arguments=p.parse_args()
android_sources=Path(__file__).resolve().parent
project=Path("src-tauri/gen/android/app")
if not project.is_dir():
    raise SystemExit("Run tauri android init first")
out=project/"src/main/java/com/christorng/androidcodextools"
out.mkdir(parents=True,exist_ok=True)
names=["AlarmReceiver","AlarmWorkService","AndroidNotifications","BackupJobService","BootReceiver",
       "CodexClient","SamplingJobService","ScheduleConfig","ScheduleDelivery","Scheduler",
       "SecureStore","UsageHistory","DeviceSync"]
for name in names:
    source=android_sources/(name+".java")
    # Apply the display name to the staged copy.
    text=source.read_text(encoding="utf-8")
    text=text.replace("Codex Tools","Codex Credits").replace(
        "Codex-Tools/0.1 (+https://github.com/ChrisTorng/android-codex-tools)",
        "CodexCredits/2.0.36 (+https://github.com/ChrisTorng/CodexCredits)")
    if name=="Scheduler":
        # Add the Banked Reset monitor hook to the staged copy.
        marker="            e.apply();\n            UsageHistory.recordSnapshot(c,snapshot(c));"
        if marker not in text:
            raise SystemExit("Background credits refresh hook has changed")
        text=text.replace(marker,
            "            e.apply();\n            BankedExpiryMonitor.check(c,credits);\n            UsageHistory.recordSnapshot(c,snapshot(c));",1)
    (out/(name+".java")).write_text(text,encoding="utf-8")
(out/"BankedExpiryMonitor.java").write_bytes((android_sources/"BankedExpiryMonitor.java").read_bytes())
(out/"LegacyBridge.java").write_bytes((android_sources/"LegacyBridge.java").read_bytes())
# Required: Rust resolves LegacyBridge methods by exact JNI names at runtime.
(project/"jni-keep.pro").write_bytes((android_sources/"jni-keep.pro").read_bytes())
activity=next(project.rglob("MainActivity.kt"),None)
if activity is None:raise SystemExit("Missing generated MainActivity.kt")
original=activity.read_text()
prefix=original.split("class MainActivity",1)[0]
for line in ("import android.os.Bundle", "import android.view.View", "import android.webkit.WebView",
             "import androidx.activity.OnBackPressedCallback",
             "import androidx.core.view.ViewCompat", "import androidx.core.view.WindowCompat",
             "import androidx.core.view.WindowInsetsCompat"):
    if line not in prefix:
        prefix+="\n"+line+"\n"
activity.write_text(prefix+"""
class MainActivity : TauriActivity() {
    override val handleBackNavigation: Boolean = false

    override fun onWebViewCreate(webView: WebView) {
        super.onWebViewCreate(webView)
        val callback = object : OnBackPressedCallback(true) {
            private var pending = false
            override fun handleOnBackPressed() {
                if (pending) return
                pending = true
                // The SPA has dialogs and tabs, not a browser URL back stack.
                webView.evaluateJavascript(
                    "typeof window.codexCreditsBack === 'function' && window.codexCreditsBack()"
                ) { handled ->
                    pending = false
                    if (handled != "true" && !isFinishing && !isDestroyed) {
                        if (webView.canGoBack()) webView.goBack()
                        else {
                            isEnabled = false
                            try { onBackPressedDispatcher.onBackPressed() }
                            finally { isEnabled = true }
                        }
                    }
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, callback)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Apply safe insets to the native WebView container on every API level.
        // This prevents content from overlapping both system bars and cutouts.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = findViewById<View>(android.R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard.bottom))
            insets
        }
        ViewCompat.requestApplyInsets(root)
        AndroidNotifications.ensureChannel(this)
        Scheduler.ensureQuotaSampling(this)
        // Restore missed-anchor recovery on upgrade/foreground even if the
        // previous native alarm had already been skipped.
        Scheduler.repairBackgroundSchedule(this)
    }
    override fun onResume() {
        super.onResume()
        Scheduler.ensureQuotaSampling(this)
        Scheduler.repairBackgroundSchedule(this)
    }
}
""")
manifest=project/"src/main/AndroidManifest.xml"
tree=ET.parse(manifest)
root=tree.getroot()
perms=["INTERNET","ACCESS_NETWORK_STATE","POST_NOTIFICATIONS","RECEIVE_BOOT_COMPLETED",
       "WAKE_LOCK","SCHEDULE_EXACT_ALARM","FOREGROUND_SERVICE","FOREGROUND_SERVICE_DATA_SYNC"]
for permission in perms:
    name="android.permission."+permission
    if not any(e.tag=="uses-permission" and e.get(A("name"))==name for e in root):
        ET.SubElement(root,"uses-permission",{A("name"):name})
app=root.find("application")
if app is None:raise SystemExit("Missing application")
# Tauri's productName alone does not consistently set the launcher label.
app.set(A("label"),"Codex Credits")
for activity in app.findall("activity"):
    activity.set(A("label"),"Codex Credits")
strings=project/"src/main/res/values/strings.xml"
if strings.is_file():
    values=ET.parse(strings)
    for entry in values.getroot().findall("string"):
        if entry.get("name")=="app_name":
            entry.text="Codex Credits"
    values.write(strings,encoding="utf-8",xml_declaration=True)
# Tauri's adaptive launcher template may impose a white background even when
# the source icon PNG has transparent corners. Keep the two colored loops free
# of the unwanted white square in Android launcher/App info.
res=project/"src/main/res"
if res.exists():
    for launcher in res.glob("mipmap-anydpi*/ic_launcher*.xml"):
        adaptive=ET.parse(launcher)
        if adaptive.getroot().tag!="adaptive-icon":
            continue
        background=adaptive.getroot().find("background")
        if background is not None:
            background.set(A("drawable"),"@android:color/transparent")
            adaptive.write(launcher,encoding="utf-8",xml_declaration=True)

app.set(A("allowBackup"),"false")
app.set(A("usesCleartextTraffic"),"true")
for name in ("AlarmReceiver","BootReceiver"):
    e=ET.SubElement(app,"receiver",{A("name"):"."+name,
        A("exported"):"true" if name=="BootReceiver" else "false"})
    if name=="BootReceiver":
        filt=ET.SubElement(e,"intent-filter")
        for action in ("android.intent.action.BOOT_COMPLETED",
                       "android.intent.action.MY_PACKAGE_REPLACED",
                       "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"):
            ET.SubElement(filt,"action",{A("name"):action})
for name in ("BackupJobService","SamplingJobService"):
    ET.SubElement(app,"service",{A("name"):"."+name,A("exported"):"false",
        A("permission"):"android.permission.BIND_JOB_SERVICE"})
ET.SubElement(app,"service",{A("name"):".AlarmWorkService",A("exported"):"false",
    A("foregroundServiceType"):"dataSync"})
tree.write(manifest,encoding="utf-8",xml_declaration=True)

gradle=project/"build.gradle.kts"
if not gradle.exists():raise SystemExit("Missing app/build.gradle.kts")
with gradle.open("a") as f:
    f.write("""
dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
    implementation("androidx.annotation:annotation:1.9.1")
    implementation("androidx.core:core-ktx:1.15.0")
}
android {
    buildTypes {
        getByName("release") {
            // Rust JNI methods are dynamically looked up, not called by Java.
            proguardFiles("jni-keep.pro")
        }
    }
}
""")
if arguments.release_keystore is not None:
    keystore=arguments.release_keystore.expanduser().resolve(strict=True)
    # The original keystore is verified by CI before this step.  No Gradle
    # Kotlin DSL package imports or ambiguous `java` receiver are needed.
    # The Android debug-key password is intentionally the original public default.
    signing = """
android {
    signingConfigs {
        create("legacyUpgrade") {
            keyAlias = "androiddebugkey"
            keyPassword = "android"
            storeFile = file("__LEGACY_KEYSTORE_PATH__")
            storePassword = "android"
        }
    }
    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.getByName("legacyUpgrade")
            // JNI looks up LegacyBridge by exact class and method names.
            isMinifyEnabled = false
        }
    }
}
"""
    with gradle.open("a") as f:
        f.write(signing.replace("__LEGACY_KEYSTORE_PATH__", str(keystore).replace("\\\\", "/")))

print("Staged Android background scheduler, safe-area insets and release signing.")

