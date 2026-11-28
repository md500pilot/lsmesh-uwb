# LS Mesh 3D SAR Fusion for Android

## Standalone QR ranging

1. On the controller, open **Roster setup**, choose **Controller**, and tap **Build roster**.
2. On each responder, choose **Responder** and show its **Responder ID QR**. Scan each ID with **Add phone to roster** on the controller.
3. Tap **Done** to show the roster QR. Verify the count, then have every responder scan that same code. Each valid scan starts its responder.
4. Tap **Done** on the controller after all responders have scanned.

**Use previous roster** and named rosters keep phone names and roles as a checklist. For a new QR-only session, scan fresh responder IDs to refresh Android-assigned UWB addresses. Every responder must scan the same new controller roster QR. A saved roster supplies the list of members, and the QR exchange supplies the new session settings.

**Local** opens the handset-relative view and defaults to **3D** on the first measurement of each run. **Top-down** remains available for range rings. Measured 3D points require distance, azimuth, and elevation in the same handset antenna frame.
