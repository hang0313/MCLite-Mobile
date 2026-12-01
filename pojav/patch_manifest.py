# -*- coding: utf-8 -*-
from pathlib import Path
p = Path(r"D:\MCLitePojav\work\app_pojavlauncher\src\main\AndroidManifest.xml")
t = p.read_text(encoding="utf-8")

# permissions
need = '''    <uses-permission android:name="android.permission.MANAGE_EXTERNAL_STORAGE" />
    <uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />
    <uses-permission android:name="android.permission.CHANGE_WIFI_MULTICAST_STATE" />
    <uses-permission android:name="android.permission.WAKE_LOCK" />
'''
if "MANAGE_EXTERNAL_STORAGE" not in t:
    t = t.replace('    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE"/>\n',
                  '    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE"/>\n' + need)

# application attrs
if "usesCleartextTraffic" not in t:
    t = t.replace('        android:theme="@style/AppTheme">',
                  '        android:theme="@style/AppTheme"\n'
                  '        android:usesCleartextTraffic="true"\n'
                  '        android:requestLegacyExternalStorage="true"\n'
                  '        android:extractNativeLibs="true">')

# remove Pojav launcher filter on TestStorageActivity, keep activity
old = '''        <activity
            android:name=".TestStorageActivity"
            android:exported="true"
            android:label="@string/app_short_name"
            android:launchMode="singleTop">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />

                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
'''
new = '''        <activity
            android:name=".TestStorageActivity"
            android:exported="false"
            android:label="@string/app_short_name"
            android:launchMode="singleTop" />

        <activity
            android:name="com.mclite.mobile.MainActivity"
            android:exported="true"
            android:label="MCLite"
            android:screenOrientation="sensorLandscape"
            android:configChanges="orientation|screenSize|keyboardHidden|screenLayout|smallestScreenSize|uiMode"
            android:windowSoftInputMode="adjustResize"
            android:theme="@android:style/Theme.Material.NoActionBar">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
'''
if old not in t:
    print("TestStorage block missing")
t = t.replace(old, new)

# add MCLite service/provider before Pojav provider
marker = '''        <provider
            android:name=".scoped.FolderProvider"'''
add = '''        <service
            android:name="com.mclite.mobile.TerracottaVpnService"
            android:permission="android.permission.BIND_VPN_SERVICE"
            android:exported="false">
            <intent-filter>
                <action android:name="android.net.VpnService" />
            </intent-filter>
        </service>

        <provider
            android:name="com.mclite.mobile.AddonProvider"
            android:authorities="com.mclite.mobile.files"
            android:exported="false"
            android:grantUriPermissions="true" />

'''
if "com.mclite.mobile.AddonProvider" not in t:
    if marker not in t:
        print("provider marker missing")
    t = t.replace(marker, add + marker, 1)

p.write_text(t, encoding="utf-8", newline="\n")
print("manifest patched")
