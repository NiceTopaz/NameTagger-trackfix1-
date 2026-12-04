# Name Tag Helper

Draws a sharp red box around player name tags (first-person view) so they are easier to spot.
It only looks at the screen image and draws on top; it never touches the game.

## Build the APK on GitHub (no Android Studio needed)
1. Convert your trained model with `export_nametag.ipynb` in Colab. You get `nametag_1024.tflite` and `nametag_1280.tflite`.
2. Copy ONE of them into `app/src/main/assets/` and rename it exactly `nametag.tflite`.
   Start with `nametag_1024.tflite` (faster). Use the 1280 one if far-away tags are missed and the phone is fast.
3. Create a new GitHub repository and upload everything in this folder (keep the `.github` folder).
4. Open the repository's **Actions** tab. The "Build APK" run starts by itself. When it turns green, open it and download the **NameTagHelper-apk** file under Artifacts. Unzip it to get `app-debug.apk`.
5. Install the APK on the phone (allow "install unknown apps" for your browser or file manager).

If the build fails (red), open the failed run, copy the red error lines and send them to Claude.

## Using it
1. Open the app, tap **Start**. Allow "Display over other apps", then tap Start again and allow screen capture.
2. Open the game. Red boxes appear around name tags.
3. Stop from the notification ("Stop") or the app's Stop button.

## Tuning (app/src/main/java/com/nametaghelper/Cfg.kt)
- Too many wrong boxes: raise `BASE_CONF` (0.45 -> 0.55) or `HUD_CONF`.
- Missing tags: lower `BASE_CONF` (0.45 -> 0.35); raise `CAPTURE_LONG_SIDE` (1280 -> 1600) if far tags vanish.
- Boxes lag or phone gets hot: lower `CAPTURE_LONG_SIDE` or use the 1024 model.
