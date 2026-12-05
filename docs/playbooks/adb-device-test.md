# Test Ghost Terminal on a phone with ADB

Enable **USB debugging** in **Developer options**. Connect the unlocked phone
with a USB data cable and tap **Allow** when prompted.

```sh
adb devices -l
```

Find the phone's USB entry and check that its state is `device`. If it says
`unauthorized`, accept the prompt on the phone and rerun the command.

From the project root, set `serial` to the phone's serial and `apk` to the
build you want to test. If that build is already installed, start with the
version check.

```sh
serial=PHONE_SERIAL
apk=app/build/outputs/apk/debug/app-debug.apk
adb -s "$serial" install -r "$apk"
adb -s "$serial" shell dumpsys package dev.local.ghostterm | grep -E 'versionName=|versionCode='
adb -s "$serial" shell am start -W -n dev.local.ghostterm/.ui.MainActivity
```

Expect `Success` from the install, the expected version, and `Status: ok` from
the launch. On the phone, open an Alpine session and run `echo ghostterm-ok`.
Check that the terminal prints `ghostterm-ok` and returns to the prompt.

To confirm the exact build when two APKs share a version, compare their hashes.

```sh
installed=$(adb -s "$serial" shell pm path dev.local.ghostterm | sed -n 's/^package://p')
shasum -a 256 "$apk"
adb -s "$serial" shell sha256sum "$installed"
```

To send commands and read terminal output over ADB, use the
[Ghost Terminal control API](../../README.md#control-from-a-script).
