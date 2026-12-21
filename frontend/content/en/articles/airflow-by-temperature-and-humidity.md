---
translation_of: "obduv-po-temperature-i-vlazhnosti"
slug: "airflow-by-temperature-and-humidity"
title: "How to control a fan by both temperature and humidity"
summary: "One fan can respond to high temperature or high humidity. Set both conditions in a single Climate scenario in GrowerHub."
created_at: "2026-12-21"
updated_at: "2026-12-21"
cluster: "zhurnal-i-sovetnik-uhoda"
product_cta: false
tags: ["GrowerHub", "airflow", "temperature", "humidity", "scenarios"]
related: ["odna-rozetka-dva-scenariya-obduva", "bazovyy-i-avariynyy-rezhimy-ustroystv"]
hero_image: "/illustrations/en/combined-climate-airflow.webp"
hero_alt: "GrowerHub Climate settings show combined airflow, a humidity threshold, and two temperature thresholds."
---

In **Temperature and humidity** mode, the fan can run in a hot, dry greenhouse or a cool, humid one. When one condition clears, the other keeps requesting airflow as long as it is active.

## Configure the greenhouse climate

1. Open **Routines**, select a greenhouse, and open **Climate**. You can start on the [demo farm](/en/articles/try-the-assistant-on-a-demo-farm/).
2. Under **Control airflow by**, choose **Temperature and humidity**. Assign air temperature and humidity sensors and a switch in the **Ventilation** role.
3. Set the thresholds and select **Save climate**. Check that the scenario is enabled. You can adjust the air-conditioner cooling thresholds separately.

![Temperature and humidity airflow settings on the demo farm](/illustrations/en/combined-climate-airflow.webp)

## See when the fan returns to its baseline

For example, set the temperature request to start **above 28 °C** and clear **below 27 °C**, and set airflow by humidity to start **strictly above 60%**. The temperature request keeps its previous state between the two temperature thresholds. At 60% humidity, the humidity request clears.

With fresh readings, an **Off** baseline and no other active requests, the fan behaves as follows.

| Which reading falls first | While one condition still applies | After both conditions clear |
| --- | --- | --- |
| Temperature drops below 27 °C while humidity remains above 60% | The fan runs for humidity | The fan turns off at or below 60% humidity |
| Humidity drops to 60% or below while the temperature request is active | The fan runs for temperature | The fan turns off below 27 °C |

Once both requests clear, the fan follows its configured baseline or an active request from another source. Manual control and safeguards still apply.
