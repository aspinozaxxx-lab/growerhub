---
translation_of: "svyaz-s-domashnim-serverom"
slug: "check-your-home-server-connection"
title: "How to check your home GrowerHub connection"
summary: "Find the last contact with your home server, open its dashboard and pair Zigbee devices from the website."
created_at: "2026-11-30"
updated_at: "2026-11-30"
cluster: "mini-ferma-i-neskolko-boksov"
product_cta: false
tags: ["home server", "coordinator", "Zigbee"]
related: ["lokalnyy-growerhub-bez-interneta", "odin-akkaunt-dlya-doma-i-sayta"]
hero_image: "/screenshots/en/home-farm-connection.webp"
hero_alt: "Zones shows reliability mode, the time of the last contact and a link to the home dashboard"
---

Open **Settings → Zones** and find your farm. Under **Where the farm runs**, the current mode appears alongside the cloud connection status and the last time the home server checked in. You can see all three with the settings collapsed.

## When the connection drops

In reliability mode, the home server runs the saved automations. While it is exchanging data with the website, the last contact time advances. If the site stops hearing from the server, it shows a lost connection and keeps the last confirmed time. Choose **Open home GrowerHub** to go straight to that installation.

Once the farm confirms autonomous mode, the card shows **Cloud exchange paused**. Use the home dashboard to add devices in this mode. If you switch modes while offline, the website learns of the change at the next exchange.

## Pair a Zigbee device from the website

1. In reliability mode, go to **Settings → Connections**. Find the coordinator marked **Online via home server**.
2. Select **Add Zigbee device** and open pairing for three minutes. Wait for confirmation, then put the device into pairing mode according to its instructions.
3. After the device joins, it appears in the list when the home server sends the updated inventory. You can close pairing early from the same dialog.

If confirmation does not arrive, check the link in Zones and the coordinator in the home dashboard. You can open pairing again once the connection returns. Update the home application from its dashboard to use these features.
