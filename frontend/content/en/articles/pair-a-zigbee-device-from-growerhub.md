---
translation_of: "dobavit-zigbee-ustroystvo-cherez-koordinator"
slug: "pair-a-zigbee-device-from-growerhub"
title: "How to pair a Zigbee device from GrowerHub"
summary: "Open a three-minute pairing window on the right coordinator, wait for Zigbee2MQTT to confirm, then add your sensor or plug."
created_at: "2026-11-29"
updated_at: "2026-11-29"
cluster: "zigbee-hub-i-ustroystva"
product_cta: false
tags: ["GrowerHub", "Zigbee", "Zigbee2MQTT", "pairing"]
related: ["pairing-zigbee-pochemu-ustroystvo-ne-nahoditsya", "podklyuchit-zigbee-datchik-temperatury-vlazhnosti"]
hero_image: "/screenshots/en/coordinator-pairing.webp"
hero_alt: "A coordinator card with the Add a Zigbee device button and the Waiting for a signal status"
---

You can add your first Zigbee sensor or pair another device from your GrowerHub account. If you have two Zigbee networks, choose the coordinator that should own the new device. The same control works with an existing Zigbee2MQTT installation connected through the GrowerHub connector.

## Open the network for pairing

1. Go to **Settings → Connections** in your account. [Open your coordinators](/app/settings/connections/?lang=en).
2. On the chosen coordinator, select **Add a Zigbee device**. Check the name in the dialog and select **Open pairing for 3 minutes**.
3. Wait for **Pairing is open**. This message appears once Zigbee2MQTT reports the open window. Follow the manufacturer's instructions to put the sensor or plug in pairing mode.
4. After Zigbee2MQTT finishes interviewing the device, go to **Settings → Devices** to see its available readings or controls. [Open your devices](/app/settings/devices/?lang=en).

![A coordinator waiting for its first live message, with a button to add a Zigbee device](/screenshots/en/coordinator-pairing.webp)

Zigbee2MQTT closes the network after three minutes. Select **Close pairing** to finish sooner. The end time shown in the dialog comes from the coordinator.

![A confirmed pairing window with the end time and the Close pairing button](/screenshots/en/coordinator-pairing-open.webp)

## Why a new coordinator says “Waiting for a signal”

On startup, the connector may forward a stored device list. GrowerHub switches to **Online** when the first live message arrives. A reply to the pairing command is one example. You can therefore open pairing with zero devices as soon as Zigbee2MQTT and the connector are running.

If the command stays unconfirmed, check that Zigbee2MQTT is running. For a connector installation, look for `local_connected`, `cloud_connected` and `ready` in the connector log. If the network opened but the sensor did not appear, check how your particular model enters pairing mode.

For a PushOk hub, add the device in the Upravlyator app. GrowerHub receives the updated list from the hub automatically.
