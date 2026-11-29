---
translation_of: "odna-rozetka-dva-scenariya-obduva"
slug: "one-fan-two-scenarios"
title: "One fan, two scenarios: airflow with the light and for high humidity"
summary: "Assign your own device to a role through the assistant, then combine short ventilation cycles with continuous airflow for high humidity. The device card shows configured sources and explains the selected state."
created_at: "2026-11-29"
updated_at: "2026-11-29"
cluster: "zhurnal-i-sovetnik-uhoda"
product_cta: false
tags: ["GrowerHub", "assistant", "airflow", "humidity", "scenarios"]
related: ["prioritety-scenariev-i-vremennoe-upravlenie", "bazovyy-i-avariynyy-rezhimy-ustroystv", "pomoshchnik-rasteniy-i-scenarii-growerhub"]
hero_image: "/illustrations/en/shared-airflow.webp"
hero_alt: "Two independent ON requests, a short light-based cycle and humidity airflow, reach one fan plug"
---

A fan can be needed for two reasons: briefly ventilating a greenhouse while its light is on, and continuing airflow when humidity is high. When both scenarios use one plug, the end of the short cycle must leave the humidity request in place.

Each source in GrowerHub submits its own request. The existing control system chooses the result using priorities, manual control and safeguards. Start with the [demo farm and assistant](/en/articles/try-the-assistant-on-a-demo-farm/): its equipment is simulated, so changes do not affect your working farm.

![One plug assigned to an airflow role, with two ON sources: a short cycle and high humidity](/illustrations/en/shared-airflow.webp)

## Assign your own device through the assistant

In [Settings → Devices](/app/settings/devices/), check that your plug has been discovered and has a supported switch function. The existing **Airflow** role is enough; you do not need a duplicate device or a second role.

Open the [assistant](/app/assistant/) and name the device, role and area:

> Assign the plug “Tomato fan” to the Airflow role in the “Tomatoes” greenhouse on the “Home” farm.

The assistant uses compatible devices from your current space. Clarify the choice if several greenhouses or devices share a name. Before confirmation, the card shows the farm and greenhouse, the role, and the previous and new devices. If the selected channel is already assigned elsewhere, it also shows where it will be moved from. Other assignments stay in place.

Press **Confirm** when the area and replacement are correct. Existing scenarios in that area will be able to use the new assignment. If the affected assignment or device description has changed, request a new proposal; an old card must not overwrite those changes. An unrelated edit to another greenhouse does not invalidate the proposal on its own.

The same path supports other available roles: lighting, air conditioning, sensors and an approved watering actuator. Choices depend on device capabilities and the selected area. Giving an ordinary plug a watering role does not make it a safe irrigation valve. Assignments also remain available in the [farm builder](/app/farm/).

## Prepare independent humidity airflow

In [Scenarios](/app/automations/), select the greenhouse and open **Climate**. Set **Control airflow by** to **Air humidity** and the threshold to **60%**. Save the settings and check whether the scenario is enabled. You can prepare the same change with the assistant:

> In the “Tomatoes” greenhouse, configure climate airflow for air humidity strictly above 60%. Enable this scenario. Keep my existing temperature cooling thresholds.

Review and confirm the card. The 60% threshold is an example condition, not a universal recommendation for every plant.

With a fresh reading **above 60%**, climate continuously requests the fan to be on. At **60% or below**, it releases only its own request. This source does not depend on lighting or the other scenario's three-minute window. It needs an assigned humidity sensor and airflow switch; it can run without a temperature sensor.

**Temperature-based cooling remains independent.** With an assigned temperature sensor and fresh readings, the previous cooling request and clearing thresholds continue to work. An overheated greenhouse creates a request even without its own air conditioner, so the farm's air conditioner can handle it. Low humidity does not cancel that request. Availability warnings for the two control paths are shown separately.

## Add three minutes every thirty while the light is actually on

After saving the climate settings, ask the assistant to prepare another scenario for the same role:

> In “Tomatoes”, while the light is actually on and its reading is fresh, hold airflow ON for 3 minutes every 30 minutes. Start the first cycle immediately. When the light turns off, release only this scenario's request and leave humidity airflow independent.

Review the greenhouse, device names, **30-minute** period, **3-minute** hold and selected priority. This is a shared temporary hold, not “switch on, wait, then unconditionally switch off”. The hold starts from confirmed ON. If the fan is already on and that observation is fresh, timing starts when the winning request is accepted. Repeated readings do not restart the three minutes.

The scenario reads the actual light state, not just its schedule. Turning off the light or losing fresh data releases its request; missed cycles do not build up. The humidity source continues independently of that condition.

![Example timeline: the short cycle ends at minute three, humidity holds the fan until minute six, then baseline OFF applies](/illustrations/en/shared-airflow-timeline.webp)

## Expected results

With baseline **OFF**, and without other higher-priority requests or safeguards:

| Short cycle | Humidity | Result |
| --- | --- | --- |
| Still holding ON | Above 60% | Fan on |
| Three minutes have ended | Above 60% | Fan stays on for humidity |
| Still holding ON | At or below 60% | Fan stays on until the hold ends |
| Ended | At or below 60% | Both sources released; baseline OFF turns the fan off |
| Light off, or outside the cycle window | Above 60% | Fan on for humidity |

Explicit priorities stay in place. A temporary manual command or emergency mode can change the result; the two example sources are not necessarily the only ones involved.

## Read the explanation on the equipment card

In **Settings → Devices**, open the plug's card. **Scenarios using this device** includes configured scenarios that are waiting for another period, do not currently meet their condition, or are disabled. The card also shows current requests, their priorities, the selected source, timing and the reason for the result. A link opens your scenario's details.

A saved assignment or scenario confirms a settings change. The device itself confirms the physical state; pending confirmation and errors are shown separately. Stale humidity is not treated as an ongoing valid condition: the configured emergency policy applies. [Read about baseline and emergency modes](/en/articles/device-baseline-and-fallback-modes/).

The illustrations are teaching examples, not readings from your farm. Demo mode helps you check the sequence, but does not prove compatibility with a physical model. Real equipment needs a working connection and supported functions; this setup does not require a test watering run or switching someone else's equipment.
