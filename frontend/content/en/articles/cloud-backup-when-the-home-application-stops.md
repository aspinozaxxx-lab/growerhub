---
translation_of: "rezervnoe-upravlenie-fermoy-pri-otkaze-servera"
slug: "cloud-backup-when-the-home-application-stops"
title: "When the home GrowerHub stops during watering"
summary: "How the cloud takes over, what a running pump does during the handover and where to see which server is controlling the farm."
created_at: "2026-12-06"
updated_at: "2026-12-06"
cluster: "mini-ferma-i-neskolko-boksov"
product_cta: false
tags: ["reliability mode", "watering", "home server", "Zigbee2MQTT"]
related: ["lokalnyy-growerhub-bez-interneta","grovika-lokalnyy-server-i-vozvrat-v-oblako"]
hero_image: "/screenshots/en/cloud-standby.webp"
hero_alt: "The farm dashboard identifies the cloud as the temporary controller and shows the last contact with the coordinator service"
---

Lights and ventilation can keep running if the home GrowerHub application stops. In **Reliability mode**, a service beside the coordinator checks the home application. If it stops running routines, the service closes the home's command path and contacts the cloud. The website can then control equipment that is still reachable.

## See which server has control

Open **Zones**, select the farm and find **Where the farm runs**. During an outage, **The cloud is temporarily controlling the farm** appears alongside the last contact with the coordinator service. The home application and the coordinator service contact the website independently, so their times can differ.

When the internet connection drops, the home server continues using local MQTT. In **Autonomous mode**, devices wait for the home server. Automatic handover requires an updated home installation with the coordinator service, internet connectivity and a working path to the equipment. If a single computer powers GrowerHub and Zigbee2MQTT, turning it off also removes the cloud's path to the Zigbee devices.

## What happens to watering

**The pump is off.** Once Grovika or a supported valve sends a fresh off report, the cloud can start a new watering session according to the usual rules. The farm checks previous runs, required sensors, intervals and limits. You can also send a new manual request from the website.

**The pump is running.** The device finishes the interval it already accepted using its own timer. Grovika may reconnect to MQTT only after its motor stops. The cloud waits for the device's actual state and accounts for the run and its duration. During pulsed watering, unconfirmed remaining pulses are skipped.

**The state is unknown.** A new start waits for a device report even if the expected stop time has passed. New watering also waits if the execution history is unavailable. Independent lighting and ventilation routines can continue in the meantime.

## Return to local control

When the home GrowerHub recovers, the coordinator service closes the cloud command path, transfers the execution history and waits for settings to synchronize. The home server reappears as the controller in Zones. Devices stay paired with the same coordinator. If the home installation is permanently lost, the owner can [return the farm to cloud control](/en/articles/local-growerhub-when-the-internet-goes-offline/).

If the internet goes down while the cloud is in control, the recovered home application can take over lighting, ventilation and manual switching. Watering and multi-step rules wait until it can reconcile their history with the cloud.
