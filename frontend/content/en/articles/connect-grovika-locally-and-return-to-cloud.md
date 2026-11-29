---
translation_of: "grovika-lokalnyy-server-i-vozvrat-v-oblako"
slug: "connect-grovika-locally-and-return-to-cloud"
title: "Connect Grovika to a local server and switch it back to the cloud"
summary: "Choose how the controller handles a lost connection and recover cloud access if the home server fails."
created_at: "2026-11-29"
updated_at: "2026-11-29"
cluster: "mini-ferma-i-neskolko-boksov"
product_cta: false
tags: ["Grovika", "MQTT", "offline operation"]
related: ["lokalnyy-kontroller-ili-oblachnyy-servis"]
hero_image: "/screenshots/grovika-local-profile.webp"
hero_alt: "Grovika’s built-in Russian setup page showing the local profile picker and the return-to-cloud button"
---

After an update, a Grovika already using the cloud keeps that connection. You can connect a local server later. Each board has its own broker profile. The farm’s automation settings govern where its routines run.

## Choose what happens during an outage

In **Reliability mode**, Grovika tries the local server first. After three unsuccessful connection attempts, a board with factory credentials can report readings to the cloud over the internet. The backup connection can stop the pump. Starting another watering cycle requires the primary control path.

In **Autonomous mode**, Grovika waits for the local server even when the internet is available. If a connection drops mid-cycle, the board continues counting down the watering duration itself.

## Connect the board to local MQTT

1. Prepare this board’s personal JSON profile containing its LAN broker address, MQTTS port, local device password and trusted certificate. The same address should serve local network time so the board can validate TLS after a power outage. Store the file with your passwords.
2. For the first connection to the board’s personal Wi-Fi, connect by USB. Open a serial monitor at **115200 baud** and send `GH OWNER` followed by a newline. Save the Wi-Fi password the board returns.
3. On a phone or laptop, join the network named after your board. Open that network’s gateway address in a browser. Under **GrowerHub server**, select the file and press **Apply profile**. If the pump is running, wait until it stops.
4. Refresh the page to check the MQTT address and mode. Then check for a fresh reading on your local server.

![Server selection on Grovika’s built-in setup page, which is displayed in Russian](/screenshots/grovika-local-profile.webp)

## Recover when the home server fails

Join the board’s personal Wi-Fi with the saved password. Select **Return to cloud** and confirm. The home server can be powered off. Use the USB command again if you lose the password. Grovika needs internet access and valid factory credentials to reconnect to the cloud. Once you see a new device reading in your account, you can proceed with returning the farm routines to cloud control.
