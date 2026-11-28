# Android Phone-to-Phone UWB Ranging Without Anchors

**MD500 LS Mesh case study** · Live 3D Fusion, azimuth and elevation, and timekeeper failover.

**Can two Android phones measure the distance between them without GPS or fixed anchors?** Yes. On supported phones, LS Mesh uses ultra-wideband (UWB) for direct peer-to-peer ranging. This anchorless UWB setup measures distance between Android phones. The phones themselves are the ranging endpoints, so there are no fixed anchors, beacons, or installed ranging infrastructure to set up.

UWB Staging measures distance and reports the angle axes supplied by each handset. Fusion plots peer positions in the reporting phone’s antenna frame. The bench examples show how phones select a replacement controller from an agreed roster. The tested sessions used preloaded or exchanged settings. The live desktop viewer uses a separate data feed to display the phone measurements.

[Download the Android bench apps](https://github.com/md500pilot/lsmesh-uwb/releases/tag/v0.1.0) · [Check tested phone models](#tested-phones) · [Run the demo without phones](#try-the-3d-demo)

## Run standalone 3D SAR Fusion on two phones

Install [Fusion for Android](https://github.com/md500pilot/lsmesh-uwb/releases/tag/v0.2.1) on both UWB-capable phones. Use Android 14 or later.

1. In Fusion on each phone, open **Peer setup → Use session codes**. Grant Nearby devices permission if prompted.
2. Choose **Controller** on one phone and **Responder** on the other. Transfer each short-lived code to the other phone privately.
3. Tap **Start UWB** on the responder, then the controller. Fusion starts ranging and displays the measurements in its bundled viewer. This path runs with Fusion on both phones, with no Staging app or desktop bridge.

Verified with the Galaxy S22 Ultra as controller and Galaxy S26 Ultra as responder. The S22 plotted a live point using measured distance, azimuth, and elevation. The S26 displayed live distance. Angle availability depends on handset and ranging profile.

## Try the 3D demo

With Node.js 20 or later, run `node demo/start.mjs` and open the printed local URL. **Position view → Live UWB · handset-relative** shows a synthetic four-phone example. Use **Orbit** and **Tilt** to view height, or select **Top-down** to see range rings. The demo requires no handsets or Internet connection. Basemap imagery is optional and uses an online map provider.

## Tested phones

| Handset | Android and build | Observed in Fusion |
| --- | --- | --- |
| Galaxy S21 Ultra, SM-G998U1 | Android 15 · G998U1UESJHZB1 | Range, azimuth, elevation |
| Galaxy S22 Ultra, SM-S908U | Android 14 · S908USQS7EXK9 | Range, azimuth, elevation. Verified desktop and split-screen Android 3D plot |
| Galaxy Z Fold3, SM-F926U | Android 15 · F926USQSHKZH2 | Range, azimuth, elevation |
| Galaxy S26 Ultra, SM-S948U1 | Android 17 · S948U1UEU5BZJA | Range only in the tested profiles. Also ran the separate controller takeover prototype |

The table records the builds used on these particular phones. Firmware and UWB profile can affect angle availability. Build Staging and Fusion for any of the four phones. The raw-ranging prototype targets Android 17 and was bench-tested on the S26 Ultra. Firmware images are obtained separately through the device vendor.

## Reproduce the phone and dashboard path

1. Install JDK 17, Gradle 8.14.3, Android SDK platform 36, and Android platform-tools. In `android/`, run `gradle :app:assembleDebug :fusion-viewer:assembleDebug -PgatewayBench=true -PaoaBench=true`. Install the APKs from each module's `build/outputs/apk/debug/` on the test phones. Keep UWB Staging in the foreground.
2. In Staging, prepare opposite ranging roles and exchange the session codes between the phones. Arm the responder first. Use fresh bench credentials. For the handset export used by Fusion, see [live Fusion setup](docs/live-fusion.md).
3. Start the supplied loopback bridge for the reporting handset. A valid range and both angles from the same measurement produce a 3D point. Azimuth alone produces a bearing ray. Distance alone remains visible as a ring in Top-down.

## Architecture for local ranging and edge computing

The handsets perform UWB ranging locally. In the takeover bench, the phones applied timekeeper and controller rules on-device using an agreed roster. This is the edge computing part of the design. Fusion displays handset-relative measurements on Android or through the desktop viewer feed.

UWB ranging and LS Mesh timekeeper election are independent components. A deployment can carry roster, session settings, and coordination messages on an IP backhaul. The election rules can also run over a UWB data transport on hardware that exposes one. Android is the tested phone platform. Routed operation, unknown-peer UWB discovery, and transport on other platforms are roadmap items.

The S26 app started all three peer links after USB removal and recovered the S22 and Fold3 links in about eight seconds after a timed S21 stop. Separate host-off tests proved that local phone scripts chose either the S22 or Fold3 from the same preloaded roster when priorities changed. They used preloaded candidate data and stock responder fixtures. These tests did not verify live score exchange over UWB or dynamic membership.

## Proposed robot-to-phone safety ranging

Human–robot proximity awareness is a research use case. A robot equipped with a compatible UWB radio and a participating phone could use relative range to support proximity alerts. The bench measured ranges and direction between phones and exercised takeover. Robot integration, safety interlocks, and protective stop performance are outside the tested scope.

## Retail product and asset tracking with UWB

One application to explore is helping store staff find tagged merchandise. A compatible Android phone could show distance and direction to a participating product tag. A store app could use Wi-Fi or cellular to deliver product details and exchange session settings. For a fixed location on a floor plan, the system needs a measured tie to that map.

The bench verified ranging between phones. Phone-to-tag interoperability, garment-sized UWB tags, and store-scale coverage are future evaluations.

## Tag-to-tag ultra-wideband ranging

The same peer-to-peer design could be evaluated on programmable UWB tags for asset-to-asset proximity. A tag trial would need compatible radios, session setup, and measured results for link coverage and battery life. Tag-to-tag ranging is a proposed extension of the phone bench.

## Questions

Use the repository’s **Discussions → Q&A** for setup questions and ideas. Open an **Issue** for a reproducible bug, with phone model, Android build, ranging profile, and expected behavior. Remove device serials and session credentials from attachments.
