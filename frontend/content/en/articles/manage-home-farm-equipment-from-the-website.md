---
translation_of: "upravlenie-fermoy-iz-oblaka-i-doma"
slug: "manage-home-farm-equipment-from-the-website"
title: "How to change home farm equipment and routines from the website"
summary: "Check the connection to your home GrowerHub, assign a sensor to a greenhouse and verify the setting used by the local routine."
created_at: "2026-12-05"
updated_at: "2026-12-05"
cluster: "mini-ferma-i-neskolko-boksov"
product_cta: false
tags: ["home server", "routines", "equipment"]
related: ["svyaz-s-domashnim-serverom","lokalnyy-growerhub-bez-interneta"]
hero_image: "/screenshots/en/zones.webp"
hero_alt: "The GrowerHub zones screen showing a farm and its greenhouses"
---

If you move a temperature sensor to another greenhouse, open the zone settings on the website, select the greenhouse and assign its sensor. In **Reliability** mode, your home GrowerHub receives the assignment and uses that sensor when running the greenhouse routines.

## Verify a change

1. Open **Where the farm runs** in the farm settings. Check the mode and last contact time. Update the home application to the current release to exchange equipment assignments.
2. Save your change on the website. You can edit a greenhouse name, equipment assignments, plant placement and watering rates, built-in routines or custom rules.
3. After the next exchange, follow the link to the home dashboard and open the same greenhouse. For an assignment, compare the role and device. For a routine, check the edited value and whether the routine is enabled.

## What happens when you press a device button

A Zigbee button on the website sends a one-time request to your home GrowerHub. If the device supports a timed manual override, the home server applies its usual priority and duration. The dashboard updates the actual state when the device reports it. If the request times out, check the reported state before pressing the button again.

## If the connection drops

Saved routines continue to run at home. When the connection returns, edits to separate fields merge. If the same field changed independently on both sides, the farm settings show a conflict and let the owner choose the value. Autonomous mode pauses the exchange. Connecting a new physical coordinator or board is a separate step from assigning existing equipment.
