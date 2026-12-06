---
translation_of: "perekluchenie-fermy-oblako-dom"
slug: "switch-between-cloud-and-home-control"
title: "Switching a GrowerHub farm between cloud and home control"
summary: "Choose where automations run, keep a home server linked for a later return, or revoke its access."
created_at: "2026-12-06"
updated_at: "2026-12-06"
cluster: "mini-ferma-i-neskolko-boksov"
product_cta: false
tags: ["Home GrowerHub", "operating mode", "cloud", "watering"]
related: ["lokalnyy-growerhub-bez-interneta", "rezervnoe-upravlenie-fermoy-pri-otkaze-servera"]
hero_image: "/screenshots/en/cloud-home-mode.webp"
hero_alt: "Where the farm runs displays Cloud only and the two options for the home connection"
---

You can move automation execution to the GrowerHub website when you want to stop the home app. The dashboard shows the progress and which server is in control. The farm keeps its automations, equipment assignments and recent activity records.

## Choose a mode on the website

1. Open **Zones** and select the farm.
2. Under **Where the farm runs**, open **Change operating mode**.
3. Choose **Cloud only**, select what to do with the home connection and click **Apply mode**. You can schedule the change for later and cancel it before it starts.

| Option | What happens |
| --- | --- |
| **Keep the home connection** | You can turn off Home GrowerHub after the transfer. To switch back, start the app and select **Reliability** on the website. |
| **Unlink the home server** | The previous installation loses access to the farm after the transfer. Link a home server again to restore home control. You can also unlink it later while the farm is running in the cloud. |

## What happens to your equipment

GrowerHub waits for watering to finish and for devices to acknowledge outstanding actions. The coordinator service closes the previous controller’s route. After settings and activity records are reconciled, the new controller takes over when device routes are confirmed. New commands can pause briefly during the transfer. If the connection drops in the middle, the dashboard shows the pending transfer and the exchange resumes when the connection returns.

The transfer requires a current version of Home GrowerHub. Grovika needs firmware that supports switching routes and must be online over MQTT. Zigbee still relies on Zigbee2MQTT, its coordinator and the cloud connector. When these run on the same computer, stop the GrowerHub app and keep the computer with the coordinator running.

## Switch back to home control

With the home connection saved, select **Reliability** on the website. The home app receives the latest cloud settings and takes control after checking the device routes. In **Autonomous** mode, first restore the connection by selecting Reliability in the home dashboard. If you have lost the installation, use [emergency recovery](/en/articles/local-growerhub-when-the-internet-goes-offline/).
