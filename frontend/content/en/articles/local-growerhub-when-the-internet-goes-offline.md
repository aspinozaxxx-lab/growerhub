---
translation_of: "lokalnyy-growerhub-bez-interneta"
slug: "local-growerhub-when-the-internet-goes-offline"
title: "GrowerHub at home. Two ways to keep a farm running offline"
summary: "See what happens when the internet goes down, where your routines run, and how to update the application on your home server."
created_at: "2026-11-30"
updated_at: "2026-11-30"
cluster: "mini-ferma-i-neskolko-boksov"
product_cta: false
tags: ["offline operation", "home server", "Zigbee2MQTT", "Grovika"]
related: ["grovika-lokalnyy-server-i-vozvrat-v-oblako","lokalnyy-kontroller-ili-oblachnyy-servis"]
hero_image: "/screenshots/en/local-farm-modes.webp"
hero_alt: "The local farm dashboard showing its reliability and autonomous modes"
---

The internet goes down one evening. The greenhouse has power, the router still works, and the temperature sensor can reach its coordinator. The fan has everything it needs to react. GrowerHub can now run on a home server next to the coordinator. Once the farm has been transferred, that server receives readings, keeps its history and runs local routines. A phone on the same network can open the dashboard at the server's local address. Existing cloud-only farms can carry on as before.

## Choose how the farm works

**Reliability mode** suits a farm you also want to manage from the website. The home server controls the equipment even when the internet connection is good. During an outage it continues running saved routines with the equipment and readings available locally. Settings synchronization resumes when the connection returns. An internet outage alone never transfers control to the cloud.

**Autonomous mode** suits a greenhouse that may only have internet access during setup. You manage it from the local dashboard. Once the mode is confirmed, communication with GrowerHub stops. A Grovika with a autonomous profile waits for its local server, including after a restart. The website shows the last confirmed mode. If the connection failed before confirmation, the last contact time shows how recent that information is.

![The two execution modes in the farm settings, shown with example data.](/screenshots/en/local-farm-modes.webp)

## Connect and check the farm

1. Open **Settings → Zones** on the GrowerHub website. Expand **Where the farm runs** and get a pairing code.
2. Open the installed local application at the home server's address. Sign in with your local credentials and enter the code. Check the greenhouse names, routines and the last reading from at least one sensor.
3. Check the connection for every actuator. Zigbee2MQTT needs a reachable local coordinator. Each Grovika needs local MQTT support in its firmware and its own board profile. The cloud continues controlling the equipment during observation. Handover requires the entire farm to be ready and any active watering session to finish.
4. Select **Transfer control to this server** in the local dashboard. After confirmation, choose a mode in the same section. Apply it immediately or schedule it for later. A pending change has a **Cancel** button. Once the equipment starts applying a change, its confirmation appears in the dashboard.

For a new farm on an empty server, select **Start a new farm offline**. Add the farm, greenhouses and devices in your local dashboard. To connect a Grovika, prepare its profile from its device card and upload the file on the board's built-in page.

Save the home server's address on your phone and try signing in over home Wi-Fi before the next outage. Cloud notifications, fresh weather forecasts and other external services need internet access. Local routines need power, a working local network, the server and their sensors and actuators.

## What happens to changes made offline

In reliability mode, a confirmed greenhouse name or routine setting is synchronized to the other side. If you change a fan threshold locally and rename the greenhouse on the website, both edits can be retained. If the same threshold was changed independently on both sides, the dashboard shows the two values and asks which to keep. The local value continues to govern the equipment until you choose. A one-off pump command is never replayed as a pending setting when internet access returns.

## Update the application from the dashboard

Open **Application updates** in the local farm settings and select **Check for updates** to see the release number and download size. **Update application** downloads and installs it in one operation. If the greenhouse only has occasional internet access, select **Download for later**. A downloaded release can be installed in autonomous mode.

![Local GrowerHub showing its installed version, the available release and the update controls.](/screenshots/en/local-farm-updates.webp)

The server checks the release signature, file integrity and free space for a database copy. The dashboard will be briefly unavailable while the application restarts. The new version starts with a copy of the database. If startup checks fail, the server restores the previous version and its original database. If a watering session is active, you can retry the installation when it finishes. Grovika firmware has its own update control on the device card.

## Recover from a home server failure

In reliability mode, Grovika tries local MQTT first. With a suitable profile and working internet, it can reach the cloud if the local server stays unavailable. You can see its status and stop the pump on this fallback connection. Starting another watering session requires restoring the farm's control path.

In autonomous mode, recovery is a deliberate owner action. Disconnect the old server from the equipment. Return Grovika to the cloud from the board's own page, reconnect the coordinator's cloud connector and confirm recovery on the website. The separate [Grovika recovery guide](/en/articles/connect-grovika-locally-and-return-to-cloud/) covers the board step by step.

## What we tested

We blocked a home server's connections to the GrowerHub cloud for 43 seconds. During that interval we could sign in to the local dashboard, open three greenhouses and receive fresh messages from two real Zigbee devices. The cloud connector reconnected after the restriction was removed.

We separately switched into autonomous mode and back on an isolated copy of the farm with its own MQTT broker and a simulated controller. All 52 watering history entries and 3,056 unique rule execution keys survived. This let us check mode transitions and history without replaying old commands on the equipment.
