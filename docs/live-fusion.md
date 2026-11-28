# Live Fusion setup

```text
node bench/heltec-position-relay/dashboard/serve-live.mjs ADB_EXE PHONE_SERIAL --sar --android-handset --port=18782
adb -s PHONE_SERIAL reverse tcp:18769 tcp:18782
```

Replace the placeholders with a local ADB executable and an authorized bench handset. Open `http://127.0.0.1:18782/fusion/index.html?viewer=android#demo-ranges` on the host. On the phone, open **LS Mesh 3D SAR Fusion → Desktop → Live UWB** and keep Staging visible using split screen. Give other reporters their own PC port. The handset port remains 18769. Reapply the reverse after a disconnect if it disappears.

The gateway-bench APK has an optional test-only command interface under its private `files/schedule-bench` folder. Use an authorized debug handset and `run-as com.lsmesh.uwbstaging`. The file `command` is one action per first line, followed by its arguments on later lines. Atomically rename a completed temporary file to `command`.

For a three-phone held run, send `demo-prepare-controller` to the controller and `demo-prepare-responder` to the two responders. Each app writes its fresh pairing code to `addresses` in the same directory. Preserve the generated addresses, channel, preamble, session ID, and key. Replace the role prefix only, using `M22` for an S22 controller, `R21` for an S21 responder and `R6` for a Fold3 responder. Send each responder `demo-arm` with the controller code on line two. Send the controller `demo-arm` with both responder codes on line two, comma-separated. Then send `demo-start` on the controller. Send `demo-stop` to finish. Keep the code exchange local to the bench.

HTTP 204 at `/api/demo-ranges` means the handset has no fresh export. A geographic pin needs a separately measured map tie and a time-aligned antenna pose. The local 3D scene works without either.

Run `node --test tests/*.test.mjs` for angle and gateway regression checks. See [the takeover bench](../bench/takeover/README.md) to reproduce the host-off election test.
