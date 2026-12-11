# Real map on the cluster display (branch claude/project-thread-1574ma)

Goal: show a live moving map on the 800x480 cluster, like bike/car TFT dashboards,
driven by the Android companion app.

## Approach (proposed, not yet approved)
- Phone draws the map itself (OsmAnd's AIDL API gives turn data, not map images),
  crops the area around the rider, JPEG-encodes it and sends it over WiFi.
- BLE stays as it is for nav text, battery, fuel. WiFi carries only map frames
  (BLE is far too slow for images: ~10-20 KB per frame).
- ESP32-S3 decodes the JPEG (esp_new_jpeg, SIMD on S3) straight into a map
  region of the back framebuffer; the rest of the cluster is drawn as today.

## Open decisions for Pratham
1. Where the map goes on screen (map pane vs full screen while navigating).
2. Map source on the phone (osmdroid + OpenStreetMap, no API key, vs Google/Mapbox, need key).
3. WiFi link: ESP32 joins the phone hotspot (phone keeps mobile data) vs ESP32 makes its own WiFi.

## Plan
- [ ] Agree decisions above
- [ ] Prototype A (ESP32 only): `target_esp32s3_lcd5` build that joins WiFi, accepts
      JPEG frames on a TCP port, decodes into the map region, prints decode ms + fps
- [ ] Prototype sender: small PC/Python script that streams test JPEGs, so the board
      can be tested before any Android work
- [ ] Pratham flashes and reports fps (cannot flash from the cloud)
- [ ] If fps is good: Android side (map view -> bitmap -> JPEG -> socket)
- [ ] Fold the verdict into the real code; keep prototype on a prototype/ branch

## Review
(fill in after)
